package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.core.StandaloneVisionAiDelegate
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltMathHelper
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates AI inference models (Halalify), optical flow tracking (KLT),
 * contextual app gating, and blur overlay rendering.
 */
class AiInferenceCoordinator(
    private val context: Context,
    private val mainHandler: Handler? = null,
    private val onDetectionUpdated: (label: String, confidence: Float) -> Unit = { _, _ -> },
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit = {},
    private val isKltEnabled: Boolean = true
) {
    private val resolvedMainHandler: Handler by lazy { mainHandler ?: Handler(Looper.getMainLooper()) }
    val metricsTracker = VisionAiMetricsTracker()

    fun getMetricsSnapshot(): VisionAiMetricsSnapshot = metricsTracker.snapshot()
    private var inferenceThread: HandlerThread? = null
    private var inferenceHandler: Handler? = null

    lateinit var kltTracker: KltOpticalFlowTracker
        private set
    lateinit var halalifyDetector: HalalifyGenderDetector
        private set
    lateinit var blurOverlayManager: ScreenBlurOverlayManager
        private set
    lateinit var contextualWatcher: ContextualGatingWatcher
        private set

    private val isHalalifyInferring = AtomicBoolean(false)
    private val isCaptureInFlight = AtomicBoolean(false)
    @Volatile
    private var adaptiveIntervalMs: Long = BASE_ADAPTIVE_INTERVAL_MS
    @Volatile
    private var lastAnchorCheckTimeMs: Long = 0L
    private var lastA11yScreenshotAttemptMs: Long = 0L
    private var lastA11yFailureTimeMs: Long = 0L

    private val bitmapPool = InferenceBitmapPool()
    private val cleanBitmapHandler by lazy {
        CleanBitmapInferenceHandler(
            context = context,
            metricsTracker = metricsTracker,
            onMetricsUpdated = onMetricsUpdated,
            notifyDetectionUpdated = ::notifyDetectionUpdated,
            renderOverlayAfterAnchor = ::renderOverlayAfterAnchor
        )
    }

    private val a11yCaptureRunnable = Runnable { triggerAdaptiveA11yCapture() }
    private val postScrollSettleRunnable = Runnable { executePostScrollSettleSweep() }
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            try {
                if (contextualWatcher.isTargetAppForeground) {
                    triggerHeartbeatCheck()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Heartbeat check error", e)
            } finally {
                if (isRunning) {
                    inferenceHandler?.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                }
            }
        }
    }

    @Volatile
    private var sceneGenerationId: Long = 0L

    @Volatile
    private var accumulatedScrollDx: Float = 0f

    @Volatile
    private var accumulatedScrollDy: Float = 0f

    private var tileStepIndex: Int = 0

    private var lastDiagnosticLogMs: Long = 0L
    private var lastHalalifyIdleLogMs: Long = 0L

    private val drawnBoxesLock = Any()
    private val lastDrawnPixelBoxes = ArrayList<RectF>(32)

    @Volatile
    var initError: String = ""
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    fun setGeneralChangeRatio(ratio: Float) {
        if (::kltTracker.isInitialized) {
            kltTracker.lastGeneralChangeRatio = ratio
        }
    }

    fun initialize(onInitialized: (Boolean) -> Unit = {}) {
        val infThread = HandlerThread("AiInferenceWorker", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        infThread.start()
        inferenceThread = infThread
        val handler = Handler(infThread.looper)
        inferenceHandler = handler

        kltTracker = KltOpticalFlowTracker()
        blurOverlayManager = ScreenBlurOverlayManager(
            context = context,
            persistenceMs = if (isKltEnabled) ScreenBlurOverlayManager.DEFAULT_PERSISTENCE_MS else STANDALONE_OVERLAY_PERSISTENCE_MS
        ).apply {
            isKltTrackingActive = isKltEnabled
            onRegionsCleared = {
                synchronized(drawnBoxesLock) {
                    lastDrawnPixelBoxes.clear()
                }
            }
        }

        contextualWatcher = ContextualGatingWatcher(
            context,
            onStateChanged = { isTarget, _ ->
                if (!isTarget) {
                    inferenceHandler?.removeCallbacks(a11yCaptureRunnable)
                    inferenceHandler?.removeCallbacks(postScrollSettleRunnable)
                    if (::kltTracker.isInitialized) kltTracker.flush()
                    if (::blurOverlayManager.isInitialized) blurOverlayManager.dismissFast()
                } else {
                    val a11y = HisnAccessibilityService.instance
                    if (shouldUseCleanA11yCapture(
                            sdkInt = Build.VERSION.SDK_INT,
                            isA11yConnected = a11y != null,
                            isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
                        )
                    ) {
                        scheduleNextA11yCapture(0L)
                    }
                }
            }
        )
        contextualWatcher.start()

        handler.post {
            try {
                halalifyDetector = HalalifyGenderDetector(context)
                metricsTracker.setMode(if (isKltEnabled) "MEDIA_PROJECTION" else "STANDALONE_A11Y")
                metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                val halalifyOk = halalifyDetector.isInitialized
                metricsTracker.setDelegateName(halalifyDetector.activeDelegateName)
                if (!halalifyOk) {
                    initError = context.getString(R.string.ai_shield_error_init_failed)
                    metricsTracker.setInitError(initError)
                    if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
                        BlackBoxRecorder.record(
                            context,
                            BlackBoxRecorder.TAG_VISION_AI,
                            "INIT_FAILED",
                            isSuccess = false,
                            errorDetails = initError
                        )
                    }
                    onMetricsUpdated(metricsTracker.snapshot())
                    Timber.tag(TAG).e("AI initialization failed: %s", initError)
                    resolvedMainHandler.post { onInitialized(false) }
                } else {
                    initError = ""
                    metricsTracker.setInitError("")
                    onMetricsUpdated(metricsTracker.snapshot())
                    Timber.tag(TAG).i("Halalify ready")
                    resolvedMainHandler.post { onInitialized(true) }
                }
            } catch (e: Throwable) {
                initError = context.getString(R.string.ai_shield_error_init_exception, e.message ?: "")
                metricsTracker.setInitError(initError)
                if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
                    BlackBoxRecorder.record(
                        context,
                        BlackBoxRecorder.TAG_VISION_AI,
                        "INIT_FAILED",
                        isSuccess = false,
                        errorDetails = initError
                    )
                }
                onMetricsUpdated(metricsTracker.snapshot())
                Timber.tag(TAG).e(e, "Failed to initialize detector")
                resolvedMainHandler.post { onInitialized(false) }
            }
        }
    }

    fun start() {
        isRunning = true
        activeInstance = this
        isHalalifyInferring.set(false)
        isCaptureInFlight.set(false)
        adaptiveIntervalMs = BASE_ADAPTIVE_INTERVAL_MS
        lastAnchorCheckTimeMs = 0L
        if (::kltTracker.isInitialized) kltTracker.flush()

        // بدء حلقة النبضات المستقلة Heartbeat كل 900ms
        inferenceHandler?.removeCallbacks(heartbeatRunnable)
        inferenceHandler?.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)

        // على أندرويد 14+، بدء حلقة الالتقاط التكيفية المستقلة فوراً عند وجود تطبيق مستهدف واتصال خدمة الوصول
        val a11y = HisnAccessibilityService.instance
        if (contextualWatcher.isTargetAppForeground &&
            shouldUseCleanA11yCapture(
                sdkInt = Build.VERSION.SDK_INT,
                isA11yConnected = a11y != null,
                isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
            )
        ) {
            scheduleNextA11yCapture(0L)
        }
    }

    fun processFrame(image: Image, width: Int, height: Int) {
        if (!isRunning) return

        val now = SystemClock.elapsedRealtime()

        if (now - lastDiagnosticLogMs >= 2000L) {
            lastDiagnosticLogMs = now
            val fgPkg = contextualWatcher.currentForegroundPackage
            val isTarget = contextualWatcher.isTargetAppForeground
            Log.i(TAG, "[ScreenAi Scan Active] Pkg: $fgPkg (Target: $isTarget)")
        }

        if (!contextualWatcher.isTargetAppForeground) {
            if (::kltTracker.isInitialized) kltTracker.flush()
            if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                blurOverlayManager.dismissFast()
            }
            return
        }

        val plane = image.planes.firstOrNull() ?: return
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        // 1. Fast Path: KLT Optical Flow Tracking (60 FPS @ ~1.2ms)
        if (::kltTracker.isInitialized && kltTracker.hasActiveTracks()) {
            val trackedBoxes = kltTracker.update(
                rawBuffer = plane.buffer,
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = pixelStride,
                timestampMs = now
            )
            accumulatedScrollDx += kltTracker.lastGlobalDeltaX
            accumulatedScrollDy += kltTracker.lastGlobalDeltaY

            if (trackedBoxes.isNotEmpty()) {
                val (screenWidth, screenHeight) = InferenceBitmapPool.getPhysicalScreenSize(context)
                val paddedBoxes = kltTracker.getPaddedBoxes()
                val overlayNeedsRedraw = !blurOverlayManager.hasActiveRegions || hasBoxesChangedSignificantly(paddedBoxes, screenWidth, screenHeight)
                if (overlayNeedsRedraw) {
                    blurOverlayManager.updateRegionsMapped(
                        rawRegions = paddedBoxes,
                        targetWidth = screenWidth,
                        targetHeight = screenHeight,
                        sourceWidth = 1,
                        sourceHeight = 1
                    )
                }
            } else {
                synchronized(drawnBoxesLock) {
                    lastDrawnPixelBoxes.clear()
                }
                blurOverlayManager.updateRegions(emptyList())
            }
        }

        // 2. Async Anchor Path: Clean A11y Screenshot (API 34+ with active A11y) OR MediaProjection Fallback
        val a11y = HisnAccessibilityService.instance
        val useCleanA11y = shouldUseCleanA11yCapture(
            sdkInt = Build.VERSION.SDK_INT,
            isA11yConnected = a11y != null,
            isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
        )
        if (useCleanA11y) {
            val shouldTrigger = !isCaptureInFlight.get() &&
                ((now - lastAnchorCheckTimeMs >= adaptiveIntervalMs) ||
                    (::kltTracker.isInitialized && !kltTracker.hasActiveTracks() && (now - lastAnchorCheckTimeMs >= 50L)))
            if (shouldTrigger) {
                scheduleNextA11yCapture(0L)
            }
        } else {
            val anchorInterval = ANCHOR_INTERVAL_MS
            val shouldTriggerAnchor = !isHalalifyInferring.get() &&
                ((now - lastAnchorCheckTimeMs >= anchorInterval) ||
                    (::kltTracker.isInitialized && !kltTracker.hasActiveTracks() && (now - lastAnchorCheckTimeMs >= 50L)))

            if (shouldTriggerAnchor && isHalalifyInferring.compareAndSet(false, true)) {
                dispatchMediaProjectionAnchor(image, width, height, now)
            }
        }
    }

    private fun notifyDetectionUpdated(detections: List<com.drmohammed.antiporn.ai.core.model.HalalifyDetection>) {
        val topFemale = detections.filter { it.isFemale }.maxByOrNull { it.confidence }
            ?: detections.maxByOrNull { it.confidence }
        val label = if (topFemale != null) "female" else "clean"
        val maxConfidence = topFemale?.confidence ?: 0f
        resolvedMainHandler.post {
            try {
                onDetectionUpdated(label, maxConfidence)
            } catch (e: Exception) {
                Log.d(TAG, "Non-critical error in onDetectionUpdated: ${e.message}")
            }
        }
    }

    private fun dispatchMediaProjectionAnchor(
        image: Image,
        width: Int,
        height: Int,
        now: Long
    ) {
        val isPortrait = height >= width
        val stageIdx = (tileStepIndex++) % 4

        if (stageIdx == 0) {
            // Stage 0: FullFrame Letterboxed
            val fullBitmapInstance = bitmapPool.copyFrameToInferenceBitmap(image)
            if (fullBitmapInstance != null) {
                val captureTimestamp = now
                val captureGen = sceneGenerationId
                val startScrollX = accumulatedScrollDx
                val startScrollY = accumulatedScrollDy

                inferenceHandler?.post {
                    try {
                        if (!isRunning || captureGen != sceneGenerationId) return@post
                        if (!::halalifyDetector.isInitialized || !halalifyDetector.isInitialized) {
                            Log.w(TAG, "Halalify detector not ready, skipping full frame inference")
                            return@post
                        }
                        val startHalalify = SystemClock.elapsedRealtime()
                        val detections = halalifyDetector.detect(fullBitmapInstance)
                        notifyDetectionUpdated(detections)
                        val halalifyLatency = SystemClock.elapsedRealtime() - startHalalify
                        metricsTracker.recordInferenceCompleted(halalifyLatency, SystemClock.elapsedRealtime())
                        metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                        onMetricsUpdated(metricsTracker.snapshot())
                        val femaleDetections = detections.filter { it.isFemale }

                        if (captureGen != sceneGenerationId) return@post

                        val dtX = accumulatedScrollDx - startScrollX
                        val dtY = accumulatedScrollDy - startScrollY

                        val mappedFullBoxes = femaleDetections.map { det ->
                            val pxL = det.boundingBox.left * width + dtX
                            val pxT = det.boundingBox.top * height + dtY
                            val pxR = det.boundingBox.right * width + dtX
                            val pxB = det.boundingBox.bottom * height + dtY

                            val normL = (pxL / width).coerceIn(0f, 1f)
                            val normT = (pxT / height).coerceIn(0f, 1f)
                            val normR = (pxR / width).coerceIn(normL + 0.001f, 1f)
                            val normB = (pxB / height).coerceIn(normT + 0.001f, 1f)
                            TrackedModestyBox.createRectF(normL, normT, normR, normB)
                        }

                        val mergedBoxes = KltMathHelper.mergeBoxesSpatially(mappedFullBoxes, 40f / height)
                        val tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)

                        if (::kltTracker.isInitialized) {
                            kltTracker.updateAnchorsCrossTile(
                                detections = mergedBoxes,
                                tileNormRect = tileNormRect,
                                frameWidth = width,
                                frameHeight = height,
                                timestampMs = captureTimestamp,
                                isCleanSource = false
                            )
                        }

                        renderOverlayAfterAnchor(halalifyLatency)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in FullFrame AI inference", e)
                    } finally {
                        lastAnchorCheckTimeMs = SystemClock.elapsedRealtime()
                        isHalalifyInferring.set(false)
                    }
                }
            } else {
                isHalalifyInferring.set(false)
            }
        } else {
            // Stages 1, 2, 3: Slices (Top, Mid, Bottom / Left, Center, Right)
            val sliceIdx = stageIdx - 1
            val tileW = 416.coerceAtMost(width)
            val tileH = 416.coerceAtMost(height)

            val tileOffsetX: Int
            val tileOffsetY: Int
            if (isPortrait) {
                tileOffsetX = 0
                val maxOffsetY = (height - tileH).coerceAtLeast(0)
                tileOffsetY = when (sliceIdx) {
                    0 -> 0 // Top
                    1 -> maxOffsetY / 2 // Middle
                    else -> maxOffsetY // Bottom
                }
            } else {
                tileOffsetY = 0
                val maxOffsetX = (width - tileW).coerceAtLeast(0)
                tileOffsetX = when (sliceIdx) {
                    0 -> 0 // Left
                    1 -> maxOffsetX / 2 // Center
                    else -> maxOffsetX // Right
                }
            }

            val tileBitmapInstance = bitmapPool.copyTileToBitmap(image, tileOffsetX, tileOffsetY, tileW, tileH)
            if (tileBitmapInstance != null) {
                val captureTimestamp = now
                val captureGen = sceneGenerationId
                val startScrollX = accumulatedScrollDx
                val startScrollY = accumulatedScrollDy

                inferenceHandler?.post {
                    try {
                        if (!isRunning || captureGen != sceneGenerationId) return@post
                        if (!::halalifyDetector.isInitialized || !halalifyDetector.isInitialized) {
                            Log.w(TAG, "Halalify detector not ready, skipping tile inference")
                            return@post
                        }
                        val startHalalify = SystemClock.elapsedRealtime()
                        val detections = halalifyDetector.detect(tileBitmapInstance)
                        notifyDetectionUpdated(detections)
                        val halalifyLatency = SystemClock.elapsedRealtime() - startHalalify
                        metricsTracker.recordInferenceCompleted(halalifyLatency, SystemClock.elapsedRealtime())
                        metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                        onMetricsUpdated(metricsTracker.snapshot())
                        val femaleDetections = detections.filter { it.isFemale }

                        if (captureGen != sceneGenerationId) return@post

                        val dtX = accumulatedScrollDx - startScrollX
                        val dtY = accumulatedScrollDy - startScrollY

                        val mappedFullBoxes = femaleDetections.map { det ->
                            val pxL = det.boundingBox.left * tileW + tileOffsetX + dtX
                            val pxT = det.boundingBox.top * tileH + tileOffsetY + dtY
                            val pxR = det.boundingBox.right * tileW + tileOffsetX + dtX
                            val pxB = det.boundingBox.bottom * tileH + tileOffsetY + dtY

                            val normL = (pxL / width).coerceIn(0f, 1f)
                            val normT = (pxT / height).coerceIn(0f, 1f)
                            val normR = (pxR / width).coerceIn(normL + 0.001f, 1f)
                            val normB = (pxB / height).coerceIn(normT + 0.001f, 1f)
                            TrackedModestyBox.createRectF(normL, normT, normR, normB)
                        }

                        val mergedBoxes = KltMathHelper.mergeBoxesSpatially(mappedFullBoxes, 40f / height)

                        val tileNormRect = TrackedModestyBox.createRectF(
                            tileOffsetX.toFloat() / width,
                            tileOffsetY.toFloat() / height,
                            (tileOffsetX + tileW).toFloat() / width,
                            (tileOffsetY + tileH).toFloat() / height
                        )

                        if (::kltTracker.isInitialized) {
                            kltTracker.updateAnchorsCrossTile(
                                detections = mergedBoxes,
                                tileNormRect = tileNormRect,
                                frameWidth = width,
                                frameHeight = height,
                                timestampMs = captureTimestamp,
                                isCleanSource = false
                            )
                        }

                        renderOverlayAfterAnchor(halalifyLatency)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in Tile AI inference", e)
                    } finally {
                        lastAnchorCheckTimeMs = SystemClock.elapsedRealtime()
                        isHalalifyInferring.set(false)
                    }
                }
            } else {
                isHalalifyInferring.set(false)
            }
        }
    }

    private fun renderOverlayAfterAnchor(halalifyLatency: Long) {
        if (::kltTracker.isInitialized && kltTracker.hasActiveTracks()) {
            val paddedBoxes = kltTracker.getPaddedBoxes()
            val (screenWidth, screenHeight) = InferenceBitmapPool.getPhysicalScreenSize(context)
            val overlayNeedsRedraw = !blurOverlayManager.hasActiveRegions || hasBoxesChangedSignificantly(paddedBoxes, screenWidth, screenHeight)
            if (overlayNeedsRedraw) {
                blurOverlayManager.updateRegionsMapped(
                    rawRegions = paddedBoxes,
                    targetWidth = screenWidth,
                    targetHeight = screenHeight,
                    sourceWidth = 1,
                    sourceHeight = 1
                )
            }
        } else if (::kltTracker.isInitialized && !kltTracker.hasActiveTracks()) {
            synchronized(drawnBoxesLock) {
                lastDrawnPixelBoxes.clear()
            }
            blurOverlayManager.updateRegions(emptyList())
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastHalalifyIdleLogMs >= 2000L) {
                lastHalalifyIdleLogMs = nowMs
                val rawConfPercent = (halalifyDetector.lastMaxRawFemaleConfidence * 100).toInt()
                Log.i(TAG, "[Halalify Shield] Idle | Max Raw Conf: $rawConfPercent% | Latency: ${halalifyLatency}ms")
            }
        }
    }

    private fun hasBoxesChangedSignificantly(
        newBoxes: List<RectF>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        synchronized(drawnBoxesLock) {
            if (newBoxes.size != lastDrawnPixelBoxes.size) {
                updateLastDrawnPixelBoxes(newBoxes, screenWidth, screenHeight)
                return true
            }
            val sw = screenWidth.toFloat()
            val sh = screenHeight.toFloat()
            for (i in newBoxes.indices) {
                val nb = newBoxes[i]
                val ob = lastDrawnPixelBoxes[i]
                val nl = nb.left * sw
                val nt = nb.top * sh
                val nr = nb.right * sw
                val nb_ = nb.bottom * sh

                if (kotlin.math.abs(nl - ob.left) >= 1.0f ||
                    kotlin.math.abs(nt - ob.top) >= 1.0f ||
                    kotlin.math.abs(nr - ob.right) >= 1.0f ||
                    kotlin.math.abs(nb_ - ob.bottom) >= 1.0f) {
                    updateLastDrawnPixelBoxes(newBoxes, screenWidth, screenHeight)
                    return true
                }
            }
            return false
        }
    }

    private fun updateLastDrawnPixelBoxes(
        boxes: List<RectF>,
        screenWidth: Int,
        screenHeight: Int
    ) {
        synchronized(drawnBoxesLock) {
            val sw = screenWidth.toFloat()
            val sh = screenHeight.toFloat()
            while (lastDrawnPixelBoxes.size < boxes.size) {
                lastDrawnPixelBoxes.add(RectF())
            }
            while (lastDrawnPixelBoxes.size > boxes.size) {
                lastDrawnPixelBoxes.removeAt(lastDrawnPixelBoxes.size - 1)
            }
            for (i in boxes.indices) {
                val src = boxes[i]
                val dst = lastDrawnPixelBoxes[i]
                dst.left = src.left * sw
                dst.top = src.top * sh
                dst.right = src.right * sw
                dst.bottom = src.bottom * sh
            }
        }
    }

    fun onStaticScreen() {
        if (::kltTracker.isInitialized && !kltTracker.hasActiveTracks()) {
            accumulatedScrollDx = 0f
            accumulatedScrollDy = 0f
        }
        if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
            blurOverlayManager.retainActiveRegions()
        }
    }

    fun onHardSceneCut() {
        sceneGenerationId++
        accumulatedScrollDx = 0f
        accumulatedScrollDy = 0f
        lastAnchorCheckTimeMs = 0L
        synchronized(drawnBoxesLock) {
            lastDrawnPixelBoxes.clear()
        }
        if (::kltTracker.isInitialized) {
            kltTracker.flush()
        }
        if (::blurOverlayManager.isInitialized) {
            blurOverlayManager.dismissFast()
        }
    }

    /**
     * يُستدعى عند حدوث تمرير في التطبيق النشط (TYPE_VIEW_SCROLLED).
     * يعيد ضبط مؤقت الاستقرار Post-Scroll Settle Sweep ليعمل بعد 150ms من لحظة توقف التمرير.
     */
    fun onViewScrolled() {
        if (!isRunning || !contextualWatcher.isTargetAppForeground) return
        if (::blurOverlayManager.isInitialized &&
            shouldDismissOverlayOnScroll(isKltEnabled, blurOverlayManager.hasActiveRegions)
        ) {
            blurOverlayManager.dismissFast()
        }
        inferenceHandler?.removeCallbacks(postScrollSettleRunnable)
        inferenceHandler?.postDelayed(postScrollSettleRunnable, POST_SCROLL_SETTLE_DELAY_MS)
    }

    /**
     * فحص استقرار ما بعد التمرير (Post-Scroll Settle Sweep):
     * يعمل بعد 150ms من توقف التمرير ويفحص جميع الشرائح المتبقية للشاشة المستقرة بغض النظر عن وصول إطارات جديدة.
     */
    private fun executePostScrollSettleSweep() {
        if (!isRunning || !contextualWatcher.isTargetAppForeground) return

        val a11y = HisnAccessibilityService.instance
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && a11y != null && a11y.isCleanWindowCaptureSupported()) {
            if (isCaptureInFlight.compareAndSet(false, true)) {
                val captureTimestamp = SystemClock.elapsedRealtime()
                val captureGen = sceneGenerationId
                val startScrollX = accumulatedScrollDx
                val startScrollY = accumulatedScrollDy

                a11y.captureCleanWindowBitmap { cleanBitmap, windowBounds, errorCode ->
                    val captureDoneMs = SystemClock.elapsedRealtime()
                    metricsTracker.recordCaptureDuration(captureDoneMs - captureTimestamp)
                    if (cleanBitmap == null) {
                        if (errorCode == 3) {
                            metricsTracker.recordError3()
                        } else if (errorCode == StandaloneVisionAiDelegate.ERROR_BITMAP_CONVERSION_FAILED) {
                            metricsTracker.recordBitmapConversionFailure()
                        }
                        isCaptureInFlight.set(false)
                        lastAnchorCheckTimeMs = captureDoneMs
                        return@captureCleanWindowBitmap
                    }
                    val handler = inferenceHandler
                    if (handler == null || !isRunning || captureGen != sceneGenerationId) {
                        try { cleanBitmap.recycle() } catch (_: Exception) {}
                        isCaptureInFlight.set(false)
                        return@captureCleanWindowBitmap
                    }
                    val posted = handler.post {
                        try {
                            if (isRunning && captureGen == sceneGenerationId) {
                                val (physW, physH) = InferenceBitmapPool.getPhysicalScreenSize(context)
                                cleanBitmapHandler.runFullSweep(
                                    cleanBitmap = cleanBitmap,
                                    windowBounds = windowBounds,
                                    captureGen = captureGen,
                                    captureTimestamp = captureTimestamp,
                                    dtX = accumulatedScrollDx - startScrollX,
                                    dtY = accumulatedScrollDy - startScrollY,
                                    frameWidth = physW,
                                    frameHeight = physH,
                                    adaptiveIntervalMs = adaptiveIntervalMs,
                                    isActive = { isRunning },
                                    isCurrentGen = { it == sceneGenerationId },
                                    detector = if (::halalifyDetector.isInitialized) halalifyDetector else null,
                                    kltTracker = if (::kltTracker.isInitialized) kltTracker else null
                                )
                                if (isKltEnabled && ::blurOverlayManager.isInitialized) {
                                    blurOverlayManager.retainActiveRegions()
                                }
                            }
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error in dispatched post-scroll settle sweep")
                        } finally {
                            try { cleanBitmap.recycle() } catch (_: Exception) {}
                            isCaptureInFlight.set(false)
                            lastAnchorCheckTimeMs = SystemClock.elapsedRealtime()
                        }
                    }
                    if (!posted) {
                        try { cleanBitmap.recycle() } catch (_: Exception) {}
                        isCaptureInFlight.set(false)
                    }
                }
            }
        } else {
            onStaticScreen()
        }
    }

    /**
     * جدولة الالتقاط التكيفي المستقل لأندرويد 14+.
     */
    fun scheduleNextA11yCapture(delayMs: Long) {
        if (!isRunning || !contextualWatcher.isTargetAppForeground) return
        inferenceHandler?.removeCallbacks(a11yCaptureRunnable)
        if (delayMs <= 0L) {
            inferenceHandler?.post(a11yCaptureRunnable)
        } else {
            inferenceHandler?.postDelayed(a11yCaptureRunnable, delayMs)
        }
    }

    private fun triggerAdaptiveA11yCapture() {
        if (!isRunning || !contextualWatcher.isTargetAppForeground) return

        val a11y = HisnAccessibilityService.instance ?: return
        if (!a11y.isCleanWindowCaptureSupported()) return

        if (!isCaptureInFlight.compareAndSet(false, true)) {
            return
        }

        val captureTimestamp = SystemClock.elapsedRealtime()
        val captureGen = sceneGenerationId
        val startScrollX = accumulatedScrollDx
        val startScrollY = accumulatedScrollDy

        a11y.captureCleanWindowBitmap { cleanBitmap, windowBounds, errorCode ->
            val captureDoneMs = SystemClock.elapsedRealtime()
            metricsTracker.recordCaptureDuration(captureDoneMs - captureTimestamp)
            if (cleanBitmap == null) {
                if (errorCode == 3) {
                    metricsTracker.recordError3()
                    adaptiveIntervalMs = computeNextAdaptiveIntervalMs(adaptiveIntervalMs, succeeded = false, errorCode = errorCode)
                    metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                    if (adaptiveIntervalMs >= MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS &&
                        metricsTracker.shouldEmitCriticalEvent("A11Y_RATE_LIMIT_MAX", captureDoneMs)
                    ) {
                        BlackBoxRecorder.record(
                            context,
                            BlackBoxRecorder.TAG_VISION_AI,
                            "A11Y_RATE_LIMIT_MAX",
                            isSuccess = false,
                            metadata = "intervalMs=$adaptiveIntervalMs"
                        )
                    }
                    Timber.tag(TAG).d("A11y capture constrained (error 3), adaptive interval increased to %dms", adaptiveIntervalMs)
                } else {
                    if (errorCode == StandaloneVisionAiDelegate.ERROR_BITMAP_CONVERSION_FAILED) {
                        metricsTracker.recordBitmapConversionFailure()
                    }
                    Timber.tag(TAG).d("A11y capture null (code %d), ignoring silently", errorCode)
                }
                isCaptureInFlight.set(false)
                lastAnchorCheckTimeMs = captureDoneMs
                if (isRunning && contextualWatcher.isTargetAppForeground) {
                    scheduleNextA11yCapture(adaptiveIntervalMs)
                }
                return@captureCleanWindowBitmap
            }

            adaptiveIntervalMs = computeNextAdaptiveIntervalMs(adaptiveIntervalMs, succeeded = true, errorCode = 0)
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)

            val handler = inferenceHandler
            if (handler == null || !isRunning || captureGen != sceneGenerationId) {
                try { cleanBitmap.recycle() } catch (_: Exception) {}
                isCaptureInFlight.set(false)
                lastAnchorCheckTimeMs = captureDoneMs
                if (isRunning && contextualWatcher.isTargetAppForeground) {
                    scheduleNextA11yCapture(adaptiveIntervalMs)
                }
                return@captureCleanWindowBitmap
            }

            val posted = handler.post {
                try {
                    if (isRunning && captureGen == sceneGenerationId) {
                        val (physW, physH) = InferenceBitmapPool.getPhysicalScreenSize(context)
                        cleanBitmapHandler.runSingleStage(
                            cleanBitmap = cleanBitmap,
                            windowBounds = windowBounds,
                            captureGen = captureGen,
                            captureTimestamp = captureTimestamp,
                            dtX = accumulatedScrollDx - startScrollX,
                            dtY = accumulatedScrollDy - startScrollY,
                            frameWidth = physW,
                            frameHeight = physH,
                            adaptiveIntervalMs = adaptiveIntervalMs,
                            isActive = { isRunning },
                            isCurrentGen = { it == sceneGenerationId },
                            detector = if (::halalifyDetector.isInitialized) halalifyDetector else null,
                            kltTracker = if (::kltTracker.isInitialized) kltTracker else null
                        )
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error in dispatched A11y inference")
                } finally {
                    try { cleanBitmap.recycle() } catch (_: Exception) {}
                    isCaptureInFlight.set(false)
                    lastAnchorCheckTimeMs = SystemClock.elapsedRealtime()
                    if (isRunning && contextualWatcher.isTargetAppForeground) {
                        scheduleNextA11yCapture(adaptiveIntervalMs)
                    }
                }
            }
            if (!posted) {
                try { cleanBitmap.recycle() } catch (_: Exception) {}
                isCaptureInFlight.set(false)
                lastAnchorCheckTimeMs = captureDoneMs
            }
        }
    }

    private fun triggerHeartbeatCheck() {
        val now = SystemClock.elapsedRealtime()
        val a11y = HisnAccessibilityService.instance
        val useCleanA11y = shouldUseCleanA11yCapture(
            sdkInt = Build.VERSION.SDK_INT,
            isA11yConnected = a11y != null,
            isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
        )
        if (useCleanA11y) {
            if (contextualWatcher.isTargetAppForeground &&
                !isCaptureInFlight.get() &&
                !isHalalifyInferring.get()
            ) {
                val minIntervalMs = maxOf(adaptiveIntervalMs, HEARTBEAT_INTERVAL_MS - 100L)
                if (now - lastAnchorCheckTimeMs >= minIntervalMs) {
                    scheduleNextA11yCapture(0L)
                }
            }
        } else {
            if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                blurOverlayManager.retainActiveRegions()
            }
        }
    }

    fun stop() {
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        isHalalifyInferring.set(false)
        metricsTracker.setMode("IDLE")
        onMetricsUpdated(metricsTracker.snapshot())

        val handler = inferenceHandler
        handler?.removeCallbacks(a11yCaptureRunnable)
        handler?.removeCallbacks(postScrollSettleRunnable)
        handler?.removeCallbacks(heartbeatRunnable)

        if (::contextualWatcher.isInitialized) {
            contextualWatcher.stop()
        }

        if (::kltTracker.isInitialized) {
            kltTracker.flush()
        }

        if (::blurOverlayManager.isInitialized) {
            try {
                blurOverlayManager.detachOverlay()
                blurOverlayManager.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing blurOverlayManager", e)
            }
        }

        val worker = inferenceThread
        inferenceThread = null
        inferenceHandler = null

        if (worker != null && worker.isAlive && handler != null) {
            handler.removeCallbacksAndMessages(null)
            handler.post {
                try { if (::halalifyDetector.isInitialized) halalifyDetector.close() } catch (e: Exception) { Log.e(TAG, "Error closing halalify", e) }
                bitmapPool.recycleAll()
                try { worker.quitSafely() } catch (e: Exception) { Log.d(TAG, "Non-critical: ${e.message}") }
            }
        } else {
            try { if (::halalifyDetector.isInitialized) halalifyDetector.close() } catch (e: Exception) { Log.e(TAG, "Error closing halalify", e) }
            bitmapPool.recycleAll()
        }
    }

    companion object {
        private const val TAG = "AiInferenceCoord"
        const val ANCHOR_INTERVAL_MS = 200L
        const val BASE_ADAPTIVE_INTERVAL_MS = 380L
        const val CONSTRAINED_ADAPTIVE_INTERVAL_MS = 550L
        const val MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS = 1100L
        const val POST_SCROLL_SETTLE_DELAY_MS = 150L
        const val HEARTBEAT_INTERVAL_MS = 900L
        const val STANDALONE_OVERLAY_PERSISTENCE_MS = 1800L

        internal fun computeNextAdaptiveIntervalMs(
            currentIntervalMs: Long,
            succeeded: Boolean,
            errorCode: Int
        ): Long {
            return when {
                succeeded -> {
                    if (currentIntervalMs > BASE_ADAPTIVE_INTERVAL_MS) {
                        maxOf(BASE_ADAPTIVE_INTERVAL_MS, currentIntervalMs - 100L)
                    } else {
                        BASE_ADAPTIVE_INTERVAL_MS
                    }
                }
                errorCode == 3 -> {
                    when {
                        currentIntervalMs < CONSTRAINED_ADAPTIVE_INTERVAL_MS -> CONSTRAINED_ADAPTIVE_INTERVAL_MS
                        currentIntervalMs < 800L -> 800L
                        else -> MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS
                    }
                }
                else -> currentIntervalMs
            }
        }

        @Volatile
        var activeInstance: AiInferenceCoordinator? = null
            private set

        internal fun shouldDismissOverlayOnScroll(isKltEnabled: Boolean, hasActiveRegions: Boolean): Boolean {
            return !isKltEnabled && hasActiveRegions
        }

        internal fun shouldUseCleanA11yCapture(
            sdkInt: Int,
            isA11yConnected: Boolean,
            isCleanWindowCaptureSupported: Boolean
        ): Boolean {
            return sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                isA11yConnected &&
                isCleanWindowCaptureSupported
        }
    }
}
