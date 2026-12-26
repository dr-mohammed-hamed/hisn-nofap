package com.drmohammed.antiporn.wordshield.ui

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
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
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

sealed class WordShieldSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false
    ) : WordShieldSettingsEvent()

    data object SaveFailed : WordShieldSettingsEvent()
}

data class WordShieldSettingsUiState(
    val config: WordShieldConfig = WordShieldConfig(),
    val availableFortresses: List<FortressProfile> = listOf(FortressProfile.defaultEmergency()),
    val areWordsVisible: Boolean = true,
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val isAccessibilityActive: Boolean = false,
    val isServiceBoundNow: Boolean = false,
    val isEnabledInSystemSettings: Boolean = false,
    val isStandbyHealthy: Boolean = false,
    val canWriteSecureSettings: Boolean = false,
    val runtimeStatus: ShieldRuntimeStatus = ShieldRuntimeStatus.OFF,
    val wardHasAccessibilityService: Boolean? = null,
    val wardCanWriteSecureSettings: Boolean? = null,
    val lastReconcileResult: AccessibilityReconcileResult? = null,
    val remoteDetectedBrowsers: Set<String> = emptySet(),
    val guardianLockedTargets: Map<String, String> = emptyMap(),
    val hasUnsavedChanges: Boolean = false
)

class WordShieldSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(WordShieldSettingsUiState())
    val uiState: StateFlow<WordShieldSettingsUiState> = _uiState.asStateFlow()
    private var engineStatusJob: Job? = null

    private val _events = Channel<WordShieldSettingsEvent>(Channel.BUFFERED)
    val events: Flow<WordShieldSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialConfig: WordShieldConfig? = null

    fun getInitialConfig(): WordShieldConfig? = initialConfig
    private var isInitialized = false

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
                    Timber.tag(TAG).w("Failed parsing policyJson for WordShield; falling back to local")
                }
            }
        } else {
            null
        }
        val policy = cachedPolicy ?: parsedJsonPolicy ?: if (isRemote) {
            Timber.tag(TAG).e("Missing remote policy handoff for wardId=%s; refusing local policy fallback", wardId)
            _uiState.update { it.copy(isRemote = true, wardId = wardId) }
            _events.trySend(WordShieldSettingsEvent.SaveFailed)
            return
        } else {
            policyRepository.getCurrentPolicy()
        }

        initialPolicy = policy
        val fortresses = policy.fortressesConfig.getAllOrdered()
        val normalizedConfig = policy.wordShieldConfig.normalized()
        initialConfig = normalizedConfig

        _uiState.update {
            it.copy(
                config = normalizedConfig,
                availableFortresses = fortresses,
                isRemote = isRemote,
                wardId = wardId,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings,
                guardianLockedTargets = policy.guardianLockedTargets,
                hasUnsavedChanges = false
            )
        }

        if (isRemote && !wardId.isNullOrBlank()) {
            loadRemoteDetectedBrowsers(wardId)
        } else if (!isRemote) {
            refreshEngineStatus()
        }
    }

    private fun loadRemoteDetectedBrowsers(wardId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val firestore = FirebaseFirestore.getInstance()
                val doc = try {
                    firestore.collection("inventories").document(wardId).get().await()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Network fetch failed for ward inventory (%s), trying cache", wardId)
                    try {
                        firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
                    } catch (cacheEx: Exception) {
                        if (cacheEx is CancellationException) throw cacheEx
                        Timber.tag(TAG).w(cacheEx, "Cache fetch failed for ward inventory (%s)", wardId)
                        null
                    }
                }
                val rawApps = (doc?.get("apps") as? List<*>) ?: emptyList<Any?>()
                val parsedApps = rawApps.mapNotNull { raw ->
                    @Suppress("UNCHECKED_CAST")
                    (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) }
                }.filter { it.packageName.isNotBlank() }
                val browsers = WordShieldScopeResolver.detectBrowsersFromInventory(parsedApps)
                _uiState.update { it.copy(remoteDetectedBrowsers = browsers) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed loading remote inventory browsers for wardId=%s", wardId)
            }
        }
    }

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
                val hasRules = current.config.blockedWords.any { it.isNotBlank() }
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
        config: WordShieldConfig,
        guardianLocks: Map<String, String> = _uiState.value.guardianLockedTargets
    ): Boolean {
        val baseline = initialConfig ?: return false
        val configDirty = config.normalized() != baseline.normalized()
        val locksDirty = _uiState.value.isRemote &&
            guardianLocks != initialPolicy?.guardianLockedTargets.orEmpty()
        return configDirty || locksDirty
    }

    fun setMasterEnabled(enabled: Boolean) {
        _uiState.update {
            val next = it.config.copy(isEnabled = enabled)
            it.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, it.guardianLockedTargets))
        }
    }

    fun addWords(rawInput: String) {
        if (rawInput.isBlank()) return
        val parsed = rawInput.split('\n', '\r', ',', '،').map { it.trim() }.filter { it.isNotEmpty() }
        if (parsed.isEmpty()) return
        _uiState.update { current ->
            val next = current.config.copy(blockedWords = current.config.blockedWords + parsed).normalized()
            current.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, current.guardianLockedTargets))
        }
    }

    fun removeWord(word: String) {
        _uiState.update { current ->
            val next = current.config.copy(blockedWords = current.config.blockedWords.filterNot { it == word })
            current.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, current.guardianLockedTargets))
        }
    }

    fun toggleWordsVisibility() {
        _uiState.update { it.copy(areWordsVisible = !it.areWordsVisible) }
    }

    fun setReaction(reaction: WordShieldReaction) {
        _uiState.update {
            val next = it.config.copy(reaction = reaction)
            it.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, it.guardianLockedTargets))
        }
    }

    fun setFreezeDurationMinutes(minutes: Int) {
        val coerced = minutes.coerceIn(WordShieldConfig.MIN_FREEZE_MINUTES, WordShieldConfig.MAX_FREEZE_MINUTES)
        _uiState.update {
            val next = it.config.copy(freezeDurationMinutes = coerced)
            it.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, it.guardianLockedTargets))
        }
    }

    fun setTargetFortressId(fortressId: String?) {
        val clean = fortressId?.trim()?.takeIf { it.isNotEmpty() }
        _uiState.update {
            val next = it.config.copy(targetFortressId = clean)
            it.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, it.guardianLockedTargets))
        }
    }

    fun setScopeMode(mode: WordShieldScopeMode) {
        _uiState.update {
            val next = it.config.copy(scopeMode = mode)
            it.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, it.guardianLockedTargets))
        }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            val nextLocks = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            current.copy(
                guardianLockedTargets = nextLocks,
                hasUnsavedChanges = computeHasUnsavedChanges(current.config, nextLocks)
            )
        }
    }

    fun updateSelectedApps(
        finalSelected: Set<String>,
        visiblePackages: Set<String>? = null,
        resolvedRemoteBrowsers: Set<String>? = null
    ) {
        _uiState.update { current ->
            val effectiveBrowsers = if (current.isRemote) resolvedRemoteBrowsers ?: current.remoteDetectedBrowsers else emptySet()
            val resolvedDefaults = if (current.isRemote) {
                WordShieldScopeResolver.getRemoteDefaultSmartPackages(effectiveBrowsers)
            } else {
                WordShieldScopeResolver.getDefaultSmartPackages(getApplication())
            }
            val visiblePool = visiblePackages
                ?: (resolvedDefaults + finalSelected + current.config.targetPackages + current.config.excludedPackages)
            val updatedConfig = WordShieldScopeResolver.computeUpdatedScopeConfig(
                current = current.config,
                selectedVisible = finalSelected,
                visiblePool = visiblePool,
                resolvedDefaults = resolvedDefaults
            )
            current.copy(
                config = updatedConfig,
                remoteDetectedBrowsers = if (current.isRemote && resolvedRemoteBrowsers != null) resolvedRemoteBrowsers else current.remoteDetectedBrowsers,
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets)
            )
        }
    }

    fun getEffectiveSelectedPackages(): Set<String> {
        val state = _uiState.value
        return if (state.isRemote) {
            WordShieldScopeResolver.getEffectiveSelectedPackagesForRemote(
                config = state.config,
                remoteBrowsers = state.remoteDetectedBrowsers
            )
        } else {
            WordShieldScopeResolver.getEffectiveSelectedPackages(getApplication(), state.config)
        }
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialConfig ?: return false
        val current = _uiState.value.config.normalized()
        val hasRuleChanges = current.copy(isEnabled = initial.isEnabled) != initial
        val hasEffectiveRules = current.blockedWords.any { it.isNotBlank() }
        return ShieldSaveActivationGuard.shouldPromptMasterActivation(
            wasEnabledInitially = initial.isEnabled,
            isEnabledNow = current.isEnabled,
            hasRuleChanges = hasRuleChanges,
            hasEffectiveRules = hasEffectiveRules
        )
    }

    fun saveSettings(onComplete: ((Boolean, DevicePolicyBundle?, AccessibilityReconcileResult?) -> Unit)? = null) {
        if (_uiState.value.isLoading) {
            onComplete?.invoke(false, null, null)
            return
        }
        val state = _uiState.value
        val normalizedConfig = state.config.normalized()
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
                                    wordShieldConfig = normalizedConfig,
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
                            Timber.tag(TAG).e("Cannot push remote WordShield policy: wardId is null or blank")
                            null
                        }
                        remoteResult to base.copy(wordShieldConfig = normalizedConfig)
                    }
                    val success = pushed != null
                    val effectiveUpdated = pushed ?: fallbackUpdated
                    if (success) {
                        initialPolicy = pushed
                        initialConfig = normalizedConfig
                    }
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isSaved = success,
                            hasUnsavedChanges = if (success) false else it.hasUnsavedChanges
                        )
                    }
                    if (success) {
                        _events.send(
                            WordShieldSettingsEvent.SaveSucceeded(
                                updatedPolicy = effectiveUpdated,
                                reconcileResult = null,
                                isRemote = true,
                                savedWhileDisabled = !normalizedConfig.isEnabled
                            )
                        )
                    } else {
                        _events.send(WordShieldSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, effectiveUpdated, null)
                } else {
                    val resultTriple = withContext(Dispatchers.IO + NonCancellable) {
                        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
                            .isEffectivelyProtectedByAccessibility(app)

                        val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(wordShieldConfig = normalizedConfig)
                        }
                        val success = savedPolicy != null
                        val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy()
                            .copy(wordShieldConfig = normalizedConfig)
                        var reconcileResult: AccessibilityReconcileResult? = null
                        if (success) {
                            WordShieldAccessibilityModule.getInstance().onPolicyUpdated(updatedPolicy)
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
                        initialConfig = normalizedConfig
                        refreshEngineStatus()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                isSaved = true,
                                hasUnsavedChanges = false,
                                lastReconcileResult = reconcileResult
                            )
                        }
                        _events.send(
                            WordShieldSettingsEvent.SaveSucceeded(
                                updatedPolicy = updatedPolicy,
                                reconcileResult = reconcileResult,
                                isRemote = false,
                                savedWhileDisabled = !normalizedConfig.isEnabled
                            )
                        )
                    } else {
                        val failedMsg = app.getString(R.string.word_shield_save_failed_toast)
                        _uiState.update { it.copy(isLoading = false, errorMessage = failedMsg) }
                        _events.send(WordShieldSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, updatedPolicy, reconcileResult)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving WordShield settings")
                _uiState.update { it.copy(isLoading = false, errorMessage = e.message) }
                _events.send(WordShieldSettingsEvent.SaveFailed)
                onComplete?.invoke(false, null, null)
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_WordShieldVM"
    }
}
