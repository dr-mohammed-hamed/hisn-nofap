package com.drmohammed.antiporn.ai.service

import android.content.Context
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.data.repository.PolicyRepository
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Internal delegate encapsulating AI policy snapshot versioning, threshold propagation,
 * and rescan/disable transitions for [AiInferenceCoordinator].
 */
internal class AiCoordinatorPolicyDelegate(
    private val appContext: Context,
    private val sceneCommitLock: Any,
    private val sceneSession: AiSceneSession,
    private val sceneGenerationId: AtomicLong,
    private val coverDelegate: AiCoordinatorCoverDelegate,
    private val a11yCaptureHandler: A11yCaptureHandler,
    private val mediaProjectionAnchorHandler: MediaProjectionAnchorHandler,
    private val cleanBitmapHandler: CleanBitmapInferenceHandler,
    private val isRunning: () -> Boolean,
    private val getDetectorOrNull: () -> HalalifyGenderDetector?,
    private val getKltTrackerOrNull: () -> KltOpticalFlowTracker?,
    private val getBlurOverlayManagerOrNull: () -> ScreenBlurOverlayManager?,
    private val reevaluateForegroundAndSyncScene: () -> Unit,
    private val notifyMetricsUpdated: () -> Unit,
    private val scheduleNextA11yCapture: (Long) -> Unit
) {
    @Volatile
    var currentPolicySnapshot: AiEnginePolicySnapshot = AiEnginePolicySnapshot.defaultDisabled()
        private set

    @Volatile
    var halalifyDetectorConfidenceThreshold: Float = HalalifyGenderDetector.DEFAULT_CONFIDENCE_THRESHOLD
        private set

    @Volatile
    var instantConfidenceThreshold: Float = KltOpticalFlowTracker.DEFAULT_INSTANT_CONFIDENCE_THRESHOLD
        private set

    fun refreshSensitivityFromPolicy() {
        val policy = runCatching {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        }.getOrNull()
        val snapshot = if (policy != null) {
            AiEnginePolicySnapshot.fromPolicy(policy)
        } else {
            AiEnginePolicySnapshot.defaultDisabled().copy(isEnabled = true)
        }
        applyPolicySnapshot(snapshot)
    }

    fun reapplyCurrentPolicySnapshotLocked() {
        val snapshot = currentPolicySnapshot
        val minThreshold = snapshot.sensitivity.candidateThreshold.coerceIn(0.15f, 0.90f)
        val instantThreshold = snapshot.sensitivity.instantThreshold.coerceIn(minThreshold, 0.95f)
        halalifyDetectorConfidenceThreshold = minThreshold
        instantConfidenceThreshold = instantThreshold
        getDetectorOrNull()?.confidenceThreshold = minThreshold
        getKltTrackerOrNull()?.let { tracker ->
            tracker.candidateConfidenceThreshold = minThreshold
            tracker.instantConfidenceThreshold = instantThreshold
            tracker.protectionLevel = snapshot.effectiveLevel
        }
    }

    fun applyPolicySnapshot(snapshot: AiEnginePolicySnapshot) {
        val needsRescan: Boolean
        val shouldDisable: Boolean
        synchronized(sceneCommitLock) {
            val previous = currentPolicySnapshot
            if (previous.policyVersion > 0L && !snapshot.shouldAcceptRevision(previous)) {
                Timber.tag(TAG).d(
                    "Ignoring stale AI policy snapshot v%d (current v%d)",
                    snapshot.policyVersion,
                    previous.policyVersion
                )
                return
            }
            currentPolicySnapshot = snapshot
            cleanBitmapHandler.currentSensitivityKey = snapshot.sensitivity.name
            sceneSession.updatePolicyRevision(snapshot.policyVersion)
            reapplyCurrentPolicySnapshotLocked()
            shouldDisable = !snapshot.isEnabled
            needsRescan = isRunning() && snapshot.isEnabled && snapshot.requiresRescanComparedTo(previous)
            if (shouldDisable) {
                sceneSession.invalidate(AiSceneSession.InvalidationReason.DISABLED_BY_POLICY)
                val nextGen = sceneSession.currentGenerationId()
                sceneGenerationId.set(nextGen)
                getBlurOverlayManagerOrNull()?.advanceSceneGeneration(nextGen)
            } else if (needsRescan) {
                sceneSession.bumpGeneration(AiSceneSession.TransitionReason.POLICY_CHANGED)
                val nextGen = sceneSession.currentGenerationId()
                sceneGenerationId.set(nextGen)
                getBlurOverlayManagerOrNull()?.advanceSceneGeneration(nextGen)
            }
        }
        if (snapshot.isUnsupportedConfiguredLevel) {
            Timber.tag(TAG).w(
                "Unsupported screenAiProtectionLevel='%s' resolved safely to BALANCED",
                snapshot.rawConfiguredLevel
            )
        }
        if (shouldDisable) {
            val disableCmd = coverDelegate.controller.onCancel(clearBoxes = true, isScannerStopped = true)
            coverDelegate.publishRuntimeProtectionStatus(disableCmd.runtimeStatus)
            notifyMetricsUpdated()
            mediaProjectionAnchorHandler.reset()
            a11yCaptureHandler.cancelPendingCaptures()
            cleanBitmapHandler.clearCropCache()
            getBlurOverlayManagerOrNull()?.let { overlay ->
                if (overlay.hasActiveOverlay) overlay.dismissFast()
            }
            getKltTrackerOrNull()?.flush()
            return
        }
        if (needsRescan) {
            val cancelCmd = coverDelegate.controller.onCancel(clearBoxes = false)
            coverDelegate.publishRuntimeProtectionStatus(cancelCmd.runtimeStatus)
            getBlurOverlayManagerOrNull()?.let { overlay ->
                if (overlay.getActiveCurtainRegions().isNotEmpty()) overlay.dismissFast()
            }
        }
        if (snapshot.isEnabled) {
            coverDelegate.syncCoverCapabilities()
            reevaluateForegroundAndSyncScene()
        }
        if (needsRescan) {
            mediaProjectionAnchorHandler.reset()
            a11yCaptureHandler.cancelPendingCaptures()
            a11yCaptureHandler.lastAnchorCheckTimeMs = 0L
            a11yCaptureHandler.markSceneEntryForBypass()
            cleanBitmapHandler.clearCropCache()
            cleanBitmapHandler.forceNextFrameScan()
            scheduleNextA11yCapture(0L)
        }
    }

    fun applySensitivityProfile(mode: String) {
        val sensitivity = AiSensitivity.resolveForRead(mode)
        synchronized(sceneCommitLock) {
            currentPolicySnapshot = currentPolicySnapshot.copy(sensitivity = sensitivity)
        }
        applySensitivityThresholds(sensitivity.candidateThreshold, sensitivity.instantThreshold)
    }

    fun applySensitivityThresholds(minThreshold: Float, instantThreshold: Float) {
        val clampedMin = minThreshold.coerceIn(0.15f, 0.90f)
        val clampedInstant = instantThreshold.coerceIn(clampedMin, 0.95f)
        halalifyDetectorConfidenceThreshold = clampedMin
        instantConfidenceThreshold = clampedInstant
        getDetectorOrNull()?.confidenceThreshold = clampedMin
        getKltTrackerOrNull()?.let { tracker ->
            tracker.candidateConfidenceThreshold = clampedMin
            tracker.instantConfidenceThreshold = clampedInstant
        }
        cleanBitmapHandler.clearCropCache()
    }

    private companion object {
        const val TAG = "AiInferenceCoord"
    }
}
