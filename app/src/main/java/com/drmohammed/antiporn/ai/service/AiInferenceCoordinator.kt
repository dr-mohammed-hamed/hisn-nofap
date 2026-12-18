package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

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
    internal var watchdogPostDelayed: (Runnable, Long) -> Unit = { r, d -> resolvedMainHandler.postDelayed(r, d) }

    @Volatile
    internal var watchdogRemoveCallbacks: (Runnable) -> Unit = { r ->
        if (mainHandler != null || mainHandlerDelegate.isInitialized()) resolvedMainHandler.removeCallbacks(r)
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
    private val isInitializingDetector = AtomicBoolean(false)
    private val sceneGenerationId = AtomicLong(0L)
    private var workerGeneration: Long = 0L
    private val sceneCommitLock = Any()
    private val scrollDeltaLock = Any()
    private var accumulatedScrollDx: Float = 0f
    private var accumulatedScrollDy: Float = 0f

    @Volatile
    private var isScreenInteractive: Boolean = true

    @Volatile
    private var isSystemUiObscuring: Boolean = false

    @Volatile
    private var halalifyDetectorConfidenceThreshold: Float = HalalifyGenderDetector.DEFAULT_CONFIDENCE_THRESHOLD

    @Volatile
    private var instantConfidenceThreshold: Float = KltOpticalFlowTracker.DEFAULT_INSTANT_CONFIDENCE_THRESHOLD

    @Volatile
    private var lastVirtualFrameWidth: Int = 0

    @Volatile
    private var lastVirtualFrameHeight: Int = 0

    private val bitmapPool = InferenceBitmapPool()
    private val overlayRenderDelegate = OverlayBoxRenderDelegate(appContext, isKltEnabled)

    internal val hangWatcher: GpuRuntimeHangWatcher by lazy {
        GpuRuntimeHangWatcher(
            isActive = { !isStopped.get() },
            postDelayed = { runnable, delayMs -> watchdogPostDelayed(runnable, delayMs) },
            removeCallbacks = { runnable -> watchdogRemoveCallbacks(runnable) },
            onHangDetected = { elapsedMs -> hangRecoveryHandler.handleGpuRuntimeHang(elapsedMs) }
        )
    }

    private val hangRecoveryHandler: GpuHangRecoveryHandler by lazy {
        GpuHangRecoveryHandler(
            appContext = appContext,
            metricsTracker = metricsTracker,
            sceneCommitLock = sceneCommitLock,
            isStopped = { isStopped.get() },
            isDetectorWedgedOnGpu = isDetectorWedgedOnGpu,
            getWorkerGeneration = { workerGeneration },
            getConfidenceThreshold = { halalifyDetectorConfidenceThreshold },
            persistHangDowngrade = { acceleratorHandler.persistHangDowngrade() },
            onMetricsUpdated = onMetricsUpdated,
            commitRecoveredWorker = { expectedWorkerGen, recoveryThread, recoveryHandler, recoveryDetector ->
                synchronized(sceneCommitLock) {
                    if (!isStopped.get() && workerGeneration == expectedWorkerGen) {
                        // Abandon wedged GPU worker/detector without blocking on close(); swap to fresh XNNPACK worker.
                        workerGeneration++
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
                        true
                    } else {
                        false
                    }
                }
            }
        )
    }

    internal val acceleratorHandler: AiAcceleratorLifecycleHandler by lazy {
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
                nextDetector.confidenceThreshold = halalifyDetectorConfidenceThreshold
                val previous = if (::halalifyDetector.isInitialized) halalifyDetector else null
                halalifyDetector = nextDetector
                previous
            },
            onMetricsUpdated = onMetricsUpdated,
            onInferenceAttemptStarted = { hangWatcher.onInferenceAttemptStarted(it) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() },
            isCaptureDue = {
                val elapsed = SystemClock.elapsedRealtime() - a11yCaptureHandler.lastAnchorCheckTimeMs
                val delay = computeEffectiveCaptureDelayMs(
                    baseAdaptiveIntervalMs = a11yCaptureHandler.adaptiveIntervalMs,
                    consecutiveStaticSkips = cleanBitmapHandler.consecutiveStaticSkips
                )
                a11yCaptureHandler.isCaptureInFlight.get() || elapsed >= (delay - 100L)
            }
        )
    }

    internal var pendingGpuHotSwapDecision: AiAcceleratorDecision?
        get() = acceleratorHandler.pendingGpuHotSwapDecision
        set(value) { acceleratorHandler.pendingGpuHotSwapDecision = value }

    private val cleanBitmapHandler: CleanBitmapInferenceHandler by lazy {
        CleanBitmapInferenceHandler(
            context = appContext,
            metricsTracker = metricsTracker,
            onMetricsUpdated = onMetricsUpdated,
            notifyDetectionUpdated = ::notifyDetectionUpdated,
            renderOverlayAfterAnchor = ::renderOverlayAfterAnchor,
            retainActiveOverlay = { if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) blurOverlayManager.retainActiveRegions() },
            clearOverlayImmediately = {
                overlayRenderDelegate.clearDrawnBoxes()
                if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) blurOverlayManager.dismissFast()
            },
            sceneCommitLock = sceneCommitLock,
            onInferenceAttemptStarted = { hangWatcher.onInferenceAttemptStarted(it) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() },
            onInferenceAttemptSucceeded = { acceleratorHandler.onLiveInferenceSucceeded() },
            onInferenceAttemptError = { d, e -> acceleratorHandler.onLiveGpuInferenceError(d, e) },
            onStaticScreenCallback = ::onStaticScreen
        )
    }

    private val a11yCaptureHandler: A11yCaptureHandler by lazy {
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
            retainOverlayRegions = { if (isKltEnabled && ::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) blurOverlayManager.retainActiveRegions() },
            onStaticScreenFallback = ::onStaticScreen,
            isScreenInteractive = { isScreenInteractive },
            isSystemUiObscuring = { isSystemUiObscuring },
            getTargetPackage = { if (::contextualWatcher.isInitialized) contextualWatcher.currentForegroundPackage.takeIf { it.isNotBlank() } else null },
            onTextOnlyPreGateSkipped = { resetSceneLocked(resetScroll = false) }
        )
    }

    private val mediaProjectionAnchorHandler: MediaProjectionAnchorHandler by lazy {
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
            onInferenceAttemptStarted = { hangWatcher.onInferenceAttemptStarted(it) },
            onInferenceAttemptFinished = { hangWatcher.onInferenceAttemptFinished() },
            onInferenceAttemptSucceeded = { acceleratorHandler.onLiveInferenceSucceeded() },
            onInferenceAttemptError = { d, e -> acceleratorHandler.onLiveGpuInferenceError(d, e) }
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

    private fun readScrollDelta(): Pair<Float, Float> = synchronized(scrollDeltaLock) { accumulatedScrollDx to accumulatedScrollDy }

    private fun addScrollDelta(dx: Float, dy: Float) {
        synchronized(scrollDeltaLock) { accumulatedScrollDx += dx; accumulatedScrollDy += dy }
    }

    private fun resetScrollDelta() {
        synchronized(scrollDeltaLock) { accumulatedScrollDx = 0f; accumulatedScrollDy = 0f }
    }

    fun setGeneralChangeRatio(ratio: Float) {
        if (::kltTracker.isInitialized) kltTracker.lastGeneralChangeRatio = ratio
    }

    fun initialize(onInitialized: (Boolean) -> Unit = {}) {
        isStopped.set(false)
        isDetectorWedgedOnGpu.set(false)
        isInitializingDetector.set(true)
        acceleratorHandler.resetState()
        hangWatcher.reset()
        hangWatcher.start()

        val initWorkerGen: Long
        val infThread = HandlerThread("AiInferenceWorker", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        infThread.start()
        val handler = Handler(infThread.looper)
        synchronized(sceneCommitLock) {
            initWorkerGen = ++workerGeneration
            inferenceThread = infThread
            inferenceHandler = handler
        }

        kltTracker = KltOpticalFlowTracker().apply {
            instantConfidenceThreshold = this@AiInferenceCoordinator.instantConfidenceThreshold
        }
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
                    resetSceneLocked(resetScroll = false, resetPipeline = true, cancelCaptures = true)
                    acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
                } else if (isScreenInteractive && !isSystemUiObscuring) {
                    scheduleCleanA11yCaptureIfReady(0L)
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
                refreshSensitivityFromPolicy()

                val detector = acceleratorHandler.initializeDetectorWithPolicy()
                if (detector == null) {
                    resolvedMainHandler.post { onInitialized(false) }
                    return@post
                }
                detector.confidenceThreshold = halalifyDetectorConfidenceThreshold

                var committed = false
                synchronized(sceneCommitLock) {
                    if (!isStopped.get() && workerGeneration == initWorkerGen) {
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

                if (!detector.isInitialized) {
                    initError = appContext.getString(R.string.ai_shield_error_init_failed)
                    recordInitFailed(initError)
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
                recordInitFailed(initError)
                Timber.tag(TAG).e(e, "Failed to initialize detector")
                resolvedMainHandler.post { onInitialized(false) }
            } finally {
                isInitializingDetector.set(false)
            }
        }
    }

    private fun recordInitFailed(errorDetails: String) {
        metricsTracker.setInitError(errorDetails)
        if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
            BlackBoxRecorder.record(appContext, BlackBoxRecorder.TAG_VISION_AI, "INIT_FAILED", isSuccess = false, errorDetails = errorDetails)
        }
        onMetricsUpdated(metricsTracker.snapshot())
    }

    private fun refreshSensitivityFromPolicy() {
        val sensitivity = runCatching {
            PolicyRepository.getInstance(appContext).getCurrentPolicy().screenAiSensitivity
        }.getOrDefault(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED)
        applySensitivityProfile(sensitivity)
    }

    fun start() {
        synchronized(sceneCommitLock) {
            if (isStopped.get()) return
            isRunning = true
            activeInstance = this
            isHalalifyInferring.set(false)
        }
        refreshSensitivityFromPolicy()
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

        if (!isInitializingDetector.get()) {
            hangWatcher.start()
        }

        val isTargetFg = ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        if (!isTargetFg) {
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
        }

        if (isTargetFg && isScreenInteractive && !isSystemUiObscuring) {
            scheduleCleanA11yCaptureIfReady(0L)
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
            val trackedBoxes = kltTracker.update(plane.buffer, width, height, rowStride, pixelStride, now)
            addScrollDelta(kltTracker.lastGlobalDeltaX, kltTracker.lastGlobalDeltaY)

            if (trackedBoxes.isNotEmpty()) {
                overlayRenderDelegate.renderTrackedBoxesIfChanged(kltTracker.getPaddedBoxes(), blurOverlayManager)
            } else {
                overlayRenderDelegate.clearDrawnBoxes()
                blurOverlayManager.updateRegions(emptyList())
            }
        }

        // 2. Async Anchor Path: Clean A11y Screenshot (API 34+ with active A11y) OR MediaProjection Fallback
        if (!isScreenInteractive || isSystemUiObscuring) return

        if (isCleanA11yCaptureReady()) {
            val effectiveIntervalMs = computeEffectiveCaptureDelayMs(
                baseAdaptiveIntervalMs = a11yCaptureHandler.adaptiveIntervalMs,
                consecutiveStaticSkips = cleanBitmapHandler.consecutiveStaticSkips
            )
            if (!a11yCaptureHandler.isCaptureInFlight.get() && (now - a11yCaptureHandler.lastAnchorCheckTimeMs >= effectiveIntervalMs)) {
                a11yCaptureHandler.scheduleNextA11yCaptureIfNotScheduled(0L)
            }
        } else {
            val anchorInterval = if (::kltTracker.isInitialized && !kltTracker.hasActiveTracks()) {
                IDLE_PROJECTION_ANCHOR_INTERVAL_MS
            } else {
                ANCHOR_INTERVAL_MS
            }
            val shouldTriggerAnchor = !isHalalifyInferring.get() &&
                (now - a11yCaptureHandler.lastAnchorCheckTimeMs >= anchorInterval)

            if (shouldTriggerAnchor && isHalalifyInferring.compareAndSet(false, true)) {
                mediaProjectionAnchorHandler.dispatchAnchor(image, width, height, now)
            }
        }
    }

    private fun notifyDetectionUpdated(detections: List<HalalifyDetection>) {
        val topFemale = detections.filter { it.isFemale }.maxByOrNull { it.confidence }
        val label = if (topFemale != null && topFemale.isFemale) "female" else "clean"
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

    private fun isCleanA11yCaptureReady(): Boolean {
        val a11y = HisnAccessibilityService.instance
        return shouldUseCleanA11yCapture(
            sdkInt = Build.VERSION.SDK_INT,
            isA11yConnected = a11y != null,
            isCleanWindowCaptureSupported = a11y?.isCleanWindowCaptureSupported() == true
        )
    }

    private fun scheduleCleanA11yCaptureIfReady(delayMs: Long = 0L) {
        if (isCleanA11yCaptureReady()) {
            a11yCaptureHandler.scheduleNextA11yCapture(delayMs)
        }
    }

    private fun resetSceneLocked(
        resetScroll: Boolean = true,
        resetPipeline: Boolean = false,
        cancelCaptures: Boolean = false,
        resetAnchorTimer: Boolean = false,
        resetA11yHandler: Boolean = false,
        flushKlt: Boolean = true
    ) {
        synchronized(sceneCommitLock) {
            sceneGenerationId.incrementAndGet()
            if (resetScroll) resetScrollDelta()
            if (resetAnchorTimer) a11yCaptureHandler.lastAnchorCheckTimeMs = 0L
            if (cancelCaptures) a11yCaptureHandler.cancelPendingCaptures()
            if (resetA11yHandler) a11yCaptureHandler.reset()
            overlayRenderDelegate.clearDrawnBoxes()
            if (resetPipeline) cleanBitmapHandler.resetPipelineState()
            if (flushKlt && ::kltTracker.isInitialized) kltTracker.flush()
            if (::blurOverlayManager.isInitialized) blurOverlayManager.dismissFast()
        }
    }

    fun onHardSceneCut() {
        resetSceneLocked(resetPipeline = true, resetAnchorTimer = true)
    }

    /**
     * يُستدعى عند حدوث تمرير في التطبيق النشط (TYPE_VIEW_SCROLLED).
     * يترجم الصناديق النشطة لحظياً بمعدل 60Hz وفق إزاحة التمرير [scrollDeltaX]/[scrollDeltaY]
     * داخل حدود الحاوية [containerBounds]، ويعيد ضبط مؤقت الاستقرار Post-Scroll Settle Sweep.
     */
    @JvmOverloads
    fun onViewScrolled(
        scrollDeltaX: Int = 0,
        scrollDeltaY: Int = 0,
        containerBounds: Rect? = null
    ) {
        if (!isRunning || !contextualWatcher.isTargetAppForeground || !isScreenInteractive || isSystemUiObscuring) return
        cleanBitmapHandler.forceNextFrameScan()
        if (!isKltEnabled && ::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
            val safeDx = if (scrollDeltaX == Int.MIN_VALUE) 0 else scrollDeltaX
            val safeDy = if (scrollDeltaY == Int.MIN_VALUE) 0 else scrollDeltaY
            val (screenWidth, screenHeight) = InferenceBitmapPool.getPhysicalScreenSize(appContext)
            val isHugeJump = abs(safeDx) >= screenWidth ||
                abs(safeDy) >= screenHeight ||
                abs(safeDy) > (screenHeight * HUGE_SCROLL_JUMP_RATIO)
            if (isHugeJump) {
                resetSceneLocked()
            } else if (safeDx != 0 || safeDy != 0) {
                val dxPx = -safeDx.toFloat()
                val dyPx = -safeDy.toFloat()
                val sw = screenWidth.coerceAtLeast(1).toFloat()
                val sh = screenHeight.coerceAtLeast(1).toFloat()
                val clipNorm = containerBounds?.let { bounds ->
                    TrackedModestyBox.createRectF(
                        (bounds.left / sw).coerceIn(0f, 1f),
                        (bounds.top / sh).coerceIn(0f, 1f),
                        (bounds.right / sw).coerceIn(0f, 1f),
                        (bounds.bottom / sh).coerceIn(0f, 1f)
                    )
                }
                if (::kltTracker.isInitialized) {
                    kltTracker.translateTracksInNormBounds(dxPx / sw, dyPx / sh, clipNorm)
                }
                addScrollDelta(dxPx, dyPx)
                overlayRenderDelegate.clearDrawnBoxes()
                blurOverlayManager.translateRegionsInBounds(dx = dxPx, dy = dyPx, clipBounds = containerBounds)
            } else {
                resetSceneLocked()
            }
        }
        a11yCaptureHandler.schedulePostScrollSettleSweep(POST_SCROLL_SETTLE_DELAY_MS)
    }

    fun onScreenInteractiveChanged(isInteractive: Boolean) {
        isScreenInteractive = isInteractive
        if (!isInteractive) {
            a11yCaptureHandler.cancelPendingCaptures()
            resetSceneLocked(resetPipeline = true)
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
        } else if (isRunning && !isStopped.get() && !isSystemUiObscuring &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            scheduleCleanA11yCaptureIfReady(0L)
        }
    }

    fun onDisplayConfigurationChanged() {
        resetSceneLocked(resetPipeline = true, cancelCaptures = true, resetA11yHandler = true)
        if (isRunning && !isStopped.get() && isScreenInteractive && !isSystemUiObscuring &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            scheduleCleanA11yCaptureIfReady(100L)
        }
    }

    fun onSystemUiShadeChanged(isObscuring: Boolean) {
        isSystemUiObscuring = isObscuring
        if (isObscuring) {
            a11yCaptureHandler.cancelPendingCaptures()
            resetSceneLocked(resetScroll = false, flushKlt = false)
        } else if (isRunning && !isStopped.get() && isScreenInteractive &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            cleanBitmapHandler.forceNextFrameScan()
            scheduleCleanA11yCaptureIfReady(0L)
        }
    }

    fun triggerManualGpuReprobe() {
        if (isStopped.get()) return
        metricsTracker.setAcceleratorDiagnostics(
            probeStatus = AiProbeStatus.PROBING.name,
            probeReason = AiProbeReason.NONE.name,
            gpuMedianMs = 0L,
            xnnpackMedianMs = 0L
        )
        onMetricsUpdated(metricsTracker.snapshot())
        GpuRuntimeHangWatcher.watchdogIoExecutor.execute {
            try {
                if (isStopped.get()) return@execute
                AiAcceleratorProbeCoordinator.resetAndReprobe(appContext) { decision ->
                    onProbeCompleted(decision)
                }
            } catch (t: Throwable) {
                Timber.tag(TAG).e(t, "Manual GPU reprobe failed")
                acceleratorHandler.hydrateMetricsDiagnosticsIfUnknown()
            }
        }
    }

    fun applySensitivityProfile(mode: String) {
        when (DevicePolicyBundle.normalizeScreenAiSensitivity(mode)) {
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT -> applySensitivityThresholds(0.30f, 0.30f)
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET -> applySensitivityThresholds(0.45f, 0.60f)
            else -> applySensitivityThresholds(0.35f, 0.55f)
        }
    }

    fun applySensitivityThresholds(minThreshold: Float, instantThreshold: Float) {
        val clampedMin = minThreshold.coerceIn(0.15f, 0.90f)
        val clampedInstant = instantThreshold.coerceIn(clampedMin, 0.95f)
        halalifyDetectorConfidenceThreshold = clampedMin
        instantConfidenceThreshold = clampedInstant
        if (::halalifyDetector.isInitialized) {
            halalifyDetector.confidenceThreshold = clampedMin
        }
        if (::kltTracker.isInitialized) {
            kltTracker.instantConfidenceThreshold = clampedInstant
        }
        cleanBitmapHandler.clearCropCache()
    }

    fun scheduleNextA11yCapture(delayMs: Long) {
        a11yCaptureHandler.scheduleNextA11yCapture(delayMs)
    }

    private fun triggerHeartbeatCheck() {
        val now = SystemClock.elapsedRealtime()
        if (isCleanA11yCaptureReady()) {
            a11yCaptureHandler.triggerHeartbeatIfIdle(now, isHalalifyInferring.get())
        } else if (::blurOverlayManager.isInitialized && blurOverlayManager.hasActiveRegions) {
            blurOverlayManager.retainActiveRegions()
        }
    }

    fun stop() {
        val watcherToStop: ContextualGatingWatcher?
        synchronized(sceneCommitLock) {
            // Strictly idempotent so duplicate stop() calls never race cleanupExecutor against AiInferenceWorker.
            if (!isStopped.compareAndSet(false, true)) return
            isRunning = false
            workerGeneration++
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

            if (::kltTracker.isInitialized) kltTracker.flush()
            if (::blurOverlayManager.isInitialized) {
                runCatching {
                    blurOverlayManager.detachOverlay()
                    blurOverlayManager.close()
                }.onFailure { Timber.tag(TAG).e(it, "Error closing blurOverlayManager") }
            }

            val worker = inferenceThread
            inferenceThread = null
            inferenceHandler = null

            if (worker != null && worker.isAlive && handler != null && !isDetectorWedgedOnGpu.get()) {
                // Keep already-posted bitmap runnables queued so they observe isRunning=false
                // and release their double-buffer bitmap slots in finally before shutdown.
                val posted = handler.post {
                    runCleanupSafely()
                    runCatching { worker.quitSafely() }.onFailure { Timber.tag(TAG).d("Non-critical: %s", it.message) }
                }
                if (!posted) cleanupExecutor.execute { runCleanupSafely() }
            } else {
                cleanupExecutor.execute { runCleanupSafely() }
            }
        }
        // Stop watcher OUTSIDE sceneCommitLock to prevent AB-BA deadlock with ContextualGatingWatcher.
        watcherToStop?.stop()
    }

    private fun runCleanupSafely() {
        runCatching { cleanBitmapHandler.resetPipelineState() }
            .onFailure { Timber.tag(TAG).e(it, "Error resetting cleanBitmapHandler pipeline state") }
        if (!isDetectorWedgedOnGpu.get()) {
            runCatching { if (::halalifyDetector.isInitialized) halalifyDetector.close() }
                .onFailure { Timber.tag(TAG).e(it, "Error closing halalify") }
        }
        runCatching { bitmapPool.recycleAll() }
            .onFailure { Timber.tag(TAG).e(it, "Error recycling bitmapPool") }
        acceleratorHandler.clearScratch()
    }

    internal fun onProbeCompleted(finalDecision: AiAcceleratorDecision) {
        acceleratorHandler.onProbeCompleted(finalDecision)
    }

    companion object {
        private const val TAG = "AiInferenceCoord"
        private val cleanupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AiCoordinatorCleanup").apply { isDaemon = true }
        }
        const val ANCHOR_INTERVAL_MS = 200L
        const val IDLE_PROJECTION_ANCHOR_INTERVAL_MS = 250L
        const val BASE_ADAPTIVE_INTERVAL_MS = 380L
        const val CONSTRAINED_ADAPTIVE_INTERVAL_MS = 550L
        const val MID_IDLE_BACKOFF_INTERVAL_MS = 650L
        const val MAX_IDLE_BACKOFF_INTERVAL_MS = 900L
        const val MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS = 1100L
        const val POST_SCROLL_SETTLE_DELAY_MS = 150L
        const val HEARTBEAT_INTERVAL_MS = 900L
        const val STANDALONE_OVERLAY_PERSISTENCE_MS = 650L
        const val GPU_RUNTIME_WATCHDOG_POLL_MS = 2_000L
        const val GPU_RUNTIME_HANG_THRESHOLD_MS = 6_000L
        private const val HUGE_SCROLL_JUMP_RATIO = 0.65f

        internal fun computeEffectiveCaptureDelayMs(baseAdaptiveIntervalMs: Long, consecutiveStaticSkips: Int): Long {
            val idleDelay = when {
                consecutiveStaticSkips >= 6 -> MAX_IDLE_BACKOFF_INTERVAL_MS
                consecutiveStaticSkips >= 3 -> MID_IDLE_BACKOFF_INTERVAL_MS
                else -> baseAdaptiveIntervalMs
            }
            return maxOf(baseAdaptiveIntervalMs, idleDelay)
        }

        internal fun computeNextAdaptiveIntervalMs(currentIntervalMs: Long, succeeded: Boolean, errorCode: Int): Long = when {
            succeeded -> if (currentIntervalMs > BASE_ADAPTIVE_INTERVAL_MS) {
                maxOf(BASE_ADAPTIVE_INTERVAL_MS, currentIntervalMs - 100L)
            } else {
                BASE_ADAPTIVE_INTERVAL_MS
            }
            errorCode == 3 -> when {
                currentIntervalMs < CONSTRAINED_ADAPTIVE_INTERVAL_MS -> CONSTRAINED_ADAPTIVE_INTERVAL_MS
                currentIntervalMs < 800L -> 800L
                else -> MAX_CONSTRAINED_ADAPTIVE_INTERVAL_MS
            }
            else -> currentIntervalMs
        }

        @Volatile
        var activeInstance: AiInferenceCoordinator? = null
            private set

        internal fun shouldDismissOverlayOnScroll(isKltEnabled: Boolean, hasActiveRegions: Boolean): Boolean =
            !isKltEnabled && hasActiveRegions

        internal fun shouldUseCleanA11yCapture(sdkInt: Int, isA11yConnected: Boolean, isCleanWindowCaptureSupported: Boolean): Boolean =
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isA11yConnected && isCleanWindowCaptureSupported

        internal fun shouldExecuteIdleHotSwap(
            isRunning: Boolean,
            isTargetForeground: Boolean,
            hasPendingDecision: Boolean,
            currentDelegateName: String
        ): Boolean = AiAcceleratorLifecycleHandler.shouldExecuteIdleHotSwap(
            isRunning, isTargetForeground, hasPendingDecision, currentDelegateName
        )

        internal fun isGpuRuntimeHangDetected(
            startedAtMs: Long,
            nowMs: Long,
            thresholdMs: Long = GPU_RUNTIME_HANG_THRESHOLD_MS
        ): Boolean = GpuRuntimeHangWatcher.isGpuRuntimeHangDetected(startedAtMs, nowMs, thresholdMs)
    }
}
