package com.drmohammed.antiporn.ui.settings

import com.drmohammed.antiporn.ai.core.policy.AiEngineFlags
import com.drmohammed.antiporn.ai.core.policy.AiEnginePolicySnapshot
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.service.AiInferenceCoordinator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes local Screen AI protection-level and sensitivity updates with
 * last-write-wins sequence tracking for [SettingsViewModel].
 */
internal class SettingsAiProfileHandler(
    private val uiState: MutableStateFlow<SettingsUiState>,
    private val scopeProvider: () -> CoroutineScope,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val mainDispatcherProvider: () -> CoroutineDispatcher,
    private val currentPolicyProvider: () -> () -> DevicePolicyBundle,
    private val localAiProfileUpdaterProvider: () -> suspend (String?, String?) -> AiPolicyMergeOutcome,
    private val activeCoordinatorProvider: () -> () -> AiInferenceCoordinator?
) {

    private val aiProfileWriteMutex = Mutex()
    private val aiProtectionSaveSeq = AtomicLong(0L)
    private val aiSensitivitySaveSeq = AtomicLong(0L)

    @Volatile
    var desiredProtectionLevel: String? = null
        private set

    @Volatile
    var desiredSensitivity: String? = null
        private set

    @Volatile
    var isSavingProtectionLevel: Boolean = false
        private set

    @Volatile
    var isSavingSensitivity: Boolean = false
        private set

    fun setAiProtectionLevel(
        level: String,
        onResult: ((SettingsViewModel.AiSensitivitySaveResult) -> Unit)? = null
    ) {
        val parsed = AiProtectionLevel.parseStrictOrNull(level)
        if (parsed == null) {
            scopeProvider().launch(ioDispatcherProvider()) {
                aiProfileWriteMutex.withLock {
                    val latest = currentPolicyProvider()()
                    val preserved = AiProtectionLevel.normalizeForRoundTrip(latest.screenAiProtectionLevel)
                    uiState.update { it.copy(aiProtectionLevel = preserved) }
                }
                if (onResult != null) {
                    withContext(mainDispatcherProvider()) {
                        onResult(SettingsViewModel.AiSensitivitySaveResult.FAILED)
                    }
                }
            }
            return
        }
        val seq = aiProtectionSaveSeq.incrementAndGet()
        desiredProtectionLevel = parsed.wireValue
        isSavingProtectionLevel = true
        scopeProvider().launch(ioDispatcherProvider()) {
            val outcome: SettingsViewModel.AiSensitivitySaveResult? = aiProfileWriteMutex.withLock {
                if (seq != aiProtectionSaveSeq.get()) {
                    return@withLock null
                }
                val currentPolicy = currentPolicyProvider()()
                if (currentPolicy.isEffectivelySupervised && !currentPolicy.isSelfControlAllowed) {
                    desiredProtectionLevel = null
                    isSavingProtectionLevel = false
                    uiState.update {
                        it.copy(
                            isAiControlLocked = true,
                            aiProtectionLevel = AiProtectionLevel.normalizeForRoundTrip(currentPolicy.screenAiProtectionLevel)
                        )
                    }
                    return@withLock SettingsViewModel.AiSensitivitySaveResult.LOCKED
                }
                val mergeOutcome = try {
                    localAiProfileUpdaterProvider()(parsed.wireValue, null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed saving screenAiProtectionLevel=%s", parsed.wireValue)
                    AiPolicyMergeOutcome.Error(e.message ?: "save_failed", e)
                }
                if (seq != aiProtectionSaveSeq.get()) {
                    return@withLock null
                }
                isSavingProtectionLevel = false
                when (mergeOutcome) {
                    is AiPolicyMergeOutcome.Merged -> {
                        val saved = mergeOutcome.policy
                        desiredProtectionLevel = null
                        val snapshot = AiEnginePolicySnapshot.fromPolicy(
                            bundle = saved,
                            engineV2Enabled = AiEngineFlags.isPrecautionaryCurtainEnabled
                        )
                        activeCoordinatorProvider()()?.applyPolicySnapshot(snapshot)
                        uiState.update {
                            it.copy(
                                aiProtectionLevel = AiProtectionLevel.normalizeForRoundTrip(saved.screenAiProtectionLevel),
                                aiEffectiveProtectionLevel = snapshot.effectiveLevel.wireValue,
                                aiIsUnsupportedProtectionLevel = snapshot.isUnsupportedConfiguredLevel,
                                aiRawProtectionLevel = snapshot.rawConfiguredLevel,
                                aiEngineV2Enabled = snapshot.engineV2Enabled
                            )
                        }
                        SettingsViewModel.AiSensitivitySaveResult.SAVED
                    }
                    is AiPolicyMergeOutcome.Unauthorized -> {
                        desiredProtectionLevel = null
                        val latest = currentPolicyProvider()()
                        uiState.update {
                            it.copy(
                                isAiControlLocked = true,
                                aiProtectionLevel = AiProtectionLevel.normalizeForRoundTrip(latest.screenAiProtectionLevel)
                            )
                        }
                        SettingsViewModel.AiSensitivitySaveResult.LOCKED
                    }
                    else -> {
                        desiredProtectionLevel = null
                        val latest = currentPolicyProvider()()
                        val snapshot = AiEnginePolicySnapshot.fromPolicy(
                            bundle = latest,
                            engineV2Enabled = AiEngineFlags.isPrecautionaryCurtainEnabled
                        )
                        uiState.update {
                            it.copy(
                                aiProtectionLevel = AiProtectionLevel.normalizeForRoundTrip(latest.screenAiProtectionLevel),
                                aiEffectiveProtectionLevel = snapshot.effectiveLevel.wireValue,
                                aiIsUnsupportedProtectionLevel = snapshot.isUnsupportedConfiguredLevel,
                                aiRawProtectionLevel = snapshot.rawConfiguredLevel
                            )
                        }
                        SettingsViewModel.AiSensitivitySaveResult.FAILED
                    }
                }
            }
            if (outcome != null && onResult != null) {
                withContext(mainDispatcherProvider()) {
                    onResult(outcome)
                }
            }
        }
    }

    fun setAiSensitivity(
        sensitivity: String,
        onResult: ((SettingsViewModel.AiSensitivitySaveResult) -> Unit)? = null
    ) {
        val parsed = AiSensitivity.parseStrictOrNull(sensitivity)
        if (parsed == null) {
            scopeProvider().launch(ioDispatcherProvider()) {
                aiProfileWriteMutex.withLock {
                    val latest = currentPolicyProvider()()
                    uiState.update {
                        it.copy(aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(latest.screenAiSensitivity))
                    }
                }
                if (onResult != null) {
                    withContext(mainDispatcherProvider()) {
                        onResult(SettingsViewModel.AiSensitivitySaveResult.FAILED)
                    }
                }
            }
            return
        }
        val seq = aiSensitivitySaveSeq.incrementAndGet()
        desiredSensitivity = parsed.wireValue
        isSavingSensitivity = true
        scopeProvider().launch(ioDispatcherProvider()) {
            val outcome: SettingsViewModel.AiSensitivitySaveResult? = aiProfileWriteMutex.withLock {
                if (seq != aiSensitivitySaveSeq.get()) {
                    return@withLock null
                }
                val currentPolicy = currentPolicyProvider()()
                if (currentPolicy.isEffectivelySupervised && !currentPolicy.isSelfControlAllowed) {
                    desiredSensitivity = null
                    isSavingSensitivity = false
                    uiState.update {
                        it.copy(
                            isAiControlLocked = true,
                            aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(currentPolicy.screenAiSensitivity)
                        )
                    }
                    return@withLock SettingsViewModel.AiSensitivitySaveResult.LOCKED
                }
                val mergeOutcome = try {
                    localAiProfileUpdaterProvider()(null, parsed.wireValue)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed saving screenAiSensitivity=%s", parsed.wireValue)
                    AiPolicyMergeOutcome.Error(e.message ?: "save_failed", e)
                }
                if (seq != aiSensitivitySaveSeq.get()) {
                    return@withLock null
                }
                isSavingSensitivity = false
                when (mergeOutcome) {
                    is AiPolicyMergeOutcome.Merged -> {
                        val saved = mergeOutcome.policy
                        desiredSensitivity = null
                        val appliedSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(saved.screenAiSensitivity)
                        val snapshot = AiEnginePolicySnapshot.fromPolicy(
                            bundle = saved,
                            engineV2Enabled = AiEngineFlags.isPrecautionaryCurtainEnabled
                        )
                        activeCoordinatorProvider()()?.applyPolicySnapshot(snapshot)
                        uiState.update { it.copy(aiSensitivity = appliedSensitivity) }
                        SettingsViewModel.AiSensitivitySaveResult.SAVED
                    }
                    is AiPolicyMergeOutcome.Unauthorized -> {
                        desiredSensitivity = null
                        val latest = currentPolicyProvider()()
                        uiState.update {
                            it.copy(
                                isAiControlLocked = true,
                                aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(latest.screenAiSensitivity)
                            )
                        }
                        SettingsViewModel.AiSensitivitySaveResult.LOCKED
                    }
                    else -> {
                        desiredSensitivity = null
                        val latest = currentPolicyProvider()()
                        uiState.update {
                            it.copy(
                                aiSensitivity = DevicePolicyBundle.normalizeScreenAiSensitivity(latest.screenAiSensitivity)
                            )
                        }
                        SettingsViewModel.AiSensitivitySaveResult.FAILED
                    }
                }
            }
            if (outcome != null && onResult != null) {
                withContext(mainDispatcherProvider()) {
                    onResult(outcome)
                }
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SettingsVM"
    }
}
