package com.drmohammed.antiporn.hiddenbrowser.ui

import android.app.Application
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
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
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber

sealed class HiddenBrowserShieldSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false
    ) : HiddenBrowserShieldSettingsEvent()

    data object SaveFailed : HiddenBrowserShieldSettingsEvent()
    data object RemoteLoadFailed : HiddenBrowserShieldSettingsEvent()
}

data class HiddenBrowserShieldUiState(
    val config: HiddenBrowserShieldConfig = HiddenBrowserShieldConfig(),
    val availableFortresses: List<FortressProfile> = emptyList(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val isServiceBoundNow: Boolean = false,
    val isEnabledInSystemSettings: Boolean = false,
    val isStandbyHealthy: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val runtimeStatus: ShieldRuntimeStatus = ShieldRuntimeStatus.OFF,
    val wardHasAccessibilityService: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val appDisplayInfo: Map<String, String> = emptyMap(),
    val guardianLockedTargets: Map<String, String> = emptyMap(),
    val invalidCustomFreezeInput: String? = null
)

/**
 * ViewModel for Hidden Browser Shield settings (local Self-Control and remote Guardian Control).
 */
class HiddenBrowserShieldSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository,
    private val hiddenBrowserModule: HiddenBrowserShieldAccessibilityModule
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(HiddenBrowserShieldUiState())
    val uiState: StateFlow<HiddenBrowserShieldUiState> = _uiState.asStateFlow()

    private val _events = Channel<HiddenBrowserShieldSettingsEvent>(Channel.BUFFERED)
    val events: Flow<HiddenBrowserShieldSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialConfig: HiddenBrowserShieldConfig? = null

    fun getInitialConfig(): HiddenBrowserShieldConfig? = initialConfig

    fun hasUnsavedChanges(): Boolean {
        val baseConfig = initialConfig ?: return false
        val state = _uiState.value
        val configChanged = state.config.normalized() != baseConfig.normalized()
        val hasInvalidCustomFreeze = state.config.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE &&
            state.invalidCustomFreezeInput != null
        val locksChanged = state.isRemote &&
            state.guardianLockedTargets != (initialPolicy?.guardianLockedTargets ?: emptyMap<String, String>())
        return configChanged || hasInvalidCustomFreeze || locksChanged
    }
    private var isInitialized = false
    private var engineStatusJob: Job? = null

    fun initialize(
        isRemote: Boolean,
        wardId: String?,
        handoffToken: String? = null,
        policyJson: String? = null
    ) {
        if (isInitialized) {
            if (!isRemote) refreshEngineStatus()
            return
        }
        isInitialized = true

        val cachedPolicy = RemotePolicyHandoffCache.get(handoffToken)
        val parsedJsonPolicy = if (cachedPolicy == null && !policyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(policyJson).also {
                if (it == null) {
                    Timber.tag(TAG).w("Failed parsing policyJson for HiddenBrowserShield")
                }
            }
        } else {
            null
        }

        val policy = cachedPolicy ?: parsedJsonPolicy ?: if (isRemote) {
            Timber.tag(TAG).e("Missing remote policy handoff for wardId=%s; refusing local fallback", wardId)
            _uiState.update { it.copy(isRemote = true, wardId = wardId) }
            _events.trySend(HiddenBrowserShieldSettingsEvent.RemoteLoadFailed)
            return
        } else {
            policyRepository.getCurrentPolicy()
        }

        initialPolicy = policy
        val fortresses = policy.fortressesConfig.getAllOrdered()
        val normalizedConfig = policy.hiddenBrowserShieldConfig.normalized()
        initialConfig = normalizedConfig

        _uiState.update {
            it.copy(
                config = normalizedConfig,
                availableFortresses = fortresses,
                isRemote = isRemote,
                wardId = wardId,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings,
                guardianLockedTargets = policy.guardianLockedTargets
            )
        }

        if (!isRemote) {
            refreshEngineStatus()
            viewModelScope.launch {
                policyRepository.currentPolicyFlow.collect { latestPolicy ->
                    val latestFortresses = latestPolicy.fortressesConfig.getAllOrdered()
                    _uiState.update { state ->
                        if (state.isRemote) state
                        else state.copy(availableFortresses = latestFortresses)
                    }
                }
            }
        }
        resolveAppDisplayNames(normalizedConfig.appRules.keys)
    }

    fun refreshEngineStatus() {
        if (_uiState.value.isRemote) return
        val app = getApplication<Application>()
        engineStatusJob?.cancel()
        engineStatusJob = viewModelScope.launch(Dispatchers.IO) {
            val isBound = HisnAccessibilityService.instance != null
            val isEnabledInSettings = AccessibilitySelfActivator.isServiceEnabledInSettings(app)
            val isStandby = OnDemandA11yController.isStandbyHealthy(app)
            val isA11yActive = isBound || isEnabledInSettings || isStandby
            val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(app)
            _uiState.update { state ->
                if (state.isRemote) {
                    state
                } else {
                    val status = resolveAccessibilityShieldStatus(
                        isEnabledInPolicy = state.config.isEnabled,
                        hasRules = state.config.appRules.isNotEmpty(),
                        isServiceBoundNow = isBound,
                        isEnabledInSystemSettings = isEnabledInSettings,
                        isStandbyHealthy = isStandby,
                        canWriteSecureSettings = canWriteSecure
                    )
                    state.copy(
                        isAccessibilityActive = isA11yActive,
                        isServiceBoundNow = isBound,
                        isEnabledInSystemSettings = isEnabledInSettings,
                        isStandbyHealthy = isStandby,
                        canWriteSecureSettings = canWriteSecure,
                        runtimeStatus = status
                    )
                }
            }
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        _uiState.update { it.copy(config = it.config.copy(isEnabled = enabled)) }
    }

    fun applyPickedPackages(selectedPackages: Set<String>) {
        _uiState.update { current ->
            val existingRules = current.config.appRules
            val updatedRules = LinkedHashMap<String, HiddenBrowserBlockMode>(selectedPackages.size)
            for (pkg in selectedPackages) {
                val trimmed = pkg.trim()
                if (trimmed.isNotEmpty()) {
                    updatedRules[trimmed] = existingRules[trimmed] ?: HiddenBrowserBlockMode.BOTH
                }
            }
            current.copy(config = current.config.copy(appRules = updatedRules))
        }
        resolveAppDisplayNames(selectedPackages)
    }

    fun setAppBlockMode(packageName: String, mode: HiddenBrowserBlockMode) {
        _uiState.update { current ->
            if (!current.config.appRules.containsKey(packageName)) return@update current
            val updatedRules = LinkedHashMap(current.config.appRules)
            updatedRules[packageName] = mode
            current.copy(config = current.config.copy(appRules = updatedRules))
        }
    }

    fun removeApp(packageName: String) {
        _uiState.update { current ->
            if (!current.config.appRules.containsKey(packageName)) return@update current
            val updatedRules = LinkedHashMap(current.config.appRules)
            updatedRules.remove(packageName)
            current.copy(config = current.config.copy(appRules = updatedRules))
        }
    }

    fun setReaction(reaction: HiddenBrowserReaction) {
        _uiState.update {
            it.copy(
                config = it.config.copy(reaction = reaction),
                invalidCustomFreezeInput = if (reaction == HiddenBrowserReaction.EXIT_AND_FREEZE) {
                    it.invalidCustomFreezeInput
                } else {
                    null
                }
            )
        }
    }

    fun setFreezeDurationMinutes(minutes: Int) {
        val coerced = minutes.coerceIn(HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES, HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES)
        _uiState.update {
            it.copy(
                config = it.config.copy(freezeDurationMinutes = coerced),
                invalidCustomFreezeInput = null
            )
        }
    }

    fun onCustomFreezeInputChanged(rawText: String): Boolean {
        val trimmed = rawText.trim()
        val parsed = trimmed.toIntOrNull()
        return if (parsed != null &&
            parsed in HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
        ) {
            setFreezeDurationMinutes(parsed)
            true
        } else {
            _uiState.update { it.copy(invalidCustomFreezeInput = rawText) }
            false
        }
    }

    fun setTargetFortressId(fortressId: String?) {
        val clean = fortressId?.trim()?.takeIf { it.isNotEmpty() }
        _uiState.update { it.copy(config = it.config.copy(targetFortressId = clean)) }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            current.copy(
                guardianLockedTargets = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            )
        }
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialConfig ?: return false
        val current = _uiState.value.config.normalized()
        val hasRuleChanges = current.copy(isEnabled = initial.isEnabled) != initial
        val hasEffectiveRules = current.appRules.isNotEmpty()
        return ShieldSaveActivationGuard.shouldPromptMasterActivation(
            wasEnabledInitially = initial.isEnabled,
            isEnabledNow = current.isEnabled,
            hasRuleChanges = hasRuleChanges,
            hasEffectiveRules = hasEffectiveRules
        )
    }

    fun saveSettings() {
        if (_uiState.value.isLoading) return
        val state = _uiState.value
        val normalizedConfig = state.config.normalized()
        _uiState.update { it.copy(isLoading = true) }

        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                if (state.isRemote) {
                    saveRemotePolicy(app, state, normalizedConfig)
                } else {
                    saveLocalPolicy(app, normalizedConfig)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving HiddenBrowserShield settings")
                _uiState.update { it.copy(isLoading = false) }
                _events.send(HiddenBrowserShieldSettingsEvent.SaveFailed)
            }
        }
    }

    private suspend fun saveRemotePolicy(
        app: Application,
        state: HiddenBrowserShieldUiState,
        normalizedConfig: HiddenBrowserShieldConfig
    ) {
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
                        hiddenBrowserShieldConfig = normalizedConfig,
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
                Timber.tag(TAG).e("Cannot push remote HiddenBrowserShield policy: wardId is null or blank")
                null
            }
            remoteResult to base.copy(hiddenBrowserShieldConfig = normalizedConfig)
        }

        val success = pushed != null
        val effectiveUpdated = pushed ?: fallbackUpdated
        _uiState.update {
            it.copy(
                isLoading = false,
                invalidCustomFreezeInput = if (success) null else it.invalidCustomFreezeInput
            )
        }
        if (success) {
            _events.send(HiddenBrowserShieldSettingsEvent.SaveSucceeded(effectiveUpdated, null, true, !normalizedConfig.isEnabled))
        } else {
            _events.send(HiddenBrowserShieldSettingsEvent.SaveFailed)
        }
    }

    private suspend fun saveLocalPolicy(
        app: Application,
        normalizedConfig: HiddenBrowserShieldConfig
    ) {
        val resultTriple = withContext(Dispatchers.IO + NonCancellable) {
            val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
                .isEffectivelyProtectedByAccessibility(app)
            val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                latest.copy(hiddenBrowserShieldConfig = normalizedConfig)
            }
            val success = savedPolicy != null
            val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy()
                .copy(hiddenBrowserShieldConfig = normalizedConfig)
            var reconcileResult: AccessibilityReconcileResult? = null
            if (success) {
                AccessibilityModuleRegistry.notifyPolicyUpdated(updatedPolicy)
                if (AccessibilityPolicyCoordinator.isAccessibilityRequired(updatedPolicy)) {
                    OnDemandA11yController.clearStandbyState(app)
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
            initialConfig = normalizedConfig
            refreshEngineStatus()
            _uiState.update { it.copy(isLoading = false, invalidCustomFreezeInput = null) }
            _events.send(
                HiddenBrowserShieldSettingsEvent.SaveSucceeded(
                    updatedPolicy,
                    reconcileResult,
                    isRemote = false,
                    savedWhileDisabled = !normalizedConfig.isEnabled
                )
            )
        } else {
            _uiState.update { it.copy(isLoading = false) }
            _events.send(HiddenBrowserShieldSettingsEvent.SaveFailed)
        }
    }

    private fun resolveAppDisplayNames(packages: Set<String>) {
        if (packages.isEmpty()) return
        val existing = _uiState.value.appDisplayInfo
        val missing = packages.filter { it.isNotBlank() && !existing.containsKey(it) }
        if (missing.isEmpty()) return

        val isRemote = _uiState.value.isRemote
        val wardId = _uiState.value.wardId
        val app = getApplication<Application>()

        viewModelScope.launch(Dispatchers.IO) {
            val resolved = if (isRemote && !wardId.isNullOrBlank()) {
                resolveRemoteAppNames(wardId, missing)
            } else {
                resolveLocalAppNames(app.packageManager, missing)
            }
            if (resolved.isNotEmpty()) {
                _uiState.update { current ->
                    current.copy(appDisplayInfo = current.appDisplayInfo + resolved)
                }
            }
        }
    }

    private fun resolveLocalAppNames(pm: PackageManager, packages: List<String>): Map<String, String> {
        val result = HashMap<String, String>(packages.size)
        for (pkg in packages) {
            val label = try {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() } ?: pkg
            } catch (_: PackageManager.NameNotFoundException) {
                pkg
            }
            result[pkg] = label
        }
        return result
    }

    private suspend fun resolveRemoteAppNames(wardId: String, packages: List<String>): Map<String, String> {
        val result = HashMap<String, String>(packages.size)
        try {
            val firestore = FirebaseFirestore.getInstance()
            val doc = try {
                firestore.collection("inventories").document(wardId).get().await()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed fetching remote inventory from server for wardId=%s; trying cache", wardId)
                try {
                    firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
                } catch (cacheEx: Exception) {
                    if (cacheEx is CancellationException) throw cacheEx
                    Timber.tag(TAG).w(cacheEx, "Failed fetching remote inventory from cache for wardId=%s", wardId)
                    null
                }
            }
            val rawApps = (doc?.get("apps") as? List<*>) ?: emptyList<Any?>()
            val targetSet = packages.toSet()
            for (raw in rawApps) {
                @Suppress("UNCHECKED_CAST")
                val dto = (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) } ?: continue
                if (dto.packageName in targetSet && dto.appName.isNotBlank()) {
                    result[dto.packageName] = dto.appName
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed resolving remote app names for wardId=%s", wardId)
        }
        for (pkg in packages) {
            result.putIfAbsent(pkg, pkg)
        }
        return result
    }

    companion object {
        private const val TAG = "AntiPorn_HiddenBrowserVM"
    }
}
