package com.drmohammed.antiporn.waqfa.ui.settings

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

sealed class WaqfaSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val pendingUsageAccessPrompt: Boolean,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false
    ) : WaqfaSettingsEvent()

    data object SaveFailed : WaqfaSettingsEvent()
    data object RemoteLoadFailed : WaqfaSettingsEvent()
}

enum class WaqfaEngineType {
    INSTANT_0MS,
    USAGE_STATS_FALLBACK,
    DORMANT
}

data class WaqfaSettingsUiState(
    val config: WaqfaConfig = WaqfaConfig(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val engineType: WaqfaEngineType = WaqfaEngineType.DORMANT,
    val showPermissionDialog: Boolean = false,
    val isAutoUpgradedByOtherFeature: Boolean = false,
    val hasUsageStatsPermission: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val wardHasAccessibilityService: Boolean? = null,
    val wardHasUsageStats: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val pendingManualActivation: AccessibilityReconcileResult.NeedsManualActivation? = null,
    val pendingUsageAccessPrompt: Boolean = false
)

class WaqfaSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val sessionManager: WaqfaSessionManager = WaqfaSessionManager.getInstance(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(WaqfaSettingsUiState())
    val uiState: StateFlow<WaqfaSettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<WaqfaSettingsEvent>(Channel.BUFFERED)
    val events: Flow<WaqfaSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialConfig: WaqfaConfig? = null
    private var isInitialized = false

    fun initialize(isRemote: Boolean, wardId: String?, policyJson: String?) {
        if (isInitialized) {
            refreshEngineStatus()
            return
        }
        isInitialized = true
        val parsedJsonPolicy = if (!policyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(policyJson).also {
                if (it == null) {
                    Timber.tag(TAG).w("Failed parsing remote policyJson for Waqfa")
                }
            }
        } else {
            null
        }

        val policy = parsedJsonPolicy ?: if (isRemote) {
            Timber.tag(TAG).e("Missing remote policy for Waqfa (wardId=%s); refusing local fallback", wardId)
            _uiState.update { it.copy(isRemote = true, wardId = wardId) }
            _events.trySend(WaqfaSettingsEvent.RemoteLoadFailed)
            return
        } else {
            policyRepository.getCurrentPolicy()
        }

        initialPolicy = policy
        initialConfig = policy.waqfaConfig
        val autoUpgraded = computeAutoUpgradedByOtherFeature(policy)

        _uiState.update {
            it.copy(
                config = policy.waqfaConfig,
                isRemote = isRemote,
                wardId = wardId,
                isAutoUpgradedByOtherFeature = autoUpgraded,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardHasUsageStats = policy.wardHasUsageStats,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings
            )
        }

        refreshEngineStatus()
    }

    fun refreshEngineStatus() {
        val currentState = _uiState.value
        if (currentState.isRemote) {
            val remoteEngine = when {
                currentState.wardHasAccessibilityService == true -> WaqfaEngineType.INSTANT_0MS
                currentState.wardHasUsageStats == true -> WaqfaEngineType.USAGE_STATS_FALLBACK
                else -> WaqfaEngineType.DORMANT
            }
            _uiState.update { it.copy(engineType = remoteEngine) }
            return
        }

        val app = getApplication<Application>()
        val latestPolicy = try {
            policyRepository.getCurrentPolicy()
        } catch (_: Throwable) {
            initialPolicy
        }
        val autoUpgraded = computeAutoUpgradedByOtherFeature(latestPolicy)

        val a11yActive = AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(app) ||
            ForegroundAppEventBus.getInstance(app).isAccessibilityActive.value

        val hasUsage = CurfewForegroundWatcher.hasUsageStatsPermission(app)
        val useInstant = currentState.config.useInstantAccessibilityMode

        val engine = when {
            autoUpgraded && a11yActive -> WaqfaEngineType.INSTANT_0MS
            useInstant -> if (a11yActive) WaqfaEngineType.INSTANT_0MS else WaqfaEngineType.DORMANT
            else -> when {
                a11yActive -> WaqfaEngineType.INSTANT_0MS
                hasUsage -> WaqfaEngineType.USAGE_STATS_FALLBACK
                else -> WaqfaEngineType.DORMANT
            }
        }

        _uiState.update {
            it.copy(
                engineType = engine,
                isAutoUpgradedByOtherFeature = autoUpgraded,
                hasUsageStatsPermission = hasUsage,
                isAccessibilityActive = a11yActive
            )
        }
    }

    fun setWaqfaEnabled(enabled: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(isEnabled = enabled)) }
        refreshEngineStatus()
    }

    fun setUseInstantAccessibilityMode(enabled: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(useInstantAccessibilityMode = enabled)) }
        refreshEngineStatus()
    }

    fun dismissPermissionDialog() {
        _uiState.update { it.copy(showPermissionDialog = false) }
    }

    fun clearPendingPrompts() {
        _uiState.update {
            it.copy(
                pendingManualActivation = null,
                pendingUsageAccessPrompt = false
            )
        }
    }

    fun setTargetPackages(packages: Set<String>) {
        _uiState.update { it.copy(config = it.config.copy(targetPackages = packages)) }
    }

    fun setReasonRequired(required: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(isReasonRequired = required)) }
    }

    fun setProgressiveDelayEnabled(enabled: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(isProgressiveDelayEnabled = enabled)) }
    }

    fun setTimeoutReactionType(type: WaqfaTimeoutReactionType) {
        _uiState.update { it.copy(config = it.config.copy(timeoutReactionType = type)) }
    }

    fun setCooldownMinutes(minutes: Int) {
        val valid = minutes.coerceAtLeast(1)
        _uiState.update { it.copy(config = it.config.copy(cooldownMinutes = valid)) }
    }

    fun setAllowOpenSession(allow: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(allowOpenSession = allow)) }
    }

    fun setAllowCustomDuration(allow: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(allowCustomDuration = allow)) }
    }

    fun addQuickDuration(minutes: Int) {
        val valid = minutes.coerceIn(1, 180)
        val currentList = _uiState.value.config.quickDurationsMinutes.toMutableList()
        if (!currentList.contains(valid)) {
            currentList.add(valid)
            currentList.sort()
            _uiState.update { it.copy(config = it.config.copy(quickDurationsMinutes = currentList)) }
        }
    }

    fun removeQuickDuration(minutes: Int): Boolean {
        val currentList = _uiState.value.config.quickDurationsMinutes.toMutableList()
        if (currentList.size <= 1) {
            return false // Cannot remove the last remaining duration
        }
        val removed = currentList.remove(minutes)
        if (removed) {
            _uiState.update { it.copy(config = it.config.copy(quickDurationsMinutes = currentList)) }
        }
        return removed
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialConfig ?: return false
        val current = _uiState.value.config
        val hasRuleChanges = current.copy(isEnabled = initial.isEnabled) != initial
        val hasEffectiveRules = current.targetPackages.isNotEmpty()
        return ShieldSaveActivationGuard.shouldPromptMasterActivation(
            wasEnabledInitially = initial.isEnabled,
            isEnabledNow = current.isEnabled,
            hasRuleChanges = hasRuleChanges,
            hasEffectiveRules = hasEffectiveRules
        )
    }

    /**
     * واجهة متوافقة مع الإصدارات السابقة لحفظ الإعدادات.
     */
    fun saveSettings(onComplete: (Boolean, DevicePolicyBundle?) -> Unit) {
        saveSettings { success, updatedPolicy, _ ->
            onComplete(success, updatedPolicy)
        }
    }

    fun saveSettings(onComplete: ((Boolean, DevicePolicyBundle?, AccessibilityReconcileResult?) -> Unit)? = null) {
        if (_uiState.value.isLoading) {
            onComplete?.invoke(false, null, null)
            return
        }
        val state = _uiState.value
        _uiState.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                pendingManualActivation = null,
                pendingUsageAccessPrompt = false
            )
        }

        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                if (state.isRemote) {
                    val (pushed, fallbackUpdated) = withContext(Dispatchers.IO + NonCancellable) {
                        val base = initialPolicy ?: policyRepository.getCurrentPolicy()
                        val ward = state.wardId
                        val remoteResult = if (!ward.isNullOrBlank()) {
                            val accRepo = AccountabilityRepository.getInstance(app)
                            policyRepository.mergeAndPushRemotePolicyPatch(
                                wardUid = ward,
                                fallbackPolicy = base,
                                guardianUidFallback = accRepo.getCachedUid(),
                                guardianNameFallback = accRepo.getMyDisplayName()
                            ) { latest ->
                                latest.copy(
                                    waqfaConfig = state.config,
                                    version = latest.version + 1,
                                    updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                                )
                            }
                        } else {
                            base.copy(waqfaConfig = state.config)
                        }
                        remoteResult to base.copy(waqfaConfig = state.config)
                    }
                    val success = pushed != null
                    val effectiveUpdated = pushed ?: fallbackUpdated
                    _uiState.update { it.copy(isLoading = false, isSaved = success) }
                    if (success) {
                        _events.send(
                            WaqfaSettingsEvent.SaveSucceeded(
                                updatedPolicy = effectiveUpdated,
                                reconcileResult = null,
                                pendingUsageAccessPrompt = false,
                                isRemote = true,
                                savedWhileDisabled = !state.config.isEnabled
                            )
                        )
                    } else {
                        _events.send(WaqfaSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, effectiveUpdated, null)
                } else {
                    val resultTriple = withContext(Dispatchers.IO + NonCancellable) {
                        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
                            .isEffectivelyProtectedByAccessibility(app)

                        val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(waqfaConfig = state.config)
                        }
                        val success = savedPolicy != null
                        val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy().copy(waqfaConfig = state.config)
                        var reconcileResult: AccessibilityReconcileResult? = null
                        if (success) {
                            sessionManager.updateConfig(state.config)
                            if (AccessibilityPolicyCoordinator.isAccessibilityRequired(updatedPolicy)) {
                                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                                    .clearStandbyState(app)
                            }
                            val rawReconcile = AccessibilityPolicyCoordinator.reconcile(app, updatedPolicy)
                            reconcileResult = if (!wasA11yActiveBeforeSave && rawReconcile is AccessibilityReconcileResult.AlreadyActive) {
                                AccessibilityReconcileResult.EnabledSilently
                            } else {
                                rawReconcile
                            }
                        }
                        Triple(success, updatedPolicy, reconcileResult)
                    }

                    val (success, updatedPolicy, reconcileResult) = resultTriple
                    if (success) {
                        initialPolicy = updatedPolicy
                        initialConfig = updatedPolicy.waqfaConfig
                        refreshEngineStatus()

                        val autoUpgraded = computeAutoUpgradedByOtherFeature(updatedPolicy)
                        val hasUsage = CurfewForegroundWatcher.hasUsageStatsPermission(app)
                        val isA11yNowActive = _uiState.value.isAccessibilityActive
                        val needsUsagePrompt = !updatedPolicy.waqfaConfig.useInstantAccessibilityMode &&
                            updatedPolicy.waqfaConfig.isEnabled &&
                            updatedPolicy.waqfaConfig.targetPackages.isNotEmpty() &&
                            !autoUpgraded &&
                            !hasUsage &&
                            !isA11yNowActive
                        val manualActivation = reconcileResult as? AccessibilityReconcileResult.NeedsManualActivation

                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                isSaved = true,
                                pendingManualActivation = manualActivation,
                                pendingUsageAccessPrompt = needsUsagePrompt
                            )
                        }
                        _events.send(
                            WaqfaSettingsEvent.SaveSucceeded(
                                updatedPolicy = updatedPolicy,
                                reconcileResult = reconcileResult,
                                pendingUsageAccessPrompt = needsUsagePrompt,
                                isRemote = false,
                                savedWhileDisabled = !state.config.isEnabled
                            )
                        )
                    } else {
                        val failedMsg = app.getString(com.drmohammed.antiporn.R.string.waqfa_settings_save_failed_toast)
                        _uiState.update { it.copy(isLoading = false, errorMessage = failedMsg) }
                        _events.send(WaqfaSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, updatedPolicy, reconcileResult)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving waqfa settings")
                _uiState.update { it.copy(isLoading = false, errorMessage = e.message) }
                _events.send(WaqfaSettingsEvent.SaveFailed)
                onComplete?.invoke(false, null, null)
            }
        }
    }

    private fun computeAutoUpgradedByOtherFeature(policy: DevicePolicyBundle?): Boolean {
        if (policy == null) return false
        return (com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
            .getRequiredReasons(policy) -
            com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason.WAQFA_INSTANT)
            .isNotEmpty()
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaSettingsVM"
    }
}
