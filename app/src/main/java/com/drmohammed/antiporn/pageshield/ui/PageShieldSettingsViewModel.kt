package com.drmohammed.antiporn.pageshield.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.pageshield.engine.PageShieldAccessibilityHook
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

sealed class PageShieldSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false
    ) : PageShieldSettingsEvent()

    data object SaveFailed : PageShieldSettingsEvent()
    data class ValidationFailed(val messageRes: Int) : PageShieldSettingsEvent()
    data object RemoteLoadFailed : PageShieldSettingsEvent()
}

internal object PageShieldFreezeValidation {
    fun parseValidMinutes(rawText: String): Int? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val mins = trimmed.toIntOrNull() ?: return null
        return mins.takeIf { it in AppPageShieldPolicy.MIN_FREEZE_MINUTES..AppPageShieldPolicy.MAX_FREEZE_MINUTES }
    }

    fun hasActiveValidationErrors(
        config: PageShieldConfig,
        invalidFreezeDurationInputs: Map<String, String>
    ): Boolean = invalidFreezeDurationInputs.keys.any { pkg ->
        config.appPolicies[pkg]?.reaction == PageShieldReaction.EXIT_AND_FREEZE
    }

    fun canSave(
        config: PageShieldConfig,
        invalidFreezeDurationInputs: Map<String, String>
    ): Boolean = !hasActiveValidationErrors(config, invalidFreezeDurationInputs)

    fun recordInvalidRawInput(
        current: Map<String, String>,
        packageName: String,
        rawText: String
    ): Map<String, String> = current + (packageName to rawText)

    fun clearForPackage(
        current: Map<String, String>,
        packageName: String
    ): Map<String, String> = current - packageName
}

data class PageShieldSettingsUiState(
    val config: PageShieldConfig = PageShieldConfig(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val expandedPackages: Set<String> = emptySet(),
    val invalidFreezeDurationInputs: Map<String, String> = emptyMap(),
    val hasUnsavedChanges: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val isServiceBoundNow: Boolean = false,
    val isEnabledInSystemSettings: Boolean = false,
    val isStandbyHealthy: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val runtimeStatus: ShieldRuntimeStatus = ShieldRuntimeStatus.OFF,
    val wardHasAccessibilityService: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val lastReconcileResult: AccessibilityReconcileResult? = null,
    val guardianLockedTargets: Map<String, String> = emptyMap()
) {
    val hasValidationErrors: Boolean
        get() = PageShieldFreezeValidation.hasActiveValidationErrors(config, invalidFreezeDurationInputs)
}

class PageShieldSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(PageShieldSettingsUiState())
    val uiState: StateFlow<PageShieldSettingsUiState> = _uiState.asStateFlow()
    private var engineStatusJob: Job? = null

    private val _events = Channel<PageShieldSettingsEvent>(Channel.BUFFERED)
    val events: Flow<PageShieldSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialPreparedConfig: PageShieldConfig? = null
    private var initialGuardianLockedTargets: Map<String, String> = emptyMap()
    private var isInitialized = false

    fun initialize(
        isRemote: Boolean,
        wardId: String?,
        policyJson: String?,
        preResolvedPolicy: DevicePolicyBundle? = null
    ) {
        if (isInitialized) {
            if (!isRemote) refreshEngineStatus()
            return
        }
        isInitialized = true
        val parsedJsonPolicy = preResolvedPolicy ?: if (!policyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(policyJson).also {
                if (it == null) {
                    Timber.tag(TAG).w("Failed parsing remote policyJson for PageShield")
                }
            }
        } else {
            null
        }

        val policy = parsedJsonPolicy ?: if (isRemote) {
            Timber.tag(TAG).e("Missing remote policy for PageShield (wardId=%s); refusing local fallback", wardId)
            _uiState.update { it.copy(isRemote = true, wardId = wardId) }
            _events.trySend(PageShieldSettingsEvent.RemoteLoadFailed)
            return
        } else {
            policyRepository.getCurrentPolicy()
        }

        initialPolicy = policy
        val config = policy.pageShieldConfig

        // Ensure default policies exist for all registered apps in the UI state
        val mergedPolicies = config.appPolicies.toMutableMap()
        for (app in PageShieldRegistry.registeredApps) {
            if (!mergedPolicies.containsKey(app.packageName)) {
                mergedPolicies[app.packageName] = AppPageShieldPolicy(packageName = app.packageName)
            }
        }
        val preparedConfig = config.copy(appPolicies = mergedPolicies)
        initialPreparedConfig = preparedConfig
        initialGuardianLockedTargets = policy.guardianLockedTargets

        // Expand only apps with active rules so inactive apps start cleanly collapsed
        val initiallyExpanded = PageShieldRegistry.registeredApps
            .map { it.packageName }
            .filter { pkg -> preparedConfig.appPolicies[pkg]?.enabledPageIds?.isNotEmpty() == true }
            .toSet()

        _uiState.update {
            it.copy(
                config = preparedConfig,
                isRemote = isRemote,
                wardId = wardId,
                expandedPackages = initiallyExpanded,
                invalidFreezeDurationInputs = emptyMap(),
                hasUnsavedChanges = false,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings,
                guardianLockedTargets = policy.guardianLockedTargets
            )
        }

        if (!isRemote) {
            refreshEngineStatus()
        }
    }

    fun getPolicyForRemoteHandoff(): DevicePolicyBundle? = initialPolicy

    fun refreshEngineStatus() {
        if (_uiState.value.isRemote) return
        val app = getApplication<Application>()
        engineStatusJob?.cancel()
        engineStatusJob = viewModelScope.launch(Dispatchers.IO) {
            val isBound = HisnAccessibilityService.instance != null
            val isEnabledInSettings = AccessibilitySelfActivator.isServiceEnabledInSettings(app)
            val isStandby = OnDemandA11yController.isStandbyHealthy(app)
            val canWrite = AccessibilitySelfActivator.canWriteSecureSettings(app)
            val isActive = isBound || isEnabledInSettings || isStandby

            _uiState.update { current ->
                val hasRules = current.config.appPolicies.values.any { it.enabledPageIds.isNotEmpty() }
                val status = resolveAccessibilityShieldStatus(
                    isEnabledInPolicy = current.config.isEnabled,
                    hasRules = hasRules,
                    isServiceBoundNow = isBound,
                    isEnabledInSystemSettings = isEnabledInSettings,
                    isStandbyHealthy = isStandby,
                    canWriteSecureSettings = canWrite
                )
                current.copy(
                    isAccessibilityActive = isActive,
                    isServiceBoundNow = isBound,
                    isEnabledInSystemSettings = isEnabledInSettings,
                    isStandbyHealthy = isStandby,
                    canWriteSecureSettings = canWrite,
                    runtimeStatus = status
                )
            }
        }
    }

    private fun computeHasUnsavedChanges(
        config: PageShieldConfig,
        guardianLockedTargets: Map<String, String>,
        invalidFreezeDurationInputs: Map<String, String>
    ): Boolean {
        val initCfg = initialPreparedConfig ?: return false
        if (config != initCfg) return true
        if (PageShieldFreezeValidation.hasActiveValidationErrors(config, invalidFreezeDurationInputs)) return true
        return _uiState.value.isRemote && guardianLockedTargets != initialGuardianLockedTargets
    }

    fun setMasterEnabled(enabled: Boolean) {
        _uiState.update { current ->
            val updatedConfig = current.config.copy(isEnabled = enabled)
            current.copy(
                config = updatedConfig,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    updatedConfig,
                    current.guardianLockedTargets,
                    current.invalidFreezeDurationInputs
                )
            )
        }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            val updatedLocks = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            current.copy(
                guardianLockedTargets = updatedLocks,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    current.config,
                    updatedLocks,
                    current.invalidFreezeDurationInputs
                )
            )
        }
    }

    fun toggleAppExpanded(packageName: String) {
        _uiState.update { current ->
            val updated = if (current.expandedPackages.contains(packageName)) {
                current.expandedPackages - packageName
            } else {
                current.expandedPackages + packageName
            }
            current.copy(expandedPackages = updated)
        }
    }

    fun setPageEnabled(packageName: String, pageId: String, enabled: Boolean) {
        _uiState.update { current ->
            val currentPolicies = current.config.appPolicies.toMutableMap()
            val currentAppPolicy = currentPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)

            val updatedPages = if (enabled) {
                currentAppPolicy.enabledPageIds + pageId
            } else {
                currentAppPolicy.enabledPageIds - pageId
            }

            currentPolicies[packageName] = currentAppPolicy.copy(enabledPageIds = updatedPages)
            val updatedConfig = current.config.copy(appPolicies = currentPolicies)
            current.copy(
                config = updatedConfig,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    updatedConfig,
                    current.guardianLockedTargets,
                    current.invalidFreezeDurationInputs
                )
            )
        }
    }

    fun setReaction(packageName: String, reaction: PageShieldReaction) {
        _uiState.update { current ->
            val currentPolicies = current.config.appPolicies.toMutableMap()
            val currentAppPolicy = currentPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)
            currentPolicies[packageName] = currentAppPolicy.copy(reaction = reaction)
            val updatedConfig = current.config.copy(appPolicies = currentPolicies)
            val updatedInvalid = if (reaction == PageShieldReaction.EXIT_ONLY) {
                PageShieldFreezeValidation.clearForPackage(current.invalidFreezeDurationInputs, packageName)
            } else {
                current.invalidFreezeDurationInputs
            }
            current.copy(
                config = updatedConfig,
                invalidFreezeDurationInputs = updatedInvalid,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    updatedConfig,
                    current.guardianLockedTargets,
                    updatedInvalid
                )
            )
        }
    }

    fun setFreezeDurationMinutes(packageName: String, minutes: Int) {
        val coerced = minutes.coerceIn(AppPageShieldPolicy.MIN_FREEZE_MINUTES, AppPageShieldPolicy.MAX_FREEZE_MINUTES)
        _uiState.update { current ->
            val currentPolicies = current.config.appPolicies.toMutableMap()
            val currentAppPolicy = currentPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)
            currentPolicies[packageName] = currentAppPolicy.copy(freezeDurationMinutes = coerced)
            val updatedConfig = current.config.copy(appPolicies = currentPolicies)
            val updatedInvalid = PageShieldFreezeValidation.clearForPackage(current.invalidFreezeDurationInputs, packageName)
            current.copy(
                config = updatedConfig,
                invalidFreezeDurationInputs = updatedInvalid,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    updatedConfig,
                    current.guardianLockedTargets,
                    updatedInvalid
                )
            )
        }
    }

    fun onFreezeDurationInputChanged(packageName: String, rawText: String): Boolean {
        val parsed = PageShieldFreezeValidation.parseValidMinutes(rawText)
        if (parsed == null) {
            _uiState.update { current ->
                val updatedInvalid = PageShieldFreezeValidation.recordInvalidRawInput(
                    current.invalidFreezeDurationInputs,
                    packageName,
                    rawText
                )
                current.copy(
                    invalidFreezeDurationInputs = updatedInvalid,
                    hasUnsavedChanges = computeHasUnsavedChanges(
                        current.config,
                        current.guardianLockedTargets,
                        updatedInvalid
                    )
                )
            }
            return false
        }
        setFreezeDurationMinutes(packageName, parsed)
        return true
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialPreparedConfig ?: return false
        val current = _uiState.value.config
        val hasRuleChanges = current.copy(isEnabled = initial.isEnabled) != initial
        val hasEffectiveRules = current.appPolicies.values.any { it.enabledPageIds.isNotEmpty() }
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
        if (!PageShieldFreezeValidation.canSave(state.config, state.invalidFreezeDurationInputs)) {
            _events.trySend(PageShieldSettingsEvent.ValidationFailed(R.string.page_shield_freeze_range_error))
            onComplete?.invoke(false, null, null)
            return
        }
        _uiState.update { it.copy(isLoading = true, errorMessage = null, lastReconcileResult = null) }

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
                                    pageShieldConfig = state.config,
                                    guardianLockedTargets = PolicyMergeUtils.mergeMap(
                                        latest = latest.guardianLockedTargets,
                                        base = base.guardianLockedTargets,
                                        draft = state.guardianLockedTargets
                                    ),
                                    version = latest.version + 1,
                                    updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                                )
                            }
                        } else {
                            base.copy(pageShieldConfig = state.config)
                        }
                        remoteResult to base.copy(pageShieldConfig = state.config)
                    }
                    val success = pushed != null
                    val effectiveUpdated = pushed ?: fallbackUpdated
                    if (success) {
                        initialPolicy = effectiveUpdated
                        initialPreparedConfig = state.config
                        initialGuardianLockedTargets = state.guardianLockedTargets
                    }
                    _uiState.update { current ->
                        val nextInvalid = if (success && current.config == state.config) {
                            emptyMap()
                        } else {
                            current.invalidFreezeDurationInputs
                        }
                        current.copy(
                            isLoading = false,
                            isSaved = success,
                            invalidFreezeDurationInputs = nextInvalid,
                            hasUnsavedChanges = if (success) {
                                computeHasUnsavedChanges(
                                    current.config,
                                    current.guardianLockedTargets,
                                    nextInvalid
                                )
                            } else {
                                current.hasUnsavedChanges
                            }
                        )
                    }
                    if (success) {
                        _events.send(
                            PageShieldSettingsEvent.SaveSucceeded(
                                updatedPolicy = effectiveUpdated,
                                reconcileResult = null,
                                isRemote = true,
                                savedWhileDisabled = !state.config.isEnabled
                            )
                        )
                    } else {
                        _events.send(PageShieldSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, effectiveUpdated, null)
                } else {
                    val resultTriple = withContext(Dispatchers.IO + NonCancellable) {
                        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
                            .isEffectivelyProtectedByAccessibility(app)

                        val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(pageShieldConfig = state.config)
                        }
                        val success = savedPolicy != null
                        val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy().copy(pageShieldConfig = state.config)
                        var reconcileResult: AccessibilityReconcileResult? = null
                        if (success) {
                            PageShieldAccessibilityHook.getInstance().updateConfig(state.config)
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
                        initialPreparedConfig = state.config
                        refreshEngineStatus()
                        _uiState.update { current ->
                            val nextInvalid = if (current.config == state.config) {
                                emptyMap()
                            } else {
                                current.invalidFreezeDurationInputs
                            }
                            current.copy(
                                isLoading = false,
                                isSaved = true,
                                invalidFreezeDurationInputs = nextInvalid,
                                hasUnsavedChanges = computeHasUnsavedChanges(
                                    current.config,
                                    current.guardianLockedTargets,
                                    nextInvalid
                                ),
                                lastReconcileResult = reconcileResult
                            )
                        }
                        _events.send(
                            PageShieldSettingsEvent.SaveSucceeded(
                                updatedPolicy = updatedPolicy,
                                reconcileResult = reconcileResult,
                                isRemote = false,
                                savedWhileDisabled = !state.config.isEnabled
                            )
                        )
                    } else {
                        val failedMsg = app.getString(R.string.page_shield_save_failed_toast)
                        _uiState.update { it.copy(isLoading = false, errorMessage = failedMsg) }
                        _events.send(PageShieldSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, updatedPolicy, reconcileResult)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving PageShield settings")
                _uiState.update { it.copy(isLoading = false, errorMessage = e.message) }
                _events.send(PageShieldSettingsEvent.SaveFailed)
                onComplete?.invoke(false, null, null)
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PageShieldVM"
    }
}
