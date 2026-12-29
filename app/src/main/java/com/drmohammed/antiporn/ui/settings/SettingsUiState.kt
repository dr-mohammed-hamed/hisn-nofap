package com.drmohammed.antiporn.ui.settings

import com.drmohammed.antiporn.core.engine.DeactivationDelayTier
import com.drmohammed.antiporn.core.engine.DeactivationWindowPhase
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ota.model.OtaUpdateState

/**
 * Immutable UI State for SettingsFragment.
 * Encapsulates AI shield metrics, Device Owner privileges, OTA update state, and Google account status.
 */
data class SettingsUiState(
    val isAiRunning: Boolean = false,
    val isAiEngineActiveNow: Boolean = false,
    val isAiStandbyReady: Boolean = false,
    val isAiEnabledInPolicy: Boolean = false,
    val isAiControlLocked: Boolean = false,
    val aiInitError: String = "",
    val aiFps: Float = 0f,
    val aiLastDetectionLabel: String = "",
    val aiLastDetectionConfidence: Float = 0f,
    val aiModelName: String = "",
    val aiCaptureMode: String = "IDLE",
    val aiDelegateName: String = "UNKNOWN",
    val aiAvgInferenceMs: Long = 0L,
    val aiAvgCaptureMs: Long = 0L,
    val aiProbeStatus: String = "UNKNOWN",
    val aiProbeReason: String = "NONE",
    val aiBenchmarkGpuMs: Long = 0L,
    val aiBenchmarkXnnpackMs: Long = 0L,
    val aiSkippedStaticFrames: Long = 0L,
    val aiSkippedTextFrames: Long = 0L,
    val aiSensitivity: String = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
    val aiProtectionLevel: String = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
    val aiEffectiveProtectionLevel: String = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
    val aiProtectionFallbackReason: String = "NONE",
    val aiIsUnsupportedProtectionLevel: Boolean = false,
    val aiRawProtectionLevel: String? = null,
    val aiEngineV2Enabled: Boolean = true,
    val isGpuReprobeInProgress: Boolean = false,
    val isDeviceOwner: Boolean = false,
    val otaState: OtaUpdateState = OtaUpdateState.Idle,
    val hasCachedApkForTarget: Boolean = false,
    val hasTempDownloadForTarget: Boolean = false,
    val isBetaChannelEnabled: Boolean = false,
    val appVersionName: String = "1.0",
    val appVersionCode: Long = 1L,
    val isGoogleLinked: Boolean = false,
    val googleAccountEmail: String? = null,
    val isSharingTelemetry: Boolean = false,
    val myDisplayName: String = "",
    val isDeactivationPending: Boolean = false,
    val isDeactivating: Boolean = false,
    val deactivationUnlockAt: Long? = null,
    val isSupervised: Boolean = false,
    val isSelfControlAllowed: Boolean = true,
    val remainingDeactivationMs: Long = 0L,
    val deactivationWindowPhase: DeactivationWindowPhase = DeactivationWindowPhase.IDLE,
    val remainingExecutionWindowMs: Long = 0L,
    val deactivationDelayTier: DeactivationDelayTier = DeactivationDelayTier.STANDARD_48H,
    val pendingDelayReductionTier: DeactivationDelayTier? = null,
    val pendingDelayReductionAt: Long? = null
)
