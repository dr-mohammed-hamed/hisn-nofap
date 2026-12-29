package com.drmohammed.antiporn.pageshield.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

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
        val preparedConfig = prepareConfigWithDefaults(policy.pageShieldConfig)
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
            viewModelScope.launch(Dispatchers.IO) {
                val installed = PageShieldAppListResolver.resolveInstalledPackages(
                    getApplication<Application>().packageManager
                )
                val sorted = PageShieldAppListResolver.sortApps(
                    apps = PageShieldRegistry.registeredApps,
                    installedPackages = installed,
                    isRemote = false
                )
                _uiState.update { current ->
                    current.copy(orderedApps = sorted, installedPackages = installed)
                }
            }
        }
    }

    private fun prepareConfigWithDefaults(config: PageShieldConfig): PageShieldConfig {
        val mergedPolicies = config.appPolicies.toMutableMap()
        for (app in PageShieldRegistry.registeredApps) {
            if (!mergedPolicies.containsKey(app.packageName)) {
                mergedPolicies[app.packageName] = AppPageShieldPolicy(packageName = app.packageName)
            }
        }
        return config.copy(appPolicies = mergedPolicies)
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
                current.copy(
                    isAccessibilityActive = isActive,
                    isServiceBoundNow = isBound,
                    isEnabledInSystemSettings = isEnabledInSettings,
                    isStandbyHealthy = isStandby,
                    canWriteSecureSettings = canWrite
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
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, current.invalidFreezeDurationInputs)
            )
        }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            val updatedLocks = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            current.copy(
                guardianLockedTargets = updatedLocks,
                hasUnsavedChanges = computeHasUnsavedChanges(current.config, updatedLocks, current.invalidFreezeDurationInputs)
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
            val updatedPages = if (enabled) currentAppPolicy.enabledPageIds + pageId else currentAppPolicy.enabledPageIds - pageId
            currentPolicies[packageName] = currentAppPolicy.copy(enabledPageIds = updatedPages)
            val updatedConfig = current.config.copy(appPolicies = currentPolicies)
            current.copy(
                config = updatedConfig,
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, current.invalidFreezeDurationInputs)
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
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, updatedInvalid)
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
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, updatedInvalid)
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
        var acquired = false
        var validationFailed = false
        lateinit var state: PageShieldSettingsUiState
        _uiState.update { current ->
            if (current.isLoading) {
                current
            } else if (!PageShieldFreezeValidation.canSave(current.config, current.invalidFreezeDurationInputs)) {
                validationFailed = true
                current
            } else {
                acquired = true
                state = current
                current.copy(isLoading = true, errorMessage = null, lastReconcileResult = null)
            }
        }
        if (validationFailed) {
            _events.trySend(PageShieldSettingsEvent.ValidationFailed(R.string.page_shield_freeze_range_error))
            onComplete?.invoke(false, null, null)
            return
        }
        if (!acquired) {
            onComplete?.invoke(false, null, null)
            return
        }

        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val (success, updatedPolicy, reconcileResult) = if (state.isRemote) {
                    val remote = PageShieldPolicyPersistence.saveRemote(
                        app, policyRepository, initialPolicy, state.wardId, state.config, state.guardianLockedTargets
                    )
                    Triple(remote.success, remote.effectiveUpdated, null)
                } else {
                    val local = PageShieldPolicyPersistence.saveLocal(app, policyRepository, state.config)
                    Triple(local.success, local.updatedPolicy, local.reconcileResult)
                }
                handleSaveOutcome(app, state, success, updatedPolicy, reconcileResult)
                onComplete?.invoke(success, updatedPolicy, reconcileResult)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving PageShield settings")
                _uiState.update { it.copy(isLoading = false, errorMessage = e.message) }
                _events.send(PageShieldSettingsEvent.SaveFailed)
                onComplete?.invoke(false, null, null)
            }
        }
    }

    private suspend fun handleSaveOutcome(
        app: Application,
        savedState: PageShieldSettingsUiState,
        success: Boolean,
        updatedPolicy: DevicePolicyBundle,
        reconcileResult: AccessibilityReconcileResult?
    ) {
        if (success) {
            val effectivePreparedConfig = prepareConfigWithDefaults(updatedPolicy.pageShieldConfig)
            initialPolicy = updatedPolicy
            initialPreparedConfig = effectivePreparedConfig
            if (savedState.isRemote) {
                initialGuardianLockedTargets = updatedPolicy.guardianLockedTargets
            } else {
                refreshEngineStatus()
            }
            _uiState.update { current ->
                val nextConfig = if (current.config == savedState.config) effectivePreparedConfig else current.config
                val nextLocks = if (savedState.isRemote && current.guardianLockedTargets == savedState.guardianLockedTargets) {
                    updatedPolicy.guardianLockedTargets
                } else {
                    current.guardianLockedTargets
                }
                val nextInvalid = if (current.config == savedState.config) emptyMap() else current.invalidFreezeDurationInputs
                current.copy(
                    config = nextConfig,
                    guardianLockedTargets = nextLocks,
                    isLoading = false,
                    isSaved = true,
                    invalidFreezeDurationInputs = nextInvalid,
                    hasUnsavedChanges = computeHasUnsavedChanges(nextConfig, nextLocks, nextInvalid),
                    lastReconcileResult = reconcileResult ?: current.lastReconcileResult
                )
            }
            _events.send(
                PageShieldSettingsEvent.SaveSucceeded(
                    updatedPolicy = updatedPolicy,
                    reconcileResult = reconcileResult,
                    isRemote = savedState.isRemote,
                    savedWhileDisabled = !updatedPolicy.pageShieldConfig.isEnabled
                )
            )
        } else {
            val failedMsg = if (savedState.isRemote) null else app.getString(R.string.page_shield_save_failed_toast)
            _uiState.update { it.copy(isLoading = false, isSaved = false, errorMessage = failedMsg) }
            _events.send(PageShieldSettingsEvent.SaveFailed)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PageShieldVM"
    }
}
