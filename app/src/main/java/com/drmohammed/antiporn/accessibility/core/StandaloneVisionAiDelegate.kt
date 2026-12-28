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
import com.drmohammed.antiporn.ai.core.capture.HardwareBufferDownscaler
import com.drmohammed.antiporn.ai.core.policy.AiExemptionRegistry
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.service.AiInferenceCoordinator
import com.drmohammed.antiporn.ai.service.InferenceBitmapPool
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
    private val downscalerLock = Any()
    private val scaledSlots = arrayOfNulls<Bitmap>(2)
    private val slotInUse = BooleanArray(2)

    @Volatile
    private var hardwareBufferDownscaler: HardwareBufferDownscaler? = null

    @Volatile
    private var standaloneCoordinator: AiInferenceCoordinator? = null

    @Volatile
    private var lastInitError: String = ""

    private fun activeCoordinator(): AiInferenceCoordinator? =
        standaloneCoordinator ?: AiInferenceCoordinator.activeInstance

    fun isListeningForScroll(): Boolean = activeCoordinator() != null

    fun onViewScrolled(
        scrollDeltaX: Int,
        scrollDeltaY: Int,
        containerBounds: Rect?,
        windowId: Int = -1,
        timestampMs: Long = 0L
    ) {
        activeCoordinator()?.onViewScrolled(scrollDeltaX, scrollDeltaY, containerBounds, windowId, timestampMs)
    }

    fun onViewScrolled() {
        onViewScrolled(0, 0, null)
    }

    fun onScreenInteractiveChanged(isInteractive: Boolean) {
        activeCoordinator()?.onScreenInteractiveChanged(isInteractive)
    }

    fun onDisplayConfigurationChanged() {
        activeCoordinator()?.onDisplayConfigurationChanged()
    }

    fun onSystemUiShadeChanged(isObscuring: Boolean) {
        activeCoordinator()?.onSystemUiShadeChanged(isObscuring)
    }

    private fun getOrCreateDownscaler(): HardwareBufferDownscaler {
        hardwareBufferDownscaler?.let { return it }
        return synchronized(downscalerLock) {
            hardwareBufferDownscaler ?: HardwareBufferDownscaler().also { hardwareBufferDownscaler = it }
        }
    }

    private fun closeDownscaler() {
        val toClose = synchronized(downscalerLock) {
            val existing = hardwareBufferDownscaler
            hardwareBufferDownscaler = null
            existing
        }
        try {
            toClose?.close()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Ignored error closing HardwareBufferDownscaler")
        }
    }

    /**
     * هل التقاط الشباك النظيف بدون طبقة التعتيم مدعوم في النظام الحالي.
     * متاح حصرياً على أندرويد 14+ (API 34+) لأن takeScreenshot في أندرويد 11-13 تلتقط التعتيم أيضاً.
     */
    fun isCleanWindowCaptureSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /**
     * Resolves trusted screen-space content bounds for the active target application window,
     * subtracting overlapping system status/navigation bars without hardcoding browser names
     * or bar heights. Returns an invalid empty [com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds]
     * when no trusted target window is currently available.
     */
    fun resolveTargetContentBounds(
        targetPackage: String? = null
    ): com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds {
        val appContext = service.applicationContext ?: return com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
        val appPackage = appContext.packageName ?: ""
        val (physW, physH) = InferenceBitmapPool.getPhysicalScreenSize(appContext)
        val displayArea = physW.toLong() * physH.toLong()
        val currentPolicy = try {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading policy for target content bounds")
            null
        }
        return try {
            val windows = service.windows.orEmpty()
            val systemBars = ArrayList<Rect>(4)
            val appCandidates = ArrayList<Pair<Rect, WindowCandidate>>(4)
            for (win in windows) {
                if (win == null) continue
                val b = Rect()
                try {
                    win.getBoundsInScreen(b)
                } catch (_: Exception) {
                    continue
                }
                if (b.right <= b.left || b.bottom <= b.top) continue
                if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    systemBars.add(b)
                } else if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val root = win.root
                    val pkg = root?.packageName?.toString()
                    AccessibilityTreeWalker.safeRecycle(root)
                    if (pkg == null || pkg == appPackage) continue
                    val matchesRequested = targetPackage.isNullOrBlank() || pkg == targetPackage
                    if (!matchesRequested) continue
                    val area = (b.right - b.left).toLong() * (b.bottom - b.top).toLong()
                    val isTarget = if (!targetPackage.isNullOrBlank()) {
                        true
                    } else {
                        AiExemptionRegistry.isVisionAiTargetForPolicy(
                            packageName = pkg,
                            ownPackage = appPackage,
                            policy = currentPolicy,
                            context = appContext
                        )
                    }
                    appCandidates.add(b to WindowCandidate(area = area, isFocused = win.isFocused, isTarget = isTarget))
                }
            }
            val bestIdx = selectBestCaptureWindowIndex(appCandidates.map { it.second }, displayArea)
            if (bestIdx < 0) {
                com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
            } else {
                computeTrustedContentBounds(
                    targetBounds = appCandidates[bestIdx].first,
                    displayWidth = physW,
                    displayHeight = physH,
                    systemBarRects = systemBars
                )
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed resolving target content bounds from A11y windows")
            com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
        }
    }

    /**
     * أخذ لقطة شاشة نظيفة 100% للنافذة التفاعلية بدون طبقة التعتيم (TYPE_ACCESSIBILITY_OVERLAY).
     * متاح على نظام أندرويد 14+ (API 34+) عبر takeScreenshotOfWindow مع استخراج حدود الشباك بدقة
     * وإرجاع كود الخطأ errorCode للجدولة التكيفية وتجاهل أخطاء FLAG_SECURE بصمت.
     */
    fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val appContext = service.applicationContext
            val appPackage = appContext?.packageName ?: ""
            val currentPolicy = try {
                if (appContext != null) PolicyRepository.getInstance(appContext).getCurrentPolicy() else null
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading policy for window target selection")
                null
            }
            val (physW, physH) = if (appContext != null) {
                InferenceBitmapPool.getPhysicalScreenSize(appContext)
            } else {
                0 to 0
            }
            val displayArea = physW.toLong() * physH.toLong()

            val interactiveWindow = try {
                val rawCandidates = service.windows?.mapNotNull { win ->
                    if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
                    val root = win.root
                    val pkg = root?.packageName?.toString()
                    AccessibilityTreeWalker.safeRecycle(root)
                    if (pkg == null || pkg == appPackage) return@mapNotNull null
                    val b = Rect()
                    win.getBoundsInScreen(b)
                    val area = (b.right - b.left).coerceAtLeast(0).toLong() * (b.bottom - b.top).coerceAtLeast(0).toLong()
                    val isTarget = AiExemptionRegistry.isVisionAiTargetForPolicy(
                        packageName = pkg,
                        ownPackage = appPackage,
                        policy = currentPolicy,
                        context = appContext
                    )
                    Pair(
                        win,
                        WindowCandidate(
                            area = area,
                            isFocused = win.isFocused,
                            isTarget = isTarget
                        )
                    )
                }.orEmpty()
                val bestIdx = selectBestCaptureWindowIndex(
                    candidates = rawCandidates.map { it.second },
                    displayArea = displayArea
                )
                if (bestIdx >= 0) rawCandidates[bestIdx].first else null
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
                                var effectiveWindowBounds = windowBounds
                                var acquiredBitmap: Bitmap? = null
                                val bitmap = try {
                                    val hwWidth = hwBuffer.width
                                    val hwHeight = hwBuffer.height
                                    effectiveWindowBounds = reconcileEffectiveWindowBounds(
                                        windowBounds = windowBounds,
                                        hwWidth = hwWidth,
                                        hwHeight = hwHeight,
                                        physicalW = physW,
                                        physicalH = physH
                                    )
                                    val colorSpace = screenshotResult.colorSpace
                                    val downscaled = getOrCreateDownscaler().downscale(
                                        hwBuffer = hwBuffer,
                                        colorSpace = colorSpace,
                                        maxDim = 924
                                    ) { targetW, targetH ->
                                        acquiredBitmap?.let { prev ->
                                            acquiredBitmap = null
                                            releaseCapturedBitmap(prev)
                                        }
                                        acquirePooledTargetBitmap(targetW, targetH)?.also { acquiredBitmap = it }
                                    }
                                    if (downscaled == null) {
                                        acquiredBitmap?.let { releaseCapturedBitmap(it) }
                                        acquiredBitmap = null
                                    }
                                    downscaled?.bitmap
                                } catch (e: Throwable) {
                                    acquiredBitmap?.let { prev ->
                                        acquiredBitmap = null
                                        releaseCapturedBitmap(prev)
                                    }
                                    Timber.tag(TAG).w(e, "Error downscaling hardware buffer to software bitmap")
                                    null
                                } finally {
                                    try {
                                        hwBuffer.close()
                                    } catch (e: Exception) {
                                        Timber.tag(TAG).d(e, "Ignored error closing screenshot hardwareBuffer")
                                    }
                                }
                                try {
                                    onResult(
                                        bitmap,
                                        effectiveWindowBounds,
                                        if (bitmap != null) 0 else ERROR_BITMAP_CONVERSION_FAILED
                                    )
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
    @Volatile
    private var pendingPolicySnapshot: com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot? = null

    fun syncStandaloneAiState(
        enabled: Boolean,
        policy: com.drmohammed.antiporn.core.model.DevicePolicyBundle? = null
    ) {
        val resolvedSnapshot = if (policy != null) {
            com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot.fromPolicy(policy)
        } else {
            val appContext = service.applicationContext
            if (appContext != null) {
                try {
                    val latestPolicy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                    com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot.fromPolicy(latestPolicy)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading AI policy snapshot during standalone AI sync")
                    null
                }
            } else {
                null
            }
        }
        if (resolvedSnapshot != null) {
            synchronized(aiEngineLock) {
                val previousPending = pendingPolicySnapshot
                if (previousPending == null || resolvedSnapshot.shouldAcceptRevision(previousPending)) {
                    pendingPolicySnapshot = resolvedSnapshot
                }
            }
        }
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
                if (standaloneCoordinator != null) {
                    val snapshotToApply = pendingPolicySnapshot
                    if (snapshotToApply != null) {
                        standaloneCoordinator?.applyPolicySnapshot(snapshotToApply)
                    }
                } else {
                    initStandaloneAiEngineLocked()
                }
            } else {
                stopStandaloneAiEngineLocked(clearError = !enabled)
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
                    val latestPolicy = try {
                        PolicyRepository.getInstance(appContext).getCurrentPolicy()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).w(e, "Failed reading policy during Vision AI handoff")
                        null
                    }
                    val stillEnabled = latestPolicy?.isScreenAiEnabledGlobally == true
                    val latestSnapshot = latestPolicy?.let {
                        com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot.fromPolicy(it)
                    }
                    synchronized(aiEngineLock) {
                        if (latestSnapshot != null) {
                            val previousPending = pendingPolicySnapshot
                            if (previousPending == null || latestSnapshot.shouldAcceptRevision(previousPending)) {
                                pendingPolicySnapshot = latestSnapshot
                            }
                        }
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
            stopStandaloneAiEngineLocked(clearError = false)
        }
    }

    fun destroy() {
        stopStandaloneAiEngine()
        closeDownscaler()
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
                        lastInitError = ""
                        HisnAccessibilityService.standaloneAiInitError = ""
                        onActiveStateChanged(true)
                        coordinator.start()
                        pendingPolicySnapshot?.let { coordinator.applyPolicySnapshot(it) }
                        Timber.tag(TAG).i("Standalone Vision Guard engine active inside HisnAccessibilityService on API 34+")
                    } else {
                        if (success && (standaloneCoordinator === coordinator || standaloneCoordinator == null)) {
                            lastInitError = ""
                            HisnAccessibilityService.standaloneAiInitError = ""
                        }
                        if (standaloneCoordinator === coordinator) {
                            standaloneCoordinator = null
                            if (!success) {
                                lastInitError = coordinator.initError.ifBlank {
                                    service.getString(R.string.ai_shield_error_init_failed)
                                }
                                HisnAccessibilityService.standaloneAiInitError = lastInitError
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
            lastInitError = e.message?.takeIf { it.isNotBlank() }
                ?: service.getString(R.string.ai_shield_error_init_failed)
            HisnAccessibilityService.standaloneAiInitError = lastInitError
            onActiveStateChanged(false)
            Timber.tag(TAG).e(e, "Error starting standalone Vision Guard engine in A11y service")
        }
    }

    private fun stopStandaloneAiEngineLocked(clearError: Boolean = false) {
        val existing = standaloneCoordinator
        standaloneCoordinator = null
        if (clearError) {
            lastInitError = ""
            HisnAccessibilityService.standaloneAiInitError = ""
        } else if (lastInitError.isNotBlank()) {
            HisnAccessibilityService.standaloneAiInitError = lastInitError
        }
        HisnAccessibilityService.standaloneLastDetection =
            ScreenAiProjectionService.Companion.LastDetection()
        onActiveStateChanged(false)
        try {
            existing?.stop()
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error stopping standalone Vision Guard: ${e.message}")
        }
        closeDownscaler()
        HisnAccessibilityService.standaloneFps = 0f
        HisnAccessibilityService.standaloneMetricsSnapshot = VisionAiMetricsSnapshot()
        synchronized(reusableBitmapLock) {
            for (i in scaledSlots.indices) {
                val bmp = scaledSlots[i]
                val inUse = slotInUse[i]
                scaledSlots[i] = null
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

    private fun acquirePooledTargetBitmap(targetW: Int, targetH: Int): Bitmap? {
        if (targetW <= 0 || targetH <= 0) return null
        synchronized(reusableBitmapLock) {
            val engineActive = standaloneCoordinator != null || ScreenAiProjectionService.isRunning
            val slotIdx = if (engineActive) selectAvailableSlotIndex(slotInUse, scaledSlots) else -1
            if (slotIdx >= 0) {
                var target = scaledSlots[slotIdx]
                if (target == null || target.isRecycled || target.width != targetW || target.height != targetH) {
                    try {
                        target?.let { if (!it.isRecycled) it.recycle() }
                    } catch (e: Exception) {
                        Timber.tag(TAG).d(e, "Ignored error recycling previous pooled bitmap")
                    }
                    target = createBitmap(targetW, targetH)
                    scaledSlots[slotIdx] = target
                }
                slotInUse[slotIdx] = true
                return target
            }
            return createBitmap(targetW, targetH)
        }
    }

    internal data class WindowCandidate(
        val area: Long,
        val isFocused: Boolean,
        val isTarget: Boolean
    )

    companion object {
        private const val TAG = "AntiPorn_A11yVision"
        internal const val ERROR_BITMAP_CONVERSION_FAILED = -2
        internal const val WINDOW_BOUNDS_PARITY_TOLERANCE_PX = 2

        internal fun selectBestCaptureWindowIndex(
            candidates: List<WindowCandidate>,
            displayArea: Long
        ): Int {
            if (candidates.isEmpty()) return -1
            val targetCount = candidates.count { it.isTarget }
            var bestIdx = -1
            var bestScore = Long.MIN_VALUE
            for (i in candidates.indices) {
                val c = candidates[i]
                val targetBonus = if (c.isTarget) 2_000_000_000L else 0L
                val allowFocusBonus = c.isFocused && (
                    displayArea <= 0L ||
                        (c.area * 4L >= displayArea) ||
                        (c.isTarget && targetCount == 1)
                    )
                val focusBonus = if (allowFocusBonus) 1_000_000_000L else 0L
                val score = targetBonus + focusBonus + c.area
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            return bestIdx
        }

        internal fun reconcileEffectiveWindowBounds(
            windowBounds: Rect,
            hwWidth: Int,
            hwHeight: Int,
            physicalW: Int,
            physicalH: Int
        ): Rect {
            if (hwWidth <= 0 || hwHeight <= 0) {
                return Rect().apply {
                    left = windowBounds.left
                    top = windowBounds.top
                    right = windowBounds.right
                    bottom = windowBounds.bottom
                }
            }
            val winW = windowBounds.right - windowBounds.left
            val winH = windowBounds.bottom - windowBounds.top
            val hasValidWin = winW > 0 && winH > 0

            if (hasValidWin &&
                abs(hwWidth - winW) <= WINDOW_BOUNDS_PARITY_TOLERANCE_PX &&
                abs(hwHeight - winH) <= WINDOW_BOUNDS_PARITY_TOLERANCE_PX
            ) {
                return Rect().apply {
                    left = windowBounds.left
                    top = windowBounds.top
                    right = windowBounds.right
                    bottom = windowBounds.bottom
                }
            }

            if (physicalW > 0 &&
                physicalH > 0 &&
                abs(hwWidth - physicalW) <= WINDOW_BOUNDS_PARITY_TOLERANCE_PX &&
                abs(hwHeight - physicalH) <= WINDOW_BOUNDS_PARITY_TOLERANCE_PX
            ) {
                return Rect().apply {
                    left = 0
                    top = 0
                    right = physicalW
                    bottom = physicalH
                }
            }

            if (!hasValidWin) {
                return Rect().apply {
                    left = 0
                    top = 0
                    right = hwWidth
                    bottom = hwHeight
                }
            }

            val maxR = if (physicalW > 0) maxOf(physicalW, hwWidth) else (windowBounds.left + hwWidth)
            val maxB = if (physicalH > 0) maxOf(physicalH, hwHeight) else (windowBounds.top + hwHeight)
            return Rect().apply {
                left = windowBounds.left.coerceAtLeast(0)
                top = windowBounds.top.coerceAtLeast(0)
                right = (left + hwWidth).coerceAtMost(maxR)
                bottom = (top + hwHeight).coerceAtMost(maxB)
            }
        }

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
            val targetW = (origW * scale).roundToInt().coerceAtLeast(1)
            val targetH = (origH * scale).roundToInt().coerceAtLeast(1)
            return Pair(targetW, targetH)
        }

        /**
         * Pure helper clipping [targetBounds] to the physical display and subtracting overlapping
         * top/bottom/side system bar windows (`TYPE_SYSTEM`) without hardcoding bar heights.
         */
        internal fun computeTrustedContentBounds(
            targetBounds: Rect,
            displayWidth: Int,
            displayHeight: Int,
            systemBarRects: List<Rect> = emptyList()
        ): com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds {
            if (displayWidth <= 0 || displayHeight <= 0) {
                return com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
            }
            var l = targetBounds.left.coerceIn(0, displayWidth)
            var t = targetBounds.top.coerceIn(0, displayHeight)
            var r = targetBounds.right.coerceIn(0, displayWidth)
            var b = targetBounds.bottom.coerceIn(0, displayHeight)
            if (r <= l || b <= t) {
                return com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
            }
            for (bar in systemBarRects) {
                if (bar.right <= l || bar.left >= r || bar.bottom <= t || bar.top >= b) continue
                val barW = bar.right - bar.left
                val barH = bar.bottom - bar.top
                val targetW = r - l
                val targetH = b - t
                val isHorizontalBar = barW >= (targetW * 0.6f) && barH < (targetH * 0.35f)
                val isVerticalBar = barH >= (targetH * 0.6f) && barW < (targetW * 0.35f)
                when {
                    isHorizontalBar && bar.top <= t -> t = maxOf(t, bar.bottom)
                    isHorizontalBar && bar.bottom >= b -> b = minOf(b, bar.top)
                    isVerticalBar && bar.left <= l -> l = maxOf(l, bar.right)
                    isVerticalBar && bar.right >= r -> r = minOf(r, bar.left)
                }
            }
            return if (r > l && b > t) {
                com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds(l, t, r, b)
            } else {
                com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds()
            }
        }
    }
}
