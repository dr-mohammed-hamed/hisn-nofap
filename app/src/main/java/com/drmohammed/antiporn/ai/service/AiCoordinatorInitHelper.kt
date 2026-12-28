package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.pipeline.FrameDifferencer
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.MotionResolver
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Internal helper encapsulating async detector initialization, error recording,
 * and detection-label main-thread dispatch for [AiInferenceCoordinator].
 */
internal object AiCoordinatorInitHelper {
    private const val TAG = "AiInferenceCoord"

    fun initializeDetectorOnWorker(
        appContext: Context,
        initWorkerGen: Long,
        isKltEnabled: Boolean,
        isStopped: AtomicBoolean,
        isInitializingDetector: AtomicBoolean,
        metricsTracker: VisionAiMetricsTracker,
        a11yCaptureHandler: A11yCaptureHandler,
        acceleratorHandler: AiAcceleratorLifecycleHandler,
        resolvedMainHandler: Handler,
        refreshSensitivityFromPolicy: () -> Unit,
        getConfidenceThreshold: () -> Float,
        commitDetectorIfCurrent: (workerGen: Long, detector: HalalifyGenderDetector) -> Boolean,
        setInitError: (String) -> Unit,
        onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
        onInitialized: (Boolean) -> Unit
    ) {
        try {
            if (isStopped.get()) {
                resolvedMainHandler.post { onInitialized(false) }
                return
            }
            refreshSensitivityFromPolicy()

            val detector = acceleratorHandler.initializeDetectorWithPolicy()
            if (detector == null) {
                resolvedMainHandler.post { onInitialized(false) }
                return
            }
            detector.confidenceThreshold = getConfidenceThreshold()

            val committed = commitDetectorIfCurrent(initWorkerGen, detector)
            if (!committed) {
                runCatching { detector.close() }
                resolvedMainHandler.post { onInitialized(false) }
                return
            }

            if (!detector.isInitialized) {
                val err = appContext.getString(R.string.ai_shield_error_init_failed)
                setInitError(err)
                recordInitFailed(appContext, metricsTracker, err, onMetricsUpdated)
                Timber.tag(TAG).e("AI initialization failed: %s", err)
                resolvedMainHandler.post { onInitialized(false) }
            } else {
                setInitError("")
                metricsTracker.setInitError("")
                onMetricsUpdated(metricsTracker.snapshot())
                Timber.tag(TAG).i("Halalify ready (delegate=%s)", detector.activeDelegateName)
                resolvedMainHandler.post { onInitialized(true) }
            }
        } catch (e: Throwable) {
            if (isStopped.get()) {
                resolvedMainHandler.post { onInitialized(false) }
                return
            }
            val err = appContext.getString(R.string.ai_shield_error_init_exception, e.message ?: "")
            setInitError(err)
            recordInitFailed(appContext, metricsTracker, err, onMetricsUpdated)
            Timber.tag(TAG).e(e, "Failed to initialize detector")
            resolvedMainHandler.post { onInitialized(false) }
        } finally {
            isInitializingDetector.set(false)
        }
    }

    fun recordInitFailed(
        appContext: Context,
        metricsTracker: VisionAiMetricsTracker,
        errorDetails: String,
        onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit
    ) {
        metricsTracker.setInitError(errorDetails)
        if (metricsTracker.shouldEmitCriticalEvent("INIT_FAILED", SystemClock.elapsedRealtime())) {
            BlackBoxRecorder.record(
                appContext,
                BlackBoxRecorder.TAG_VISION_AI,
                "INIT_FAILED",
                isSuccess = false,
                errorDetails = errorDetails
            )
        }
        onMetricsUpdated(metricsTracker.snapshot())
    }

    fun notifyDetectionUpdated(
        detections: List<HalalifyDetection>,
        resolvedMainHandler: Handler,
        onDetectionUpdated: (label: String, confidence: Float) -> Unit
    ) {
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

    fun createBlurOverlayManager(
        appContext: Context,
        isKltEnabled: Boolean,
        overlayRenderDelegate: OverlayBoxRenderDelegate,
        motionResolver: MotionResolver,
        getKltTrackerOrNull: () -> KltOpticalFlowTracker?,
        getOnOverlayMasksDrawn: () -> ((List<FrameDifferencer.NormalizedMaskRect>) -> Unit)?,
        precautionaryCoverController: PrecautionaryCoverController,
        publishRuntimeProtectionStatus: (PrecautionaryCoverController.RuntimeProtectionStatus) -> Unit
    ): ScreenBlurOverlayManager = ScreenBlurOverlayManager(
        context = appContext,
        persistenceMs = if (isKltEnabled) {
            ScreenBlurOverlayManager.DEFAULT_PERSISTENCE_MS
        } else {
            AiInferenceCoordinator.STANDALONE_OVERLAY_PERSISTENCE_MS
        }
    ).apply {
        isKltTrackingActive = isKltEnabled
        onRegionsCleared = {
            overlayRenderDelegate.clearDrawnBoxes()
            getKltTrackerOrNull()?.setActiveMasks(emptyList())
            motionResolver.setActiveMasks(emptyList())
            getOnOverlayMasksDrawn()?.invoke(emptyList())
        }
        onDrawCommittedListener = { _, _, _, normalizedMasks ->
            val motionMasks = normalizedMasks.map { r -> MotionResolver.MaskRect(r.left, r.top, r.right, r.bottom) }
            getKltTrackerOrNull()?.setActiveMasks(motionMasks)
            motionResolver.setActiveMasks(motionMasks)
            getOnOverlayMasksDrawn()?.invoke(
                normalizedMasks.map { r -> FrameDifferencer.NormalizedMaskRect(r.left, r.top, r.right, r.bottom) }
            )
        }
        onOverlayAvailabilityChanged = { isAvailable, reason ->
            val (_, status) = precautionaryCoverController.onCapabilitiesChanged(
                isOverlayAvailable = isAvailable,
                isTouchPassthroughRestricted = reason == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED
            )
            publishRuntimeProtectionStatus(status)
        }
    }

    fun createContextualGatingWatcher(
        appContext: Context,
        isStopped: () -> Boolean,
        isRunning: () -> Boolean,
        sceneSession: AiSceneSession,
        sceneGenerationId: java.util.concurrent.atomic.AtomicLong,
        getCurrentWindowId: () -> Int,
        resolveEffectiveTargetPackage: (String) -> String,
        resolveTargetWindowBounds: (String) -> AiSceneSession.SceneWindowBounds = { AiSceneSession.SceneWindowBounds() },
        onLeftTarget: () -> Unit,
        onEnteredTarget: (sceneGenId: Long) -> Unit,
        onEnsureCaptureIfInteractive: () -> Unit
    ): ContextualGatingWatcher = ContextualGatingWatcher(
        appContext,
        onStateChanged = { isTarget, pkg ->
            if (isStopped() || !isRunning()) return@ContextualGatingWatcher
            if (!isTarget) {
                sceneSession.invalidate(AiSceneSession.InvalidationReason.LEFT_TARGET)
                sceneGenerationId.set(sceneSession.currentGenerationId())
                onLeftTarget()
            } else {
                val effectivePkg = resolveEffectiveTargetPackage(pkg)
                val transition = sceneSession.onTargetEnteredOrChanged(
                    targetPackage = effectivePkg,
                    windowId = getCurrentWindowId(),
                    windowBounds = resolveTargetWindowBounds(effectivePkg)
                )
                if (transition.transitioned) {
                    sceneGenerationId.set(transition.identity.sceneGenerationId)
                    onEnteredTarget(transition.identity.sceneGenerationId)
                }
                onEnsureCaptureIfInteractive()
            }
        }
    )

    fun resetSceneStateForRecoveredWorker(
        expectedWorkerGen: Long,
        bitmapPool: InferenceBitmapPool,
        mediaProjectionAnchorHandler: MediaProjectionAnchorHandler,
        a11yCaptureHandler: A11yCaptureHandler,
        sceneSession: AiSceneSession,
        sceneGenerationId: java.util.concurrent.atomic.AtomicLong,
        nextWorkerGen: Long,
        overlayRenderDelegate: OverlayBoxRenderDelegate,
        precautionaryCoverController: PrecautionaryCoverController,
        publishRuntimeProtectionStatus: (PrecautionaryCoverController.RuntimeProtectionStatus) -> Unit,
        blurOverlayManager: ScreenBlurOverlayManager?
    ): Boolean {
        bitmapPool.markWorkerIsolated(expectedWorkerGen)
        val rotated = mediaProjectionAnchorHandler.isolateAndRotateWorker(expectedWorkerGen, nextWorkerGen)
        if (!rotated) {
            return false
        }
        sceneSession.updateWorkerId(nextWorkerGen)
        val nextGen = sceneSession.currentGenerationId()
        sceneGenerationId.set(nextGen)
        blurOverlayManager?.advanceSceneGeneration(nextGen)
        val cancelCmd = precautionaryCoverController.onCancel(clearBoxes = true)
        publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
        overlayRenderDelegate.clearDrawnBoxes()
        blurOverlayManager?.dismissFast()
        a11yCaptureHandler.reset()
        return true
    }
}
