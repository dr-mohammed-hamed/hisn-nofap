package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.pipeline.FrameDifferencer
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.MotionResolver
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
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
    internal var watchdogPostDelayed: (Runnable, Long) -> Unit = { r, d -> resolvedMainHandler.postDelayed(r, d) }

    @Volatile
    internal var watchdogRemoveCallbacks: (Runnable) -> Unit = { r ->
        if (mainHandler != null || mainHandlerDelegate.isInitialized()) resolvedMainHandler.removeCallbacks(r)
    }

    var onOverlayMasksDrawn: ((List<FrameDifferencer.NormalizedMaskRect>) -> Unit)? = null

    private val coverDelegate: AiCoordinatorCoverDelegate by lazy {
        AiCoordinatorCoverDelegate(
            appContext = appContext,
            metricsTracker = metricsTracker,
            overlayRenderDelegate = overlayRenderDelegate,
            isKltEnabled = isKltEnabled,
            isCleanA11yCaptureReady = ::isCleanA11yCaptureReady,
            isRunning = { isRunning },
            getPolicySnapshot = { currentPolicySnapshot },
            getSceneGenerationId = { sceneGenerationId.get() },
            getBlurOverlayManagerOrNull = { if (::blurOverlayManager.isInitialized) blurOverlayManager else null },
            postDelayed = { runnable, delayMs -> watchdogPostDelayed(runnable, delayMs) },
            removeCallbacks = { runnable -> watchdogRemoveCallbacks(runnable) },
            notifyMetricsUpdated = { onMetricsUpdated(metricsTracker.snapshot()) }
        )
    }

    internal val precautionaryCoverController: PrecautionaryCoverController
        get() = coverDelegate.controller

    fun getRuntimeProtectionStatus(): PrecautionaryCoverController.RuntimeProtectionStatus =
        coverDelegate.getRuntimeProtectionStatus()

    private fun publishRuntimeProtectionStatus(status: PrecautionaryCoverController.RuntimeProtectionStatus) {
        coverDelegate.publishRuntimeProtectionStatus(status)
    }

    private fun resolveEffectiveTargetPackage(rawPkg: String): String =
        rawPkg.ifBlank { FAIL_CLOSED_UNKNOWN_PACKAGE }

    private fun syncCoverCapabilities() {
        coverDelegate.syncCoverCapabilities()
    }

    @androidx.annotation.VisibleForTesting
    internal var targetWindowBoundsProvider: (String) -> AiSceneSession.SceneWindowBounds = { pkg ->
        HisnAccessibilityService.instance?.resolveTargetContentBounds(pkg)
            ?: AiSceneSession.SceneWindowBounds()
    }

    internal fun triggerCoverSceneTransition(
        sceneGen: Long,
        targetBounds: List<PrecautionaryCoverController.CoverRect> = resolveCurrentTrustedCoverBounds()
    ) {
        coverDelegate.triggerSceneTransition(sceneGen, targetBounds)
    }

    private fun resolveCurrentTrustedCoverBounds(): List<PrecautionaryCoverController.CoverRect> {
        val (sw, sh) = overlayRenderDelegate.screenSizeProvider()
        val identity = sceneSession.currentIdentity()
        val resolvedBounds = if (identity.windowBounds.isValid) {
            identity.windowBounds
        } else {
            val fresh = targetWindowBoundsProvider(identity.targetPackage)
            if (fresh.isValid && identity.targetPackage.isNotBlank()) {
                sceneSession.onTargetEnteredOrChanged(
                    targetPackage = identity.targetPackage,
                    windowId = identity.windowId,
                    displayId = identity.displayId,
                    rotation = identity.rotation,
                    windowBounds = fresh
                )
            }
            fresh
        }
        return AiCoordinatorCoverDelegate.computeTrustedCoverBounds(
            windowBounds = resolvedBounds,
            screenWidth = sw,
            screenHeight = sh
        )
    }

    internal fun handleOwnedSnapshotCaptured(sceneGen: Long) {
        coverDelegate.handleOwnedSnapshotCaptured(sceneGen)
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
    internal val sceneSession = AiSceneSession()
    internal val motionResolver = MotionResolver()
    private val sceneGenerationId = AtomicLong(0L)
    private var workerGeneration: Long = 0L
    private val sceneCommitLock = Any()

    private val motionHandler: AiCoordinatorMotionHandler by lazy {
        AiCoordinatorMotionHandler(
            isKltEnabled = isKltEnabled,
            sceneSession = sceneSession,
            motionResolver = motionResolver,
            sceneGenerationId = sceneGenerationId,
            isHalalifyInferring = isHalalifyInferring,
            overlayRenderDelegate = overlayRenderDelegate,
            a11yCaptureHandler = a11yCaptureHandler,
            cleanBitmapHandler = cleanBitmapHandler,
            mediaProjectionAnchorHandler = mediaProjectionAnchorHandler,
            isRunning = { isRunning },
            isScreenInteractive = { isScreenInteractive },
            isSystemUiObscuring = { isSystemUiObscuring },
            isCleanA11yCaptureReady = ::isCleanA11yCaptureReady,
            getContextualWatcher = { contextualWatcher },
            getKltTrackerOrNull = { if (::kltTracker.isInitialized) kltTracker else null },
            getBlurOverlayManagerOrNull = { if (::blurOverlayManager.isInitialized) blurOverlayManager else null },
            resetSceneForScroll = { resetSceneLocked(resetPipeline = false, resetAnchorTimer = true) },
            onMotionUpdatedForCurtain = {
                coverDelegate.syncPartialBoxesIfCurtainActive(
                    if (::kltTracker.isInitialized) kltTracker else null
                )
            }
        )
    }

    private val policyDelegate: AiCoordinatorPolicyDelegate by lazy {
        AiCoordinatorPolicyDelegate(
            appContext = appContext,
            sceneCommitLock = sceneCommitLock,
            sceneSession = sceneSession,
            sceneGenerationId = sceneGenerationId,
            coverDelegate = coverDelegate,
            a11yCaptureHandler = a11yCaptureHandler,
            mediaProjectionAnchorHandler = mediaProjectionAnchorHandler,
            cleanBitmapHandler = cleanBitmapHandler,
            isRunning = { isRunning },
            getDetectorOrNull = { if (::halalifyDetector.isInitialized) halalifyDetector else null },
            getKltTrackerOrNull = { if (::kltTracker.isInitialized) kltTracker else null },
            getBlurOverlayManagerOrNull = { if (::blurOverlayManager.isInitialized) blurOverlayManager else null },
            reevaluateForegroundAndSyncScene = {
                if (::contextualWatcher.isInitialized) {
                    contextualWatcher.reevaluateCurrentForeground()
                }
                syncActiveSceneIfForeground()
            },
            notifyMetricsUpdated = { onMetricsUpdated(metricsTracker.snapshot()) },
            scheduleNextA11yCapture = ::scheduleNextA11yCapture
        )
    }

    @Volatile
    private var isScreenInteractive: Boolean = true

    @Volatile
    private var isSystemUiObscuring: Boolean = false

    private val halalifyDetectorConfidenceThreshold: Float
        get() = policyDelegate.halalifyDetectorConfidenceThreshold

    private val instantConfidenceThreshold: Float
        get() = policyDelegate.instantConfidenceThreshold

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
            canIsolateWorker = { mediaProjectionAnchorHandler.canIsolateAnotherWorker() },
            onRecoveryExhausted = {
                synchronized(sceneCommitLock) {
                    val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = true, isScannerStopped = true)
                    publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
                    metricsTracker.setInitError("RECOVERY_EXHAUSTED")
                }
            },
            commitRecoveredWorker = { expectedWorkerGen, recoveryThread, recoveryHandler, recoveryDetector ->
                synchronized(sceneCommitLock) {
                    if (!isStopped.get() && workerGeneration == expectedWorkerGen) {
                        val nextWorkerGen = workerGeneration + 1L
                        val rotated = AiCoordinatorInitHelper.resetSceneStateForRecoveredWorker(
                            expectedWorkerGen = expectedWorkerGen,
                            bitmapPool = bitmapPool,
                            mediaProjectionAnchorHandler = mediaProjectionAnchorHandler,
                            a11yCaptureHandler = a11yCaptureHandler,
                            sceneSession = sceneSession,
                            sceneGenerationId = sceneGenerationId,
                            nextWorkerGen = nextWorkerGen,
                            overlayRenderDelegate = overlayRenderDelegate,
                            precautionaryCoverController = precautionaryCoverController,
                            publishRuntimeProtectionStatus = ::publishRuntimeProtectionStatus,
                            blurOverlayManager = if (::blurOverlayManager.isInitialized) blurOverlayManager else null
                        )
                        if (!rotated) {
                            val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = true, isScannerStopped = true)
                            publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
                            metricsTracker.setInitError("RECOVERY_EXHAUSTED")
                            return@synchronized false
                        }
                        workerGeneration = nextWorkerGen
                        inferenceThread = recoveryThread
                        inferenceHandler = recoveryHandler
                        halalifyDetector = recoveryDetector
                        isDetectorWedgedOnGpu.set(false)
                        isHalalifyInferring.set(false)
                        reapplyCurrentPolicySnapshotLocked()
                        metricsTracker.setDelegateName(recoveryDetector.activeDelegateName)
                        if (isRunning) recoveryHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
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
                val previous = if (::halalifyDetector.isInitialized) halalifyDetector else null
                halalifyDetector = nextDetector
                reapplyCurrentPolicySnapshotLocked()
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
            onStaticScreenCallback = ::onStaticScreen,
            onCleanSceneCut = ::beginCleanScene
        )
    }

    private val a11yCaptureHandler: A11yCaptureHandler by lazy {
        A11yCaptureHandler(
            context = appContext,
            metricsTracker = metricsTracker,
            cleanBitmapHandler = cleanBitmapHandler,
            isCoordinatorRunning = { isRunning },
            isTargetForeground = { ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground },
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
            hasSuspicionOrActiveTracks = {
                ::kltTracker.isInitialized && (kltTracker.hasRenderableBoxes() || kltTracker.hasPendingCandidates())
            },
            onCleanWindowResult = ::observeCleanWindow
        )
    }

    private fun observeCleanWindow(generation: Long, bounds: Rect?) = synchronized(sceneCommitLock) {
        if (!isRunning || generation != sceneGenerationId.get() || !sceneSession.isSceneActive()) return@synchronized
        val observed = bounds?.let { AiSceneSession.SceneWindowBounds(it.left, it.top, it.right, it.bottom) }
        val verified = observed?.isValid == true
        if (observed != null && verified) sceneSession.updateWindowBounds(generation, observed)
        if (coverDelegate.isCleanWindowCaptureVerified() == verified) return@synchronized
        coverDelegate.markCleanWindowCaptureVerified(verified)
        if (verified && coverDelegate.resolveEffectiveConfiguredLevel() == AiProtectionLevel.MAXIMUM) {
            triggerCoverSceneTransition(generation)
        } else {
            syncCoverCapabilities()
        }
    }

    private fun beginCleanScene(generation: Long): Long? = synchronized(sceneCommitLock) {
        if (!isRunning || generation != sceneGenerationId.get() || !sceneSession.isSceneActive()) return@synchronized null
        if (!coverDelegate.isCleanWindowCaptureVerified()) return@synchronized generation
        // The snapshot that exposed the cut already belongs to the new scene.
        resetSceneLocked(resetAnchorTimer = true)
        coverDelegate.markCleanWindowCaptureVerified(true)
        val next = sceneGenerationId.get()
        triggerCoverSceneTransition(next)
        next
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
            onInferenceAttemptError = { d, e -> acceleratorHandler.onLiveGpuInferenceError(d, e) },
            onOwnedSnapshotCaptured = ::handleOwnedSnapshotCaptured,
            sceneSession = sceneSession,
            appContext = appContext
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

    private fun readScrollDelta(): Pair<Float, Float> = motionHandler.readScrollDelta()

    private fun resetScrollDelta() {
        motionHandler.resetScrollDelta()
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
            sceneSession.startNewSession()
            sceneSession.updateWorkerId(initWorkerGen)
            sceneGenerationId.set(sceneSession.currentGenerationId())
            inferenceThread = infThread
            inferenceHandler = handler
        }

        kltTracker = KltOpticalFlowTracker().apply {
            instantConfidenceThreshold = this@AiInferenceCoordinator.instantConfidenceThreshold
        }
        blurOverlayManager = AiCoordinatorInitHelper.createBlurOverlayManager(
            appContext = appContext,
            isKltEnabled = isKltEnabled,
            overlayRenderDelegate = overlayRenderDelegate,
            motionResolver = motionResolver,
            getKltTrackerOrNull = { if (::kltTracker.isInitialized) kltTracker else null },
            getOnOverlayMasksDrawn = { onOverlayMasksDrawn },
            precautionaryCoverController = precautionaryCoverController,
            publishRuntimeProtectionStatus = ::publishRuntimeProtectionStatus
        )

        contextualWatcher = AiCoordinatorInitHelper.createContextualGatingWatcher(
            appContext = appContext,
            isStopped = { isStopped.get() },
            isRunning = { isRunning },
            sceneSession = sceneSession,
            sceneGenerationId = sceneGenerationId,
            getCurrentWindowId = { contextualWatcher.currentForegroundWindowId },
            resolveEffectiveTargetPackage = ::resolveEffectiveTargetPackage,
            resolveTargetWindowBounds = { pkg -> targetWindowBoundsProvider(pkg) },
            onLeftTarget = {
                resetSceneLocked(resetScroll = false, resetPipeline = true, cancelCaptures = true)
                acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
            },
            onEnteredTarget = { genId ->
                a11yCaptureHandler.markSceneEntryForBypass()
                resetSceneLocked(resetScroll = true, resetPipeline = true, cancelCaptures = true, resetAnchorTimer = true, bumpSceneGen = false)
                triggerCoverSceneTransition(genId)
            },
            onEnsureCaptureIfInteractive = {
                if (isScreenInteractive && !isSystemUiObscuring) scheduleCleanA11yCaptureIfReady(0L)
            }
        )
        contextualWatcher.start()

        handler.post {
            AiCoordinatorInitHelper.initializeDetectorOnWorker(
                appContext = appContext,
                initWorkerGen = initWorkerGen,
                isKltEnabled = isKltEnabled,
                isStopped = isStopped,
                isInitializingDetector = isInitializingDetector,
                metricsTracker = metricsTracker,
                a11yCaptureHandler = a11yCaptureHandler,
                acceleratorHandler = acceleratorHandler,
                resolvedMainHandler = resolvedMainHandler,
                refreshSensitivityFromPolicy = ::refreshSensitivityFromPolicy,
                getConfidenceThreshold = { halalifyDetectorConfidenceThreshold },
                commitDetectorIfCurrent = { expectedGen, detector ->
                    synchronized(sceneCommitLock) {
                        if (!isStopped.get() && workerGeneration == expectedGen) {
                            halalifyDetector = detector
                            metricsTracker.setMode(if (isKltEnabled) "MEDIA_PROJECTION" else "STANDALONE_A11Y")
                            metricsTracker.setAdaptiveIntervalMs(a11yCaptureHandler.adaptiveIntervalMs)
                            metricsTracker.setDelegateName(detector.activeDelegateName)
                            true
                        } else {
                            false
                        }
                    }
                },
                setInitError = { initError = it },
                onMetricsUpdated = onMetricsUpdated,
                onInitialized = onInitialized
            )
        }
    }

    internal val currentPolicySnapshot: com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
        get() = policyDelegate.currentPolicySnapshot

    private fun refreshSensitivityFromPolicy() {
        policyDelegate.refreshSensitivityFromPolicy()
    }

    fun start() {
        synchronized(sceneCommitLock) {
            if (isStopped.get()) return
            isRunning = true
            activeInstance = this
            isHalalifyInferring.set(false)
        }
        refreshSensitivityFromPolicy()
        applyRuntimePipelineFlags(com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode)
        syncCoverCapabilities()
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
        if (isTargetFg) {
            syncActiveSceneIfForeground()
        } else {
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
        }

        if (isTargetFg && isScreenInteractive && !isSystemUiObscuring) {
            scheduleCleanA11yCaptureIfReady(0L)
        }
    }

    internal fun syncActiveSceneIfForeground(triggerCoverTransition: Boolean = true) {
        if (!::contextualWatcher.isInitialized || !contextualWatcher.isTargetAppForeground) return
        if (sceneSession.isSceneActive()) return
        val effectivePkg = resolveEffectiveTargetPackage(contextualWatcher.currentForegroundPackage)
        val trustedBounds = targetWindowBoundsProvider(effectivePkg)
        val transition = sceneSession.onTargetEnteredOrChanged(
            targetPackage = effectivePkg,
            windowId = contextualWatcher.currentForegroundWindowId,
            windowBounds = trustedBounds
        )
        sceneGenerationId.set(transition.identity.sceneGenerationId)
        if (triggerCoverTransition && transition.transitioned) {
            triggerCoverSceneTransition(transition.identity.sceneGenerationId)
        }
    }

    fun onDisplayMetadataChanged(displayId: Int, rotation: Int) {
        if (!::contextualWatcher.isInitialized || !contextualWatcher.isTargetAppForeground) return
        val effectivePkg = resolveEffectiveTargetPackage(contextualWatcher.currentForegroundPackage)
        val trustedBounds = targetWindowBoundsProvider(effectivePkg)
        val transition = sceneSession.onTargetEnteredOrChanged(
            targetPackage = effectivePkg,
            windowId = contextualWatcher.currentForegroundWindowId,
            displayId = displayId,
            rotation = rotation,
            windowBounds = trustedBounds
        )
        if (transition.transitioned) {
            sceneGenerationId.set(transition.identity.sceneGenerationId)
            resetSceneLocked(resetPipeline = true, cancelCaptures = true, resetAnchorTimer = true, bumpSceneGen = false)
            triggerCoverSceneTransition(transition.identity.sceneGenerationId)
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

        motionHandler.handleFrameFastPathAndAnchor(image, width, height, now)
    }

    private fun notifyDetectionUpdated(detections: List<HalalifyDetection>) {
        AiCoordinatorInitHelper.notifyDetectionUpdated(detections, resolvedMainHandler, onDetectionUpdated)
    }

    internal fun renderOverlayAfterAnchor(halalifyLatency: Long, isSweepComplete: Boolean = true) {
        if (!::blurOverlayManager.isInitialized) return
        coverDelegate.renderOverlayAfterAnchor(
            halalifyLatency = halalifyLatency,
            isSweepComplete = isSweepComplete,
            kltTracker = if (::kltTracker.isInitialized) kltTracker else null,
            blurOverlayManager = blurOverlayManager,
            detector = if (::halalifyDetector.isInitialized) halalifyDetector else null
        )
    }

    fun onStaticScreen() {
        // Static screen must NOT starve an incomplete owned-snapshot sweep.
        if (mediaProjectionAnchorHandler.hasIncompleteSweep()) {
            mediaProjectionAnchorHandler.continueDrainIfPending()
        }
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
        flushKlt: Boolean = true,
        bumpSceneGen: Boolean = true
    ) {
        synchronized(sceneCommitLock) {
            if (bumpSceneGen) {
                sceneSession.bumpGeneration(AiSceneSession.TransitionReason.HARD_CUT)
                sceneGenerationId.set(sceneSession.currentGenerationId())
            }
            coverDelegate.markCleanWindowCaptureVerified(false)
            val currentGen = sceneGenerationId.get()
            if (::blurOverlayManager.isInitialized) {
                blurOverlayManager.advanceSceneGeneration(currentGen)
            }
            val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = true)
            publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
            mediaProjectionAnchorHandler.reset()
            motionResolver.clear()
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
        if (isRunning && !isStopped.get() && isScreenInteractive && !isSystemUiObscuring &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            triggerCoverSceneTransition(sceneGenerationId.get())
        }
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
        containerBounds: Rect? = null,
        windowId: Int = -1,
        timestampMs: Long = 0L
    ) {
        motionHandler.handleViewScrolled(scrollDeltaX, scrollDeltaY, containerBounds, windowId, timestampMs)
    }

    fun onScreenInteractiveChanged(isInteractive: Boolean) {
        isScreenInteractive = isInteractive
        if (!isInteractive) {
            sceneSession.invalidate(AiSceneSession.InvalidationReason.SCREEN_OFF)
            sceneGenerationId.set(sceneSession.currentGenerationId())
            a11yCaptureHandler.cancelPendingCaptures()
            resetSceneLocked(resetPipeline = true, bumpSceneGen = false)
            acceleratorHandler.scheduleIdleHotSwapIfNeeded(isTargetForeground = false)
        } else if (isRunning && !isStopped.get() && !isSystemUiObscuring &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            syncActiveSceneIfForeground()
            a11yCaptureHandler.markSceneEntryForBypass()
            scheduleCleanA11yCaptureIfReady(0L)
        }
    }

    fun onDisplayConfigurationChanged() {
        resetSceneLocked(resetPipeline = true, cancelCaptures = true, resetA11yHandler = true)
        if (isRunning && !isStopped.get() && isScreenInteractive && !isSystemUiObscuring &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            val effectivePkg = resolveEffectiveTargetPackage(contextualWatcher.currentForegroundPackage)
            val refreshedBounds = targetWindowBoundsProvider(effectivePkg)
            if (refreshedBounds.isValid) {
                val id = sceneSession.currentIdentity()
                sceneSession.onTargetEnteredOrChanged(
                    targetPackage = effectivePkg,
                    windowId = id.windowId,
                    displayId = id.displayId,
                    rotation = id.rotation,
                    windowBounds = refreshedBounds
                )
            }
            syncActiveSceneIfForeground(triggerCoverTransition = false)
            triggerCoverSceneTransition(sceneGenerationId.get())
            scheduleCleanA11yCaptureIfReady(100L)
        }
    }

    fun onSystemUiShadeChanged(isObscuring: Boolean) {
        isSystemUiObscuring = isObscuring
        if (isObscuring) {
            sceneSession.invalidate(AiSceneSession.InvalidationReason.SYSTEM_UI_OBSCURING)
            sceneGenerationId.set(sceneSession.currentGenerationId())
            a11yCaptureHandler.cancelPendingCaptures()
            resetSceneLocked(resetScroll = false, flushKlt = false, bumpSceneGen = false)
        } else if (isRunning && !isStopped.get() && isScreenInteractive &&
            ::contextualWatcher.isInitialized && contextualWatcher.isTargetAppForeground
        ) {
            syncActiveSceneIfForeground()
            a11yCaptureHandler.markSceneEntryForBypass()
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

    @androidx.annotation.VisibleForTesting
    internal fun attachTestDependencies(
        overlay: ScreenBlurOverlayManager,
        tracker: KltOpticalFlowTracker,
        screenSizeProvider: (() -> Pair<Int, Int>)? = null,
        watcher: ContextualGatingWatcher? = null
    ) {
        blurOverlayManager = overlay
        kltTracker = tracker
        if (screenSizeProvider != null) {
            overlayRenderDelegate.screenSizeProvider = screenSizeProvider
        }
        if (watcher != null) {
            contextualWatcher = watcher
        }
    }

    internal fun reapplyCurrentPolicySnapshotLocked() {
        policyDelegate.reapplyCurrentPolicySnapshotLocked()
    }

    fun applyPolicySnapshot(snapshot: com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot) {
        policyDelegate.applyPolicySnapshot(snapshot)
    }

    fun applySensitivityProfile(mode: String) {
        policyDelegate.applySensitivityProfile(mode)
    }

    fun applySensitivityThresholds(minThreshold: Float, instantThreshold: Float) {
        policyDelegate.applySensitivityThresholds(minThreshold, instantThreshold)
    }

    /**
     * Switches the live runtime execution pipeline between [AiRuntimePipelineMode.V2_FULL_SWEEP]
     * and [AiRuntimePipelineMode.V1_SAFE_LEGACY] with full generation invalidation, curtain removal,
     * queued-resource release, cache/motion/track reset, and policy reload — preserving all saved
     * user settings and active permissions.
     */
    fun setPipelineMode(mode: com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode) {
        com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode = mode
        com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled =
            (mode == com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V2_FULL_SWEEP)
        applyRuntimePipelineFlags(mode)
        val nextGen: Long
        val updatedSnapshot: com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
        synchronized(sceneCommitLock) {
            val prev = currentPolicySnapshot
            val isLegacy = mode == com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V1_SAFE_LEGACY
            updatedSnapshot = prev.copy(
                engineV2Enabled = !isLegacy,
                pipelineMode = mode,
                effectiveLevel = if (isLegacy && prev.configuredLevel == com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.MAXIMUM) {
                    com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.STRICT
                } else {
                    prev.configuredLevel
                }
            )
            sceneSession.bumpGeneration(AiSceneSession.TransitionReason.POLICY_CHANGED)
            nextGen = sceneSession.currentGenerationId()
            sceneGenerationId.set(nextGen)
            if (::blurOverlayManager.isInitialized) {
                blurOverlayManager.advanceSceneGeneration(nextGen)
            }
        }
        val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = true)
        publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
        mediaProjectionAnchorHandler.reset()
        a11yCaptureHandler.cancelPendingCaptures()
        cleanBitmapHandler.resetPipelineState()
        motionResolver.clear()
        if (::kltTracker.isInitialized) kltTracker.flush()
        if (::blurOverlayManager.isInitialized) blurOverlayManager.dismissFast()
        applyPolicySnapshot(updatedSnapshot)
    }

    fun getActivePipelineMode(): com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode =
        if (cleanBitmapHandler.disableCropCacheForLegacyMode || mediaProjectionAnchorHandler.useSingleStageLegacyOverview) {
            com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V1_SAFE_LEGACY
        } else {
            com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V2_FULL_SWEEP
        }

    private fun applyRuntimePipelineFlags(mode: com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode) {
        val isLegacy = mode == com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V1_SAFE_LEGACY
        cleanBitmapHandler.disableCropCacheForLegacyMode = isLegacy
        mediaProjectionAnchorHandler.useSingleStageLegacyOverview = isLegacy
    }

    /**
     * Dynamically toggles the precautionary curtain kill-switch ([AiEngineFlags.isPrecautionaryCurtainEnabled]),
     * immediately cancelling any active curtain & timeout token, advancing scene generation to drop stale
     * curtain runnables, and re-applying the current policy snapshot without clearing user settings.
     */
    fun setPrecautionaryCurtainEnabled(enabled: Boolean) {
        com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.isPrecautionaryCurtainEnabled = enabled
        val nextGen: Long
        val updatedSnapshot: com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
        synchronized(sceneCommitLock) {
            val prev = currentPolicySnapshot
            updatedSnapshot = prev.copy(
                engineV2Enabled = enabled && com.drmohammed.antiporn.ai.core.policy.AiEngineFlags.activePipelineMode == com.drmohammed.antiporn.ai.core.policy.AiRuntimePipelineMode.V2_FULL_SWEEP,
                effectiveLevel = if (!enabled && prev.configuredLevel == com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.MAXIMUM) {
                    com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.STRICT
                } else {
                    prev.configuredLevel
                }
            )
            sceneSession.bumpGeneration(AiSceneSession.TransitionReason.POLICY_CHANGED)
            nextGen = sceneSession.currentGenerationId()
            sceneGenerationId.set(nextGen)
            if (::blurOverlayManager.isInitialized) {
                blurOverlayManager.advanceSceneGeneration(nextGen)
            }
        }
        val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = false)
        publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
        applyPolicySnapshot(updatedSnapshot)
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
            sceneSession.invalidate(AiSceneSession.InvalidationReason.SERVICE_STOPPED)
            sceneGenerationId.set(sceneSession.currentGenerationId())
            mediaProjectionAnchorHandler.reset()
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
            val stopCmd = precautionaryCoverController.onCancel(clearBoxes = true, isScannerStopped = true)
            publishRuntimeProtectionStatus(stopCmd.runtimeStatus)
            if (::blurOverlayManager.isInitialized) {
                runCatching {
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
        private const val FAIL_CLOSED_UNKNOWN_PACKAGE = "<fail_closed_unknown>"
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
