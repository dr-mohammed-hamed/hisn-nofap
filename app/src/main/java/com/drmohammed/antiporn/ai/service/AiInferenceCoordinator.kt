package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiBackendMode
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates AI inference models (Halalify), optical flow tracking (KLT),
 * contextual app gating, blur overlay rendering, and delegated accelerator lifecycle/hang guardrails.
 */
class AiInferenceCoordinator(
    context: Context,
    private val mainHandler: Handler? = null,
    private val onDetectionUpdated: (label: String, confidence: Float) -> Unit = { _, _ -> },
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit = {},
    private val isKltEnabled: Boolean = true
) {
    private val appContext: Context = context.applicationContext ?: context
    private val mainHandlerDelegate = lazy { mainHandler ?: Handler(Looper.getMainLooper()) }
    private val resolvedMainHandler: Handler by mainHandlerDelegate
    val metricsTracker = VisionAiMetricsTracker()

    @Volatile
    internal var watchdogPostDelayed: (Runnable, Long) -> Unit = { runnable, delayMs ->
        resolvedMainHandler.postDelayed(runnable, delayMs)
    }

    @Volatile
    internal var watchdogRemoveCallbacks: (Runnable) -> Unit = { runnable ->
        if (mainHandler != null || mainHandlerDelegate.isInitialized()) {
            resolvedMainHandler.removeCallbacks(runnable)
        }
    }

    fun getMetricsSnapshot(): VisionAiMetricsSnapshot = metricsTracker.snapshot()

    @Volatile
    private var inferenceThread: HandlerThread? = null

    @Volatile
    private var inferenceHandler: Handler? = null

    lateinit var kltTracker: KltOpticalFlowTracker
        private set

    @Volatile
    lateinit var halalifyDetector: HalalifyGenderDetector
        private set

    lateinit var blurOverlayManager: ScreenBlurOverlayManager
        private set
    lateinit var contextualWatcher: ContextualGatingWatcher
        private set

    private val isHalalifyInferring = AtomicBoolean(false)
    private val isStopped = AtomicBoolean(false)
    private val isDetectorWedgedOnGpu = AtomicBoolean(false)
    private val sceneGenerationId = AtomicLong(0L)
    private val sceneCommitLock = Any()
    private val scrollDeltaLock = Any()
    private var accumulatedScrollDx: Float = 0f
    private var accumulatedScrollDy: Float = 0f

    @Volatile
    private var lastVirtualFrameWidth: Int = 0

    @Volatile
    private var lastVirtualFrameHeight: Int = 0

    private val bitmapPool = InferenceBitmapPool()
    private val overlayRenderDelegate = OverlayBoxRenderDelegate(appContext, isKltEnabled)

    internal val hangWatcher by lazy {
        GpuRuntimeHangWatcher(
            isActive = { !isStopped.get() },
            postDelayed = { runnable, delayMs -> watchdogPostDelayed(runnable, delayMs) },
            removeCallbacks = { runnable -> watchdogRemoveCallbacks(runnable) },
            onHangDetected = ::handleGpuRuntimeHang
        )
    }

    internal val acceleratorHandler by lazy {
        AiAcceleratorLifecycleHandler(
            appContext = appContext,
            metricsTracker = metricsTracker,
            sceneCommitLock = sceneCommitLock,
            isStopped = { isStopped.get() },
            isRunning = { isRunning },
            isTargetAppForeground = { ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground },
            isHalalifyInferring = { isHalalifyInferring.get() },
            getInferenceHandler = { inferenceHandler },
            getCurrentDetector = { if (::halalifyDetector.isInitialized) halalifyDetector else null },
            swapDetectorLocked = { nextDetector ->
                val previous = if (::halalifyDetector.isInitialized) halalifyDetector else null
                halalifyDetector = nextDetector
                previous
            },
            onMetricsUpdated = onMetricsUpdated,
            onInferenceAttemptStarted = { delegateName -> hangWatcher.onInferenceAttemptStarted(delegateName) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() }
        )
    }

    internal var pendingGpuHotSwapDecision: AiAcceleratorDecision?
        get() = acceleratorHandler.pendingGpuHotSwapDecision
        set(value) {
            acceleratorHandler.pendingGpuHotSwapDecision = value
        }

    private val cleanBitmapHandler by lazy {
        CleanBitmapInferenceHandler(
            context = appContext,
            metricsTracker = metricsTracker,
            onMetricsUpdated = onMetricsUpdated,
            notifyDetectionUpdated = ::notifyDetectionUpdated,
            renderOverlayAfterAnchor = ::renderOverlayAfterAnchor,
            retainActiveOverlay = {
                if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                    blurOverlayManager.retainActiveRegions()
                }
            },
            clearOverlayImmediately = {
                overlayRenderDelegate.clearDrawnBoxes()
                if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                    blurOverlayManager.dismissFast()
                }
            },
            sceneCommitLock = sceneCommitLock,
            onInferenceAttemptStarted = { delegateName -> hangWatcher.onInferenceAttemptStarted(delegateName) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() },
            onInferenceAttemptSucceeded = { acceleratorHandler.onLiveInferenceSucceeded() },
            onInferenceAttemptError = { delegateName, err -> acceleratorHandler.onLiveGpuInferenceError(delegateName, err) }
        )
    }

    private val a11yCaptureHandler by lazy {
        A11yCaptureHandler(
            context = appContext,
            metricsTracker = metricsTracker,
            cleanBitmapHandler = cleanBitmapHandler,
            isCoordinatorRunning = { isRunning },
            isTargetForeground = { contextualWatcher.isTargetAppForeground },
            getInferenceHandler = { inferenceHandler },
            getSceneGenerationId = { sceneGenerationId.get() },
            getScrollDelta = ::readScrollDelta,
            getFrameDimensions = {
                if (isKltEnabled && lastVirtualFrameWidth > 0 && lastVirtualFrameHeight > 0) {
                    lastVirtualFrameWidth to lastVirtualFrameHeight
                } else {
                    InferenceBitmapPool.getPhysicalScreenSize(appContext)
                }
            },
            getDetector = { if (::halalifyDetector.isInitialized) halalifyDetector else null },
            getKltTracker = { if (::kltTracker.isInitialized) kltTracker else null },
            retainOverlayRegions = {
                if (isKltEnabled && ::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                    blurOverlayManager.retainActiveRegions()
                }
            },
            onStaticScreenFallback = ::onStaticScreen
        )
    }

    private val mediaProjectionAnchorHandler by lazy {
        MediaProjectionAnchorHandler(
            bitmapPool = bitmapPool,
            metricsTracker = metricsTracker,
            isHalalifyInferring = isHalalifyInferring,
            sceneCommitLock = sceneCommitLock,
            isCoordinatorRunning = { isRunning },
            getInferenceHandler = { inferenceHandler },
            getSceneGenerationId = { sceneGenerationId.get() },
            getScrollDelta = ::readScrollDelta,
            getAdaptiveIntervalMs = { a11yCaptureHandler.adaptiveIntervalMs },
            setLastAnchorCheckTimeMs = { a11yCaptureHandler.lastAnchorCheckTimeMs = it },
            getDetector = { if (::halalifyDetector.isInitialized) halalifyDetector else null },
            getKltTracker = { if (::kltTracker.isInitialized) kltTracker else null },
            notifyDetectionUpdated = ::notifyDetectionUpdated,
            onMetricsUpdated = onMetricsUpdated,
            renderOverlayAfterAnchor = ::renderOverlayAfterAnchor,
            onInferenceAttemptStarted = { delegateName -> hangWatcher.onInferenceAttemptStarted(delegateName) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() },
            onInferenceAttemptSucceeded = { acceleratorHandler.onLiveInferenceSucceeded() },
            onInferenceAttemptError = { delegateName, err -> acceleratorHandler.onLiveGpuInferenceError(delegateName, err) }
        )
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!isRunning || isStopped.get()) return
            try {
                if (::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground) {
                    triggerHeartbeatCheck()
                } else {
                    acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Heartbeat check error")
            } finally {
                if (isRunning && !isStopped.get()) {
                    inferenceHandler?.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                }
            }
        }
    }

    private var lastDiagnosticLogMs: Long = 0L

    @Volatile
    var initError: String = ""
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    private fun readScrollDelta(): Pair<Float, Float> = synchronized(scrollDeltaLock) {
        accumulatedScrollDx to accumulatedScrollDy
    }

    private fun addScrollDelta(dx: Float, dy: Float) {
        synchronized(scrollDeltaLock) {
            accumulatedScrollDx += dx
            accumulatedScrollDy += dy
        }
    }

    private fun resetScrollDelta() {
        synchronized(scrollDeltaLock) {
            accumulatedScrollDx = 0f
            accumulatedScrollDy = 0f
        }
    }

    fun setGeneralChangeRatio(ratio: Float) {
        if (::kltTracker.isInitialized) {
            kltTracker.lastGeneralChangeRatio = ratio
        }
    }

    fun initialize(onInitialized: (Boolean) -> Unit = {}) {
        isStopped.set(false)
        isDetectorWedgedOnGpu.set(false)
        acceleratorHandler.resetState()
        hangWatcher.reset()
        hangWatcher.start()

        val infThread = HandlerThread("AiInferenceWorker", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        infThread.start()
        inferenceThread = infThread
        val handler = Handler(infThread.looper)
        inferenceHandler = handler

        kltTracker = KltOpticalFlowTracker()
        blurOverlayManager = ScreenBlurOverlayManager(
            context = appContext,
            persistenceMs = if (isKltEnabled) ScreenBlurOverlayManager.DEFAULT_PERSISTENCE_MS else STANDALONE_OVERLAY_PERSISTENCE_MS
        ).apply {
            isKltTrackingActive = isKltEnabled
            onRegionsCleared = {
                overlayRenderDelegate.clearDrawnBoxes()
            }
        }

        contextualWatcher = ContextualGatingWatcher(
            appContext,
            onStateChanged = { isTarget, _ ->
                if (!isTarget) {
                    synchronized(sceneCommitLock) {
                        sceneGenerationId.incrementAndGet()
                        a11yCaptureHandler.cancelPendingCaptures()
                        cleanBitmapHandler.resetPipelineState()
                        if (::kltTracker.isInitialized) kltTracker.flush()
                        if (::blurOverlayManager.isInitialized) blurOverlayManager.dismissFast()
                    }
                    acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
                } else {
                    val a11y = HisnAccessibilityService.instance
                    if (shouldUseCleanA11yCapture(
                            sdkInt = Build.VERSION.SDK_INT,
                            isA11yConnected = a11y != null,
                            isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
                        )
                    ) {
                        a11yCaptureHandler.scheduleNextA11yCapture(0L)
                    }
                }
            }
        )
        contextualWatcher.start()

        handler.post {
            try {
                if (isStopped.get()) {
                    resolvedMainHandler.post { onInitialized(false) }
                    return@post
                }
                val detector = acceleratorHandler.initializeDetectorWithPolicy()
                if (detector == null) {
                    resolvedMainHandler.post { onInitialized(false) }
                    return@post
                }

                var committed = false
                synchronized(sceneCommitLock) {
                    if (!isStopped.get()) {
                        halalifyDetector = detector
                        metricsTracker.setMode(if (isKltEnabled) "MEDIA_PROJECTION" else "STANDALONE_A11Y")
                        metricsTracker.setAdaptiveIntervalMs(a11yCaptureHandler.adaptiveIntervalMs)
                        metricsTracker.setDelegateName(detector.activeDelegateName)
                        committed = true
                    }
                }
                if (!committed) {
                    runCatching { detector.close() }
                    resolvedMainHandler.post { onInitialized(false) }
                    return@post
                }

                val halalifyOk = detector.isInitialized
                if (!halalifyOk) {
                    initError = appContext.getString(R.string.ai_shield_error_init_failed)
                    metricsTracker.setInitError(initError)
                    if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
                        BlackBoxRecorder.record(
                            appContext,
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
                    Timber.tag(TAG).i("Halalify ready (delegate=%s)", detector.activeDelegateName)
                    resolvedMainHandler.post { onInitialized(true) }
                }
            } catch (e: Throwable) {
                if (isStopped.get()) {
                    resolvedMainHandler.post { onInitialized(false) }
                    return@post
                }
                initError = appContext.getString(R.string.ai_shield_error_init_exception, e.message ?: "")
                metricsTracker.setInitError(initError)
                if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
                    BlackBoxRecorder.record(
                        appContext,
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
        synchronized(sceneCommitLock) {
            if (isStopped.get()) return
            isRunning = true
            activeInstance = this
            isHalalifyInferring.set(false)
        }
        hangWatcher.reset()
        lastVirtualFrameWidth = 0
        lastVirtualFrameHeight = 0
        resetScrollDelta()
        a11yCaptureHandler.reset()
        mediaProjectionAnchorHandler.reset()
        cleanBitmapHandler.resetPipelineState()
        if (::kltTracker.isInitialized) kltTracker.flush()

        inferenceHandler?.removeCallbacks(heartbeatRunnable)
        inferenceHandler?.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        inferenceHandler?.post { acceleratorHandler.hydrateMetricsDiagnosticsIfUnknown() }

        hangWatcher.start()

        val isTargetFg = ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        if (!isTargetFg) {
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
        }

        val a11y = HisnAccessibilityService.instance
        if (isTargetFg &&
            shouldUseCleanA11yCapture(
                sdkInt = Build.VERSION.SDK_INT,
                isA11yConnected = a11y != null,
                isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
            )
        ) {
            a11yCaptureHandler.scheduleNextA11yCapture(0L)
        }
    }

    fun processFrame(image: Image, width: Int, height: Int) {
        if (!isRunning) return
        lastVirtualFrameWidth = width
        lastVirtualFrameHeight = height

        val now = SystemClock.elapsedRealtime()

        if (now - lastDiagnosticLogMs >= 2000L) {
            lastDiagnosticLogMs = now
            val fgPkg = contextualWatcher.currentForegroundPackage
            val isTarget = contextualWatcher.isTargetAppForeground
            Timber.tag(TAG).i("[ScreenAi Scan Active] Pkg: %s (Target: %b)", fgPkg, isTarget)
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
            addScrollDelta(kltTracker.lastGlobalDeltaX, kltTracker.lastGlobalDeltaY)

            if (trackedBoxes.isNotEmpty()) {
                overlayRenderDelegate.renderTrackedBoxesIfChanged(
                    paddedBoxes = kltTracker.getPaddedBoxes(),
                    blurOverlayManager = blurOverlayManager
                )
            } else {
                overlayRenderDelegate.clearDrawnBoxes()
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
            val effectiveIntervalMs = computeEffectiveCaptureDelayMs(
                baseAdaptiveIntervalMs = a11yCaptureHandler.adaptiveIntervalMs,
                consecutiveStaticSkips = cleanBitmapHandler.consecutiveStaticSkips
            )
            val shouldTrigger = !a11yCaptureHandler.isCaptureInFlight.get() &&
                (now - a11yCaptureHandler.lastAnchorCheckTimeMs >= effectiveIntervalMs)
            if (shouldTrigger) {
                a11yCaptureHandler.scheduleNextA11yCapture(0L)
            }
        } else {
            val anchorInterval = ANCHOR_INTERVAL_MS
            val shouldTriggerAnchor = !isHalalifyInferring.get() &&
                ((now - a11yCaptureHandler.lastAnchorCheckTimeMs >= anchorInterval) ||
                    (::kltTracker.isInitialized && !kltTracker.hasActiveTracks() && (now - a11yCaptureHandler.lastAnchorCheckTimeMs >= 50L)))

            if (shouldTriggerAnchor && isHalalifyInferring.compareAndSet(false, true)) {
                mediaProjectionAnchorHandler.dispatchAnchor(image, width, height, now)
            }
        }
    }

    private fun notifyDetectionUpdated(detections: List<HalalifyDetection>) {
        val topFemale = detections.filter { it.isFemale }.maxByOrNull { it.confidence }
            ?: detections.maxByOrNull { it.confidence }
        val label = if (topFemale != null) "female" else "clean"
        val maxConfidence = topFemale?.confidence ?: 0f
        resolvedMainHandler.post {
            try {
                onDetectionUpdated(label, maxConfidence)
            } catch (e: Exception) {
                Timber.tag(TAG).d("Non-critical error in onDetectionUpdated: %s", e.message)
            }
        }
    }

    private fun renderOverlayAfterAnchor(halalifyLatency: Long) {
        if (!::blurOverlayManager.isInitialized) return
        overlayRenderDelegate.renderOverlayAfterAnchor(
            halalifyLatency = halalifyLatency,
            kltTracker = if (::kltTracker.isInitialized) kltTracker else null,
            blurOverlayManager = blurOverlayManager,
            detector = if (::halalifyDetector.isInitialized) halalifyDetector else null
        )
    }

    fun onStaticScreen() {
        if (::kltTracker.isInitialized && !kltTracker.hasActiveTracks()) {
            resetScrollDelta()
        }
        if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
            blurOverlayManager.retainActiveRegions()
        }
        if (cleanBitmapHandler.consecutiveStaticSkips >= AiAcceleratorLifecycleHandler.STATIC_IDLE_HOT_SWAP_SKIP_THRESHOLD) {
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(
                isTargetForeground = ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground,
                allowStaticIdleFallback = true
            )
        }
    }

    fun onHardSceneCut() {
        synchronized(sceneCommitLock) {
            sceneGenerationId.incrementAndGet()
            resetScrollDelta()
            a11yCaptureHandler.lastAnchorCheckTimeMs = 0L
            overlayRenderDelegate.clearDrawnBoxes()
            cleanBitmapHandler.resetPipelineState()
            if (::kltTracker.isInitialized) {
                kltTracker.flush()
            }
            if (::blurOverlayManager.isInitialized) {
                blurOverlayManager.dismissFast()
            }
        }
    }

    /**
     * يُستدعى عند حدوث تمرير في التطبيق النشط (TYPE_VIEW_SCROLLED).
     * يعيد ضبط مؤقت الاستقرار Post-Scroll Settle Sweep ليعمل بعد 150ms من لحظة توقف التمرير.
     */
    fun onViewScrolled() {
        if (!isRunning || !contextualWatcher.isTargetAppForeground) return
        cleanBitmapHandler.forceNextFrameScan()
        if (!isKltEnabled) {
            synchronized(sceneCommitLock) {
                sceneGenerationId.incrementAndGet()
                if (::kltTracker.isInitialized) {
                    kltTracker.flush()
                }
                if (::blurOverlayManager.isInitialized &&
                    shouldDismissOverlayOnScroll(isKltEnabled, blurOverlayManager.hasActiveRegions)
                ) {
                    blurOverlayManager.dismissFast()
                }
            }
        }
        a11yCaptureHandler.schedulePostScrollSettleSweep(POST_SCROLL_SETTLE_DELAY_MS)
    }

    fun scheduleNextA11yCapture(delayMs: Long) {
        a11yCaptureHandler.scheduleNextA11yCapture(delayMs)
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
            a11yCaptureHandler.triggerHeartbeatIfIdle(now, isHalalifyInferring.get())
        } else {
            if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
                blurOverlayManager.retainActiveRegions()
            }
        }
    }

    fun stop() {
        val watcherToStop: ContextualGatingWatcher?
        synchronized(sceneCommitLock) {
            // Strictly idempotent so duplicate stop() calls never race cleanupExecutor against AiInferenceWorker.
            if (!isStopped.compareAndSet(false, true)) return
            isRunning = false
            acceleratorHandler.clearPendingHotSwap()
            hangWatcher.stop()
            sceneGenerationId.incrementAndGet()
            if (activeInstance === this) {
                activeInstance = null
            }
            isHalalifyInferring.set(false)
            metricsTracker.setMode("IDLE")
            onMetricsUpdated(metricsTracker.snapshot())

            val handler = inferenceHandler
            a11yCaptureHandler.cancelPendingCaptures()
            handler?.removeCallbacks(heartbeatRunnable)

            watcherToStop = if (::contextualWatcher.isInitialized) contextualWatcher else null

            if (::kltTracker.isInitialized) {
                kltTracker.flush()
            }

            if (::blurOverlayManager.isInitialized) {
                try {
                    blurOverlayManager.detachOverlay()
                    blurOverlayManager.close()
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error closing blurOverlayManager")
                }
            }

            val worker = inferenceThread
            inferenceThread = null
            inferenceHandler = null

            if (worker != null && worker.isAlive && handler != null && !isDetectorWedgedOnGpu.get()) {
                // Keep already-posted bitmap runnables queued so they observe isRunning=false
                // and release their double-buffer bitmap slots in finally before shutdown.
                val posted = handler.post {
                    runCleanupSafely()
                    try {
                        worker.quitSafely()
                    } catch (e: Exception) {
                        Timber.tag(TAG).d("Non-critical: %s", e.message)
                    }
                }
                if (!posted) {
                    cleanupExecutor.execute { runCleanupSafely() }
                }
            } else {
                cleanupExecutor.execute { runCleanupSafely() }
            }
        }
        // Stop watcher OUTSIDE sceneCommitLock to prevent AB-BA deadlock with ContextualGatingWatcher.
        watcherToStop?.stop()
    }

    private fun runCleanupSafely() {
        try {
            cleanBitmapHandler.resetPipelineState()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error resetting cleanBitmapHandler pipeline state")
        }
        if (!isDetectorWedgedOnGpu.get()) {
            try {
                if (::halalifyDetector.isInitialized) halalifyDetector.close()
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error closing halalify")
            }
        }
        try {
            bitmapPool.recycleAll()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error recycling bitmapPool")
        }
        acceleratorHandler.clearScratch()
    }

    internal fun onProbeCompleted(finalDecision: AiAcceleratorDecision) {
        acceleratorHandler.onProbeCompleted(finalDecision)
    }

    private fun handleGpuRuntimeHang(elapsedMs: Long) {
        isDetectorWedgedOnGpu.set(true)
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_VISION_AI,
            actionName = "GPU_RUNTIME_HANG",
            isSuccess = false,
            executionTimeMs = elapsedMs,
            errorDetails = "GPU inference exceeded ${GPU_RUNTIME_HANG_THRESHOLD_MS}ms"
        )
        Timber.tag(TAG).e(
            "GPU runtime hang detected (%dms >= %dms); downgrading policy and recovering to XNNPACK_ONLY",
            elapsedMs,
            GPU_RUNTIME_HANG_THRESHOLD_MS
        )
        GpuRuntimeHangWatcher.watchdogIoExecutor.execute {
            acceleratorHandler.persistHangDowngrade()
            recoverToFreshXnnpackWorkerAfterHang()
        }
    }

    private fun recoverToFreshXnnpackWorkerAfterHang() {
        if (isStopped.get()) return
        try {
            val recoveryDetector = HalalifyGenderDetector(
                context = appContext,
                backendMode = AiBackendMode.XNNPACK_ONLY,
                allowXnnpackFallback = false
            )
            if (!recoveryDetector.isInitialized || isStopped.get()) {
                recoveryDetector.close()
                if (!isStopped.get()) {
                    onMetricsUpdated(metricsTracker.snapshot())
                }
                return
            }

            val recoveryThread = HandlerThread("AiInferenceWorker-Recovery", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
            recoveryThread.start()
            val recoveryHandler = Handler(recoveryThread.looper)

            var recovered = false
            synchronized(sceneCommitLock) {
                if (!isStopped.get()) {
                    // Abandon wedged GPU worker/detector without blocking on close(); swap to fresh XNNPACK worker.
                    inferenceThread = recoveryThread
                    inferenceHandler = recoveryHandler
                    halalifyDetector = recoveryDetector
                    isDetectorWedgedOnGpu.set(false)
                    isHalalifyInferring.set(false)
                    a11yCaptureHandler.reset()
                    metricsTracker.setDelegateName(recoveryDetector.activeDelegateName)
                    if (isRunning) {
                        recoveryHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
                    }
                    recovered = true
                }
            }
            if (recovered) {
                onMetricsUpdated(metricsTracker.snapshot())
                Timber.tag(TAG).i("Recovered live Vision AI to fresh XNNPACK worker after GPU runtime hang")
            } else {
                recoveryDetector.close()
                recoveryThread.quitSafely()
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed recovering fresh XNNPACK worker after GPU runtime hang")
            if (!isStopped.get()) {
                onMetricsUpdated(metricsTracker.snapshot())
            }
        }
    }

    companion object {
        private const val TAG = "AiInferenceCoord"
        private val cleanupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AiCoordinatorCleanup").apply { isDaemon = true }
        }
        const val ANCHOR_INTERVAL_MS = 200L
        const val BASE_ADAPTIVE_INTERVAL_MS = 380L
        const val CONSTRAINED_ADAPTIVE_INTERVAL_MS = 550L
        const val MID_IDLE_BACKOFF_INTERVAL_MS = 650L
        const val MAX_IDLE_BACKOFF_INTERVAL_MS = 900L
        const val MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS = 1100L
        const val POST_SCROLL_SETTLE_DELAY_MS = 150L
        const val HEARTBEAT_INTERVAL_MS = 900L
        const val STANDALONE_OVERLAY_PERSISTENCE_MS = 1800L
        const val GPU_RUNTIME_WATCHDOG_POLL_MS = 2_000L
        const val GPU_RUNTIME_HANG_THRESHOLD_MS = 6_000L

        internal fun computeEffectiveCaptureDelayMs(
            baseAdaptiveIntervalMs: Long,
            consecutiveStaticSkips: Int
        ): Long {
            val idleDelay = when {
                consecutiveStaticSkips >= 6 -> MAX_IDLE_BACKOFF_INTERVAL_MS
                consecutiveStaticSkips >= 3 -> MID_IDLE_BACKOFF_INTERVAL_MS
                else -> baseAdaptiveIntervalMs
            }
            return maxOf(baseAdaptiveIntervalMs, idleDelay)
        }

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

        internal fun shouldExecuteIdleHotSwap(
            isRunning: Boolean,
            isTargetForeground: Boolean,
            hasPendingDecision: Boolean,
            currentDelegateName: String
        ): Boolean = AiAcceleratorLifecycleHandler.shouldExecuteIdleHotSwap(
            isRunning = isRunning,
            isTargetForeground = isTargetForeground,
            hasPendingDecision = hasPendingDecision,
            currentDelegateName = currentDelegateName
        )

        internal fun isGpuRuntimeHangDetected(
            startedAtMs: Long,
            nowMs: Long,
            thresholdMs: Long = GPU_RUNTIME_HANG_THRESHOLD_MS
        ): Boolean = GpuRuntimeHangWatcher.isGpuRuntimeHangDetected(
            startedAtMs = startedAtMs,
            nowMs = nowMs,
            thresholdMs = thresholdMs
        )
    }
}
