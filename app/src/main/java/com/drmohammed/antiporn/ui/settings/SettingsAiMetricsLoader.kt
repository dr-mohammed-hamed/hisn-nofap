package com.drmohammed.antiporn.ui.settings

import android.app.Application
import android.content.Context
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.policy.AiEngineFlags
import com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Loads and resolves live Screen AI engine telemetry, accelerator probe state,
 * and fallback diagnostics for [SettingsViewModel].
 */
internal class SettingsAiMetricsLoader(
    private val application: Application,
    private val uiState: MutableStateFlow<SettingsUiState>,
    private val currentPolicyProvider: () -> () -> DevicePolicyBundle,
    private val projectionRunningProvider: () -> () -> Boolean,
    private val projectionStateProvider: () -> () -> ScreenAiProjectionService.Companion.ProjectionState,
    private val standaloneActiveProvider: () -> () -> Boolean,
    private val projectionInitErrorProvider: () -> () -> String,
    private val standaloneInitErrorProvider: () -> () -> String,
    private val projectionFpsProvider: () -> () -> Float,
    private val standaloneFpsProvider: () -> () -> Float,
    private val projectionLastDetectionProvider: () -> () -> ScreenAiProjectionService.Companion.LastDetection,
    private val standaloneLastDetectionProvider: () -> () -> ScreenAiProjectionService.Companion.LastDetection,
    private val modelNameProvider: () -> () -> String,
    private val standbyHealthyProvider: () -> (Context) -> Boolean,
    private val metricsSnapshotProvider: () -> () -> VisionAiMetricsSnapshot,
    private val acceleratorDecisionProvider: () -> (Context) -> AiAcceleratorDecision
) {

    private val aiRefreshMutex = Mutex()

    suspend fun loadAiStateOnce(policyOverride: DevicePolicyBundle? = null) {
        aiRefreshMutex.withLock {
            val policy = policyOverride ?: currentPolicyProvider()()
            val isProjectionRunning = projectionRunningProvider()()
            val isStandalone = standaloneActiveProvider()()
            val engineActive = isProjectionRunning || isStandalone
            val standbyHealthy = if (policy.isScreenAiEnabledGlobally) {
                runCatching { standbyHealthyProvider()(application) }.getOrDefault(false)
            } else {
                false
            }
            val isStandbyReady = policy.isScreenAiEnabledGlobally && !engineActive && standbyHealthy
            val isRunning = engineActive || isStandbyReady
            val isAiLocked = policy.isEffectivelySupervised && !policy.isSelfControlAllowed
            val initError = projectionInitErrorProvider()().ifBlank { standaloneInitErrorProvider()() }
            val snapshot = metricsSnapshotProvider()()
            val decision = runCatching { acceleratorDecisionProvider()(application) }.getOrNull()

            val fps = if (isProjectionRunning) {
                projectionFpsProvider()()
            } else {
                val standaloneFps = standaloneFpsProvider()()
                if (standaloneFps > 0f) standaloneFps else snapshot.effectiveFps
            }
            val lastDetection = if (isProjectionRunning) {
                projectionLastDetectionProvider()()
            } else {
                standaloneLastDetectionProvider()()
            }
            val modelName = modelNameProvider()()

            val resolvedCaptureMode = when {
                engineActive && snapshot.mode.isNotBlank() && snapshot.mode != "IDLE" -> snapshot.mode
                isProjectionRunning -> "MEDIA_PROJECTION"
                isStandalone -> "STANDALONE_A11Y"
                else -> "IDLE"
            }

            val resolvedDelegate = when {
                engineActive && snapshot.delegateName.isNotBlank() && snapshot.delegateName != "UNKNOWN" ->
                    snapshot.delegateName
                decision?.status == AiProbeStatus.GPU_FP16_VERIFIED -> "GPU_FP16"
                decision?.status == AiProbeStatus.GPU_FP32_VERIFIED -> "GPU_FP32"
                decision?.status == AiProbeStatus.XNNPACK_ONLY -> "XNNPACK"
                else -> snapshot.delegateName.ifBlank { "UNKNOWN" }
            }

            val resolvedProbeStatus = when {
                engineActive && snapshot.probeStatus.isNotBlank() && snapshot.probeStatus != "UNKNOWN" ->
                    snapshot.probeStatus
                decision != null -> decision.status.name
                else -> snapshot.probeStatus
            }
            val resolvedProbeReason = when {
                engineActive && snapshot.probeReason.isNotBlank() && snapshot.probeReason != "NONE" ->
                    snapshot.probeReason
                decision != null -> decision.reason.name
                else -> snapshot.probeReason
            }
            val resolvedGpuMs = if (snapshot.benchmarkGpuMs > 0L) snapshot.benchmarkGpuMs else (decision?.gpuMedianMs ?: 0L)
            val resolvedXnnpackMs = if (snapshot.benchmarkXnnpackMs > 0L) snapshot.benchmarkXnnpackMs else (decision?.xnnpackMedianMs ?: 0L)
            val normalizedSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(policy.screenAiSensitivity)
            val engineV2 = AiEngineFlags.isEngineV2Enabled
            val aiSnapshot = AiEnginePolicySnapshot.fromPolicy(
                bundle = policy,
                engineV2Enabled = engineV2
            )
            val preservedLevel = AiProtectionLevel.normalizeForRoundTrip(policy.screenAiProtectionLevel)
            val runtimeEffectiveLevel = when {
                aiSnapshot.isUnsupportedConfiguredLevel -> aiSnapshot.effectiveLevel.wireValue
                engineActive && snapshot.effectiveProtectionLevel.isNotBlank() ->
                    AiProtectionLevel.parseStrictOrNull(snapshot.effectiveProtectionLevel)?.wireValue
                        ?: aiSnapshot.effectiveLevel.wireValue
                else -> aiSnapshot.effectiveLevel.wireValue
            }
            val projectionState = projectionStateProvider()()
            val hasHardSnapshotFailure = snapshot.protectionFallbackReason == AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED.name ||
                snapshot.protectionFallbackReason == AiProtectionFallbackReason.OVERLAY_UNAVAILABLE.name ||
                snapshot.protectionFallbackReason == AiProtectionFallbackReason.SCANNER_STOPPED.name
            val projectionStoppedFailure = policy.isScreenAiEnabledGlobally && !engineActive && !isStandbyReady && (
                projectionState == ScreenAiProjectionService.Companion.ProjectionState.STOPPED_NEEDS_CONSENT ||
                    projectionState == ScreenAiProjectionService.Companion.ProjectionState.ERROR ||
                    projectionState == ScreenAiProjectionService.Companion.ProjectionState.STOPPED_BY_USER
                )
            val runtimeFallbackReason = when {
                aiSnapshot.isUnsupportedConfiguredLevel -> AiProtectionFallbackReason.UNSUPPORTED_LEVEL_VALUE.name
                policy.isScreenAiEnabledGlobally && hasHardSnapshotFailure -> snapshot.protectionFallbackReason
                projectionStoppedFailure -> AiProtectionFallbackReason.SCANNER_STOPPED.name
                policy.isScreenAiEnabledGlobally && !engineActive && !isStandbyReady ->
                    AiProtectionFallbackReason.SCANNER_STOPPED.name
                engineActive && snapshot.protectionFallbackReason.isNotBlank() &&
                    snapshot.protectionFallbackReason != AiProtectionFallbackReason.NONE.name ->
                    snapshot.protectionFallbackReason
                policy.isScreenAiEnabledGlobally && !engineV2 && aiSnapshot.configuredLevel == AiProtectionLevel.MAXIMUM ->
                    AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE.name
                else -> AiProtectionFallbackReason.NONE.name
            }

            uiState.update { current ->
                current.copy(
                    isAiRunning = isRunning,
                    isAiEngineActiveNow = engineActive,
                    isAiStandbyReady = isStandbyReady,
                    isAiEnabledInPolicy = policy.isScreenAiEnabledGlobally,
                    isAiControlLocked = isAiLocked,
                    aiInitError = initError,
                    aiFps = fps,
                    aiLastDetectionLabel = lastDetection.label,
                    aiLastDetectionConfidence = lastDetection.confidence,
                    aiModelName = modelName,
                    aiCaptureMode = resolvedCaptureMode,
                    aiDelegateName = resolvedDelegate,
                    aiAvgInferenceMs = snapshot.avgInferenceMs,
                    aiAvgCaptureMs = snapshot.avgCaptureMs,
                    aiProbeStatus = resolvedProbeStatus,
                    aiProbeReason = resolvedProbeReason,
                    aiBenchmarkGpuMs = resolvedGpuMs,
                    aiBenchmarkXnnpackMs = resolvedXnnpackMs,
                    aiSkippedStaticFrames = snapshot.skippedStaticFrames,
                    aiSkippedTextFrames = snapshot.skippedTextOnlyFrames,
                    aiSensitivity = normalizedSensitivity,
                    aiProtectionLevel = preservedLevel,
                    aiEffectiveProtectionLevel = runtimeEffectiveLevel,
                    aiProtectionFallbackReason = runtimeFallbackReason,
                    aiIsUnsupportedProtectionLevel = aiSnapshot.isUnsupportedConfiguredLevel,
                    aiRawProtectionLevel = aiSnapshot.rawConfiguredLevel,
                    aiEngineV2Enabled = engineV2
                )
            }
        }
    }
}
