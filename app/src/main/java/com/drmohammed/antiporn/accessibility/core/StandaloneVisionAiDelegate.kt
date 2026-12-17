package com.drmohammed.antiporn.accessibility.core

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.graphics.createBitmap
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.util.AccessibilityTreeWalker
import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.service.AiInferenceCoordinator
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ExecutorService

/**
 * Delegate managing the standalone Vision Guard AI engine and clean-window screenshot capture
 * on Android 14+ (API 34+) for [com.drmohammed.antiporn.accessibility.HisnAccessibilityService].
 */
internal class StandaloneVisionAiDelegate(
    private val service: AccessibilityService,
    private val screenshotExecutor: ExecutorService,
    private val onActiveStateChanged: (Boolean) -> Unit
) {

    private val aiEngineLock = Any()
    private val handoffScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var handoffJob: Job? = null
    private val reusableBitmapLock = Any()
    private val scaledSlots = arrayOfNulls<Bitmap>(2)
    private val scaledCanvases = arrayOfNulls<Canvas>(2)
    private val slotInUse = BooleanArray(2)
    private val reusableScalePaint: Paint by lazy {
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
        }
    }

    @Volatile
    private var standaloneCoordinator: AiInferenceCoordinator? = null

    fun onViewScrolled() {
        standaloneCoordinator?.onViewScrolled()
            ?: AiInferenceCoordinator.activeInstance?.onViewScrolled()
    }

    /**
     * هل التقاط الشباك النظيف بدون طبقة التعتيم مدعوم في النظام الحالي.
     * متاح حصرياً على أندرويد 14+ (API 34+) لأن takeScreenshot في أندرويد 11-13 تلتقط التعتيم أيضاً.
     */
    fun isCleanWindowCaptureSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /**
     * أخذ لقطة شاشة نظيفة 100% للنافذة التفاعلية بدون طبقة التعتيم (TYPE_ACCESSIBILITY_OVERLAY).
     * متاح على نظام أندرويد 14+ (API 34+) عبر takeScreenshotOfWindow مع استخراج حدود الشباك بدقة
     * وإرجاع كود الخطأ errorCode للجدولة التكيفية وتجاهل أخطاء FLAG_SECURE بصمت.
     */
    fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val appPackage = service.applicationContext?.packageName
            val interactiveWindow = try {
                service.windows?.mapNotNull { win ->
                    if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
                    val root = win.root
                    val pkg = root?.packageName?.toString()
                    AccessibilityTreeWalker.safeRecycle(root)
                    if (pkg == null || pkg == appPackage) return@mapNotNull null
                    Pair(win, pkg)
                }?.maxByOrNull { (win, pkg) ->
                    val b = Rect()
                    win.getBoundsInScreen(b)
                    val area = (b.right - b.left).coerceAtLeast(0).toLong() * (b.bottom - b.top).coerceAtLeast(0).toLong()
                    val targetBonus = if (AiExemptionRegistry.isTarget(pkg)) 2_000_000_000L else 0L
                    val focusBonus = if (win.isFocused) 1_000_000_000L else 0L
                    targetBonus + focusBonus + area
                }?.first
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed inspecting interactive windows for screenshot")
                null
            }

            if (interactiveWindow != null) {
                val windowBounds = Rect()
                try {
                    interactiveWindow.getBoundsInScreen(windowBounds)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Error getting window bounds")
                }

                try {
                    service.takeScreenshotOfWindow(
                        interactiveWindow.id,
                        screenshotExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshotResult: AccessibilityService.ScreenshotResult) {
                                val hwBuffer: android.hardware.HardwareBuffer? = try {
                                    screenshotResult.hardwareBuffer
                                } catch (e: Exception) {
                                    Timber.tag(TAG).d(e, "Failed retrieving screenshot hardwareBuffer")
                                    null
                                }
                                if (hwBuffer == null) {
                                    onResult(null, windowBounds, -1)
                                    return
                                }
                                val bitmap = try {
                                    val colorSpace = screenshotResult.colorSpace
                                    val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                                    if (wrapped != null) {
                                        try {
                                            convertUsingReusableTarget(wrapped, maxDim = 924)
                                        } finally {
                                            try {
                                                wrapped.recycle()
                                            } catch (e: Exception) {
                                                Timber.tag(TAG).d(e, "Ignored error recycling wrapped hardware bitmap")
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                } catch (e: Throwable) {
                                    Timber.tag(TAG).w(e, "Error converting hardware buffer to software bitmap")
                                    null
                                } finally {
                                    try {
                                        hwBuffer.close()
                                    } catch (e: Exception) {
                                        Timber.tag(TAG).d(e, "Ignored error closing screenshot hardwareBuffer")
                                    }
                                }
                                try {
                                    onResult(bitmap, windowBounds, if (bitmap != null) 0 else ERROR_BITMAP_CONVERSION_FAILED)
                                } catch (t: Throwable) {
                                    if (bitmap != null) {
                                        releaseCapturedBitmap(bitmap)
                                    }
                                    Timber.tag(TAG).e(t, "Unhandled error delivering captureCleanWindowBitmap result")
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                // تجاهل أخطاء FLAG_SECURE وأخطاء النافذة بصمت دون السقوط لـ MediaProjection
                                Timber.tag(TAG).d("takeScreenshotOfWindow failed (code: $errorCode)")
                                onResult(null, windowBounds, errorCode)
                            }
                        }
                    )
                    return
                } catch (e: Exception) {
                    Timber.tag(TAG).w("Error invoking takeScreenshotOfWindow: ${e.message}")
                }
            }
        }

        // على الأنظمة الأقدم من أندرويد 14، لا يوجد التقاط نافذة معزول بدون حجب ذاتي
        onResult(null, Rect(), -1)
    }

    /**
     * يزامن حالة محرك حارس غض البصر المستقل (API 34+) وفقاً لتفعيل الميزة في السياسة النشطة.
     * محمي بقفل متزامن وفحص مزدوج لضمان عدم تشغيل نسختين من [AiInferenceCoordinator] بالتوازي أبداً.
     */
    fun syncStandaloneAiState(enabled: Boolean) {
        if (enabled &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ScreenAiProjectionService.isRunning
        ) {
            handoffFromProjectionToStandalone()
            return
        }
        synchronized(aiEngineLock) {
            handoffJob?.cancel()
            handoffJob = null
            if (enabled &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                !ScreenAiProjectionService.isRunning
            ) {
                initStandaloneAiEngineLocked()
            } else {
                stopStandaloneAiEngineLocked()
            }
        }
    }

    private fun handoffFromProjectionToStandalone() {
        val appContext = service.applicationContext ?: return
        synchronized(aiEngineLock) {
            if (handoffJob?.isActive == true) return
            lateinit var launched: Job
            launched = handoffScope.launch {
                try {
                    appContext.stopService(Intent(appContext, ScreenAiProjectionService::class.java))
                    withTimeoutOrNull(2_000L) {
                        ScreenAiProjectionService.isRunningFlow.first { !it }
                    }
                    val stillEnabled = try {
                        PolicyRepository.getInstance(appContext).getCurrentPolicy().isScreenAiEnabledGlobally
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).w(e, "Failed reading policy during Vision AI handoff")
                        false
                    }
                    synchronized(aiEngineLock) {
                        if (coroutineContext.isActive &&
                            stillEnabled &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            !ScreenAiProjectionService.isRunning &&
                            HisnAccessibilityService.instance === service
                        ) {
                            initStandaloneAiEngineLocked()
                        } else {
                            Timber.tag(TAG).w(
                                "Aborted Vision AI handoff (active=${coroutineContext.isActive}, stillEnabled=$stillEnabled, projectionRunning=${ScreenAiProjectionService.isRunning})"
                            )
                        }
                    }
                } finally {
                    synchronized(aiEngineLock) {
                        if (handoffJob === launched) {
                            handoffJob = null
                        }
                    }
                }
            }
            handoffJob = launched
        }
    }

    fun stopStandaloneAiEngine() {
        synchronized(aiEngineLock) {
            handoffJob?.cancel()
            handoffJob = null
            stopStandaloneAiEngineLocked()
        }
    }

    fun destroy() {
        stopStandaloneAiEngine()
        handoffScope.cancel()
    }

    private fun initStandaloneAiEngineLocked() {
        if (standaloneCoordinator != null) return
        val appContext = service.applicationContext ?: return
        try {
            lateinit var coordinator: AiInferenceCoordinator
            coordinator = AiInferenceCoordinator(
                context = appContext,
                onDetectionUpdated = { label, confidence ->
                    if (standaloneCoordinator === coordinator) {
                        HisnAccessibilityService.standaloneLastDetection =
                            ScreenAiProjectionService.Companion.LastDetection(label, confidence)
                    }
                },
                onMetricsUpdated = { snapshot ->
                    if (standaloneCoordinator === coordinator) {
                        HisnAccessibilityService.standaloneFps = snapshot.effectiveFps
                        HisnAccessibilityService.standaloneMetricsSnapshot = snapshot
                    }
                },
                isKltEnabled = false
            )
            standaloneCoordinator = coordinator
            coordinator.initialize { success ->
                var shouldStopAbandoned = false
                synchronized(aiEngineLock) {
                    val projectionRunning = ScreenAiProjectionService.isRunning
                    if (success && standaloneCoordinator === coordinator && !projectionRunning) {
                        HisnAccessibilityService.standaloneAiInitError = ""
                        onActiveStateChanged(true)
                        coordinator.start()
                        Timber.tag(TAG).i("Standalone Vision Guard engine active inside HisnAccessibilityService on API 34+")
                    } else {
                        if (standaloneCoordinator === coordinator) {
                            standaloneCoordinator = null
                            HisnAccessibilityService.standaloneAiInitError = if (success) {
                                ""
                            } else {
                                coordinator.initError.ifBlank {
                                    service.getString(R.string.ai_shield_error_init_failed)
                                }
                            }
                            onActiveStateChanged(false)
                        }
                        shouldStopAbandoned = true
                        Timber.tag(TAG).w(
                            "Standalone Vision Guard engine aborted or failed init " +
                                "(success=$success, projectionRunning=$projectionRunning)"
                        )
                    }
                }
                if (shouldStopAbandoned) {
                    try {
                        coordinator.stop()
                    } catch (e: Exception) {
                        Timber.tag(TAG).w("Error cleaning up aborted standalone Vision Guard coordinator: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            standaloneCoordinator = null
            onActiveStateChanged(false)
            Timber.tag(TAG).e(e, "Error starting standalone Vision Guard engine in A11y service")
        }
    }

    private fun stopStandaloneAiEngineLocked() {
        val existing = standaloneCoordinator
        standaloneCoordinator = null
        HisnAccessibilityService.standaloneAiInitError = ""
        HisnAccessibilityService.standaloneLastDetection =
            ScreenAiProjectionService.Companion.LastDetection()
        onActiveStateChanged(false)
        try {
            existing?.stop()
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error stopping standalone Vision Guard: ${e.message}")
        }
        HisnAccessibilityService.standaloneFps = 0f
        HisnAccessibilityService.standaloneMetricsSnapshot = VisionAiMetricsSnapshot()
        synchronized(reusableBitmapLock) {
            for (i in scaledSlots.indices) {
                val bmp = scaledSlots[i]
                val inUse = slotInUse[i]
                scaledSlots[i] = null
                scaledCanvases[i] = null
                slotInUse[i] = false
                if (!inUse && bmp != null) {
                    try {
                        if (!bmp.isRecycled) bmp.recycle()
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Ignored error recycling idle pooled bitmap")
                    }
                }
            }
        }
    }

    fun releaseCapturedBitmap(bitmap: Bitmap) {
        var returnedToPool = false
        synchronized(reusableBitmapLock) {
            val keepInPool = standaloneCoordinator != null || ScreenAiProjectionService.isRunning
            for (i in scaledSlots.indices) {
                if (scaledSlots[i] === bitmap) {
                    slotInUse[i] = false
                    if (keepInPool) {
                        returnedToPool = true
                    } else {
                        scaledSlots[i] = null
                        scaledCanvases[i] = null
                    }
                    break
                }
            }
        }
        if (!returnedToPool) {
            try {
                if (!bitmap.isRecycled) bitmap.recycle()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored error recycling unpooled bitmap")
            }
        }
    }

    private fun convertUsingReusableTarget(
        hardwareBitmap: Bitmap,
        maxDim: Int = 924
    ): Bitmap? {
        val softwareCopy = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        return try {
            val origW = softwareCopy.width
            val origH = softwareCopy.height
            val (targetW, targetH) = computeScaledDimensions(origW, origH, maxDim)
            if (targetW <= 0 || targetH <= 0) {
                return null
            }
            val dstRect = Rect(0, 0, targetW, targetH)
            synchronized(reusableBitmapLock) {
                val engineActive = standaloneCoordinator != null || ScreenAiProjectionService.isRunning
                val slotIdx = if (engineActive) selectAvailableSlotIndex(slotInUse, scaledSlots) else -1
                if (slotIdx >= 0) {
                    var target = scaledSlots[slotIdx]
                    var canvas = scaledCanvases[slotIdx]
                    if (target == null || target.isRecycled || target.width != targetW || target.height != targetH || canvas == null) {
                        try {
                            target?.let { if (!it.isRecycled) it.recycle() }
                        } catch (e: Exception) {
                            Timber.tag(TAG).d(e, "Ignored error recycling previous pooled bitmap")
                        }
                        target = createBitmap(targetW, targetH)
                        canvas = Canvas(target)
                        scaledSlots[slotIdx] = target
                        scaledCanvases[slotIdx] = canvas
                    }
                    canvas.drawBitmap(softwareCopy, null, dstRect, reusableScalePaint)
                    slotInUse[slotIdx] = true
                    target
                } else {
                    val tempTarget = createBitmap(targetW, targetH)
                    Canvas(tempTarget).drawBitmap(softwareCopy, null, dstRect, reusableScalePaint)
                    tempTarget
                }
            }
        } finally {
            try {
                softwareCopy.recycle()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored error recycling temporary software bitmap")
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_A11yVision"
        internal const val ERROR_BITMAP_CONVERSION_FAILED = -2

        internal fun selectAvailableSlotIndex(slotInUse: BooleanArray): Int {
            for (i in slotInUse.indices) {
                if (!slotInUse[i]) return i
            }
            return -1
        }

        internal fun selectAvailableSlotIndex(slotInUse: BooleanArray, slots: Array<Bitmap?>): Int {
            for (i in slotInUse.indices) {
                val bmp = slots.getOrNull(i)
                if (!slotInUse[i] || (bmp != null && bmp.isRecycled)) {
                    slotInUse[i] = false
                    return i
                }
            }
            return -1
        }

        internal fun computeScaledDimensions(origW: Int, origH: Int, maxDim: Int = 924): Pair<Int, Int> {
            if (origW <= 0 || origH <= 0 || maxDim <= 0) return Pair(0, 0)
            val scale = minOf(1.0f, maxDim.toFloat() / maxOf(origW, origH).toFloat())
            val targetW = (origW * scale).toInt().coerceAtLeast(1)
            val targetH = (origH * scale).toInt().coerceAtLeast(1)
            return Pair(targetW, targetH)
        }
    }
}
