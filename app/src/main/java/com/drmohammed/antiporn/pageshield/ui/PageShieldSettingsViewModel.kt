package com.drmohammed.antiporn.pageshield.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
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
    data object RemoteLoadFailed : PageShieldSettingsEvent()
}

data class PageShieldSettingsUiState(
    val config: PageShieldConfig = PageShieldConfig(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val expandedPackages: Set<String> = emptySet(),
    val isAccessibilityActive: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val wardHasAccessibilityService: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val lastReconcileResult: AccessibilityReconcileResult? = null,
    val hiddenBrowserConfig: HiddenBrowserShieldConfig = HiddenBrowserShieldConfig(),
    val guardianLockedTargets: Map<String, String> = emptyMap()
)

class PageShieldSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(PageShieldSettingsUiState())
    val uiState: StateFlow<PageShieldSettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<PageShieldSettingsEvent>(Channel.BUFFERED)
    val events: Flow<PageShieldSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialPreparedConfig: PageShieldConfig? = null
    private var isInitialized = false

    fun initialize(isRemote: Boolean, wardId: String?, policyJson: String?) {
        if (isInitialized) {
            if (!isRemote) refreshEngineStatus()
            return
        }
        isInitialized = true
        val parsedJsonPolicy = if (!policyJson.isNullOrBlank()) {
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

        // Expand all registered apps by default so the user sees all available protections
        val allPackages = PageShieldRegistry.registeredApps.map { it.packageName }.toSet()

        _uiState.update {
            it.copy(
                config = preparedConfig,
                isRemote = isRemote,
                wardId = wardId,
                expandedPackages = allPackages,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings,
                hiddenBrowserConfig = policy.hiddenBrowserShieldConfig.normalized(),
                guardianLockedTargets = policy.guardianLockedTargets
            )
        }

        if (!isRemote) {
            refreshEngineStatus()
            viewModelScope.launch {
                policyRepository.currentPolicyFlow.collect { latest ->
                    _uiState.update {
                        it.copy(hiddenBrowserConfig = latest.hiddenBrowserShieldConfig.normalized())
                    }
                }
            }
        }
    }

    fun getPolicyForRemoteHandoff(): DevicePolicyBundle? = initialPolicy

    fun syncRemoteHiddenBrowserPolicy(updatedPolicy: DevicePolicyBundle) {
        val normalizedHb = updatedPolicy.hiddenBrowserShieldConfig.normalized()
        initialPolicy = (initialPolicy ?: updatedPolicy).copy(
            hiddenBrowserShieldConfig = normalizedHb,
            version = updatedPolicy.version,
            updatedAt = updatedPolicy.updatedAt
        )
        _uiState.update { it.copy(hiddenBrowserConfig = normalizedHb) }
    }

    fun refreshEngineStatus() {
        if (_uiState.value.isRemote) return
        val app = getApplication<Application>()
        val isActive = AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(app)
        val canWrite = AccessibilitySelfActivator.canWriteSecureSettings(app)

        _uiState.update {
            it.copy(
                isAccessibilityActive = isActive,
                canWriteSecureSettings = canWrite
            )
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        _uiState.update {
            it.copy(config = it.config.copy(isEnabled = enabled))
        }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            current.copy(
                guardianLockedTargets = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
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
            current.copy(config = current.config.copy(appPolicies = currentPolicies))
        }
    }

    fun setReaction(packageName: String, reaction: PageShieldReaction) {
        _uiState.update { current ->
            val currentPolicies = current.config.appPolicies.toMutableMap()
            val currentAppPolicy = currentPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)
            currentPolicies[packageName] = currentAppPolicy.copy(reaction = reaction)
            current.copy(config = current.config.copy(appPolicies = currentPolicies))
        }
    }

    fun setFreezeDurationMinutes(packageName: String, minutes: Int) {
        val coerced = minutes.coerceIn(AppPageShieldPolicy.MIN_FREEZE_MINUTES, AppPageShieldPolicy.MAX_FREEZE_MINUTES)
        _uiState.update { current ->
            val currentPolicies = current.config.appPolicies.toMutableMap()
            val currentAppPolicy = currentPolicies[packageName] ?: AppPageShieldPolicy(packageName = packageName)
            currentPolicies[packageName] = currentAppPolicy.copy(freezeDurationMinutes = coerced)
            current.copy(config = current.config.copy(appPolicies = currentPolicies))
        }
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
                    _uiState.update { it.copy(isLoading = false, isSaved = success) }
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
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                isSaved = true,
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
