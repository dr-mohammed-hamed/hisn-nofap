package com.drmohammed.antiporn.wordshield.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

sealed class WordShieldSettingsEvent {
    data class SaveSucceeded(
        val updatedPolicy: DevicePolicyBundle?,
        val reconcileResult: AccessibilityReconcileResult?,
        val isRemote: Boolean,
        val savedWhileDisabled: Boolean = false,
        val savedConfig: WordShieldConfig? = null
    ) : WordShieldSettingsEvent()

    data object SaveFailed : WordShieldSettingsEvent()

    data object MissingRemoteHandoff : WordShieldSettingsEvent()

    data class LegacyWordsPruned(val count: Int) : WordShieldSettingsEvent()
}

data class WordShieldAppPreview(
    val packageName: String,
    val appName: String
)

data class WordShieldSettingsUiState(
    val config: WordShieldConfig = WordShieldConfig(),
    val availableFortresses: List<FortressProfile> = listOf(FortressProfile.defaultEmergency()),
    val areWordsVisible: Boolean = false,
    val isWordsExpanded: Boolean = false,
    val isReactionExpanded: Boolean = false,
    val wordSearchQuery: String = "",
    val selectedAppPreviews: List<WordShieldAppPreview> = emptyList(),
    val hasPendingWordInput: Boolean = false,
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
    val hasUnsavedChanges: Boolean = false,
    val isMissingRemoteHandoff: Boolean = false
)

class WordShieldSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository
) : AndroidViewModel(application) {

    data class AddWordsResult(val addedCount: Int, val duplicateCount: Int, val rejectedCount: Int)

    private val _uiState = MutableStateFlow(WordShieldSettingsUiState())
    val uiState: StateFlow<WordShieldSettingsUiState> = _uiState.asStateFlow()
    private val _events = Channel<WordShieldSettingsEvent>(Channel.BUFFERED)
    val events: Flow<WordShieldSettingsEvent> = _events.receiveAsFlow()

    private var engineStatusJob: Job? = null
    private val previewJobLock = Any()
    private var scopePreviewJob: Job? = null
    private val previewGeneration = AtomicLong(0L)
    @Volatile private var remoteAppNames: Map<String, String> = emptyMap()
    private var initialPolicy: DevicePolicyBundle? = null
    private var initialConfig: WordShieldConfig? = null
    private var hasUnpersistedLegacyPruning: Boolean = false
    private var isInitialized = false

    fun getInitialConfig(): WordShieldConfig? = initialConfig

    fun initialize(isRemote: Boolean, wardId: String?, handoffToken: String? = null, policyJson: String? = null) {
        if (isInitialized) { if (!isRemote) refreshEngineStatus(); return }
        isInitialized = true
        val cachedPolicy = RemotePolicyHandoffCache.get(handoffToken)
        val parsedJsonPolicy = if (cachedPolicy == null && !policyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(policyJson).also {
                if (it == null) {
                    Timber.tag(TAG).w(
                        if (isRemote) "Failed parsing remote policyJson for WordShield; refusing local fallback"
                        else "Failed parsing policyJson for WordShield; falling back to local"
                    )
                }
            }
        } else null
        val policy = cachedPolicy ?: parsedJsonPolicy ?: if (isRemote) {
            Timber.tag(TAG).e("Missing remote policy handoff (hasWardId=%s); refusing local fallback", !wardId.isNullOrBlank())
            _uiState.update { it.copy(isRemote = true, wardId = wardId, isMissingRemoteHandoff = true) }
            _events.trySend(WordShieldSettingsEvent.MissingRemoteHandoff)
            return
        } else policyRepository.getCurrentPolicy()

        initialPolicy = policy
        val rawConfig = policy.wordShieldConfig
        val normalizedConfig = rawConfig.normalized()
        val prunedLegacyCount = rawConfig.blockedWords.count { !WordShieldConfig.isValidWord(it) }
        hasUnpersistedLegacyPruning = prunedLegacyCount > 0
        initialConfig = normalizedConfig
        _uiState.update {
            it.copy(
                config = normalizedConfig, availableFortresses = policy.fortressesConfig.getAllOrdered(),
                isRemote = isRemote, wardId = wardId,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardCanWriteSecureSettings = policy.wardCanWriteSecureSettings,
                guardianLockedTargets = policy.guardianLockedTargets,
                hasUnsavedChanges = hasUnpersistedLegacyPruning, isMissingRemoteHandoff = false
            )
        }
        if (prunedLegacyCount > 0) _events.trySend(WordShieldSettingsEvent.LegacyWordsPruned(prunedLegacyCount))
        refreshScopeAppPreviews(normalizedConfig, emptySet())
        if (isRemote && !wardId.isNullOrBlank()) loadRemoteDetectedBrowsers(wardId)
        else if (!isRemote) refreshEngineStatus()
    }

    private fun loadRemoteDetectedBrowsers(wardId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = WordShieldSettingsDataHelper.loadRemoteInventory(wardId) ?: return@launch
            remoteAppNames = loaded.appNames
            _uiState.update { it.copy(remoteDetectedBrowsers = loaded.detectedBrowsers) }
            refreshScopeAppPreviews(_uiState.value.config, loaded.detectedBrowsers)
        }
    }

    private fun refreshScopeAppPreviews(config: WordShieldConfig, remoteDetectedBrowsers: Set<String>) {
        val isRemote = _uiState.value.isRemote
        val app = getApplication<Application>()
        val generation = previewGeneration.incrementAndGet()
        synchronized(previewJobLock) {
            scopePreviewJob?.cancel()
            scopePreviewJob = viewModelScope.launch(Dispatchers.IO) {
                val previews = WordShieldSettingsDataHelper.resolveScopePreviews(
                    app, config, isRemote, remoteDetectedBrowsers, remoteAppNames
                )
                ensureActive()
                if (previewGeneration.get() == generation) {
                    _uiState.update { it.copy(selectedAppPreviews = previews) }
                }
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
                val hasRules = current.config.blockedWords.any { WordShieldConfig.isValidWord(it) }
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
        guardianLocks: Map<String, String>,
        isRemote: Boolean
    ): Boolean {
        val baseline = initialConfig ?: return false
        val configDirty = hasUnpersistedLegacyPruning || config.normalized() != baseline.normalized()
        val locksDirty = isRemote && guardianLocks != initialPolicy?.guardianLockedTargets.orEmpty()
        return configDirty || locksDirty
    }

    private fun updateConfig(transform: (WordShieldConfig) -> WordShieldConfig) {
        _uiState.update { current ->
            val next = transform(current.config)
            current.copy(config = next, hasUnsavedChanges = computeHasUnsavedChanges(next, current.guardianLockedTargets, current.isRemote))
        }
    }

    fun setMasterEnabled(enabled: Boolean) = updateConfig { it.copy(isEnabled = enabled) }
    fun setReaction(reaction: WordShieldReaction) = updateConfig { it.copy(reaction = reaction) }
    fun setFreezeDurationMinutes(minutes: Int) = updateConfig {
        it.copy(freezeDurationMinutes = minutes.coerceIn(WordShieldConfig.MIN_FREEZE_MINUTES, WordShieldConfig.MAX_FREEZE_MINUTES))
    }
    fun setTargetFortressId(fortressId: String?) = updateConfig {
        it.copy(targetFortressId = fortressId?.trim()?.takeIf { id -> id.isNotEmpty() })
    }

    fun addWords(rawInput: String): AddWordsResult {
        var result = AddWordsResult(0, 0, 0)
        _uiState.update { current ->
            val outcome = WordShieldSettingsDataHelper.applyQuickAdd(current.config, rawInput)
            result = outcome.result
            if (outcome.result.addedCount == 0) {
                current
            } else {
                current.copy(
                    config = outcome.updatedConfig,
                    hasUnsavedChanges = computeHasUnsavedChanges(outcome.updatedConfig, current.guardianLockedTargets, current.isRemote)
                )
            }
        }
        return result
    }

    fun removeWord(word: String) = updateConfig { config ->
        config.copy(blockedWords = config.blockedWords.filterNot { it == word })
    }

    fun restoreWord(word: String, index: Int) = updateConfig { config ->
        WordShieldSettingsDataHelper.restoreWord(config, word, index)
    }

    fun toggleWordsVisibility() = _uiState.update { it.copy(areWordsVisible = !it.areWordsVisible) }
    fun toggleWordsExpanded() = _uiState.update { it.copy(isWordsExpanded = !it.isWordsExpanded) }
    fun setWordsExpanded(expanded: Boolean) = _uiState.update { if (it.isWordsExpanded == expanded) it else it.copy(isWordsExpanded = expanded) }
    fun toggleReactionExpanded() = _uiState.update { it.copy(isReactionExpanded = !it.isReactionExpanded) }
    fun setReactionExpanded(expanded: Boolean) = _uiState.update { if (it.isReactionExpanded == expanded) it else it.copy(isReactionExpanded = expanded) }
    fun setWordSearchQuery(query: String) = _uiState.update { if (it.wordSearchQuery == query) it else it.copy(wordSearchQuery = query) }
    fun setHasPendingWordInput(hasPending: Boolean) = _uiState.update { if (it.hasPendingWordInput == hasPending) it else it.copy(hasPendingWordInput = hasPending) }

    fun setScopeMode(mode: WordShieldScopeMode) {
        var nextConfig: WordShieldConfig? = null
        var remoteBrowsers: Set<String> = emptySet()
        _uiState.update { current ->
            val modeChanged = current.config.scopeMode != mode
            val next = current.config.copy(scopeMode = mode)
            nextConfig = next
            remoteBrowsers = current.remoteDetectedBrowsers
            current.copy(
                config = next,
                selectedAppPreviews = if (modeChanged) emptyList() else current.selectedAppPreviews,
                hasUnsavedChanges = computeHasUnsavedChanges(next, current.guardianLockedTargets, current.isRemote)
            )
        }
        nextConfig?.let { refreshScopeAppPreviews(it, remoteBrowsers) }
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { current ->
            if (!current.isRemote) return@update current
            val nextLocks = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            current.copy(
                guardianLockedTargets = nextLocks,
                hasUnsavedChanges = computeHasUnsavedChanges(current.config, nextLocks, current.isRemote)
            )
        }
    }

    fun updateSelectedApps(
        finalSelected: Set<String>,
        visiblePackages: Set<String>? = null,
        resolvedRemoteBrowsers: Set<String>? = null
    ) {
        val snapshot = _uiState.value
        if (snapshot.isRemote) {
            val effectiveBrowsers = resolvedRemoteBrowsers ?: snapshot.remoteDetectedBrowsers
            val resolvedDefaults = WordShieldScopeResolver.getRemoteDefaultSmartPackages(effectiveBrowsers)
            applyUpdatedSelectedApps(finalSelected, visiblePackages, resolvedDefaults, resolvedRemoteBrowsers)
            return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val resolvedDefaults = withContext(Dispatchers.IO) {
                WordShieldScopeResolver.getDefaultSmartPackages(app)
            }
            applyUpdatedSelectedApps(finalSelected, visiblePackages, resolvedDefaults, null)
        }
    }

    private fun applyUpdatedSelectedApps(
        finalSelected: Set<String>,
        visiblePackages: Set<String>?,
        resolvedDefaults: Set<String>,
        resolvedRemoteBrowsers: Set<String>?
    ) {
        var nextConfig: WordShieldConfig? = null
        var nextBrowsers: Set<String> = emptySet()
        _uiState.update { current ->
            val visiblePool = visiblePackages
                ?: (resolvedDefaults + finalSelected + current.config.targetPackages + current.config.excludedPackages)
            val updatedConfig = WordShieldScopeResolver.computeUpdatedScopeConfig(current.config, finalSelected, visiblePool, resolvedDefaults)
            val browsers = if (current.isRemote && resolvedRemoteBrowsers != null) resolvedRemoteBrowsers else current.remoteDetectedBrowsers
            nextConfig = updatedConfig
            nextBrowsers = browsers
            current.copy(
                config = updatedConfig,
                remoteDetectedBrowsers = browsers,
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, current.isRemote)
            )
        }
        nextConfig?.let { refreshScopeAppPreviews(it, nextBrowsers) }
    }

    fun resolveEffectiveSelectedPackagesAsync(onResolved: (Set<String>) -> Unit) {
        val state = _uiState.value
        if (state.isRemote) {
            onResolved(WordShieldScopeResolver.getEffectiveSelectedPackagesForRemote(state.config, state.remoteDetectedBrowsers))
            return
        }
        val app = getApplication<Application>()
        val config = state.config
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                WordShieldScopeResolver.getEffectiveSelectedPackages(app, config)
            }
            onResolved(resolved)
        }
    }

    fun updateExcludedApps(
        selectedExcluded: Set<String>,
        visiblePackages: Set<String>? = null,
        resolvedRemoteBrowsers: Set<String>? = null
    ) {
        var nextConfig: WordShieldConfig? = null
        var nextBrowsers: Set<String> = emptySet()
        _uiState.update { current ->
            val pool = visiblePackages ?: (selectedExcluded + current.config.excludedPackages)
            val preservedExcluded = current.config.excludedPackages.filter { it !in pool }
            val updatedExcluded = (preservedExcluded + (selectedExcluded intersect pool)).distinct().sorted()
            val updatedConfig = current.config.copy(excludedPackages = updatedExcluded).normalized()
            val browsers = if (current.isRemote && resolvedRemoteBrowsers != null) resolvedRemoteBrowsers else current.remoteDetectedBrowsers
            nextConfig = updatedConfig
            nextBrowsers = browsers
            current.copy(
                config = updatedConfig,
                remoteDetectedBrowsers = browsers,
                hasUnsavedChanges = computeHasUnsavedChanges(updatedConfig, current.guardianLockedTargets, current.isRemote)
            )
        }
        nextConfig?.let { refreshScopeAppPreviews(it, nextBrowsers) }
    }

    fun getEffectiveSelectedPackages(): Set<String> {
        val state = _uiState.value
        return if (state.isRemote) {
            WordShieldScopeResolver.getEffectiveSelectedPackagesForRemote(state.config, state.remoteDetectedBrowsers)
        } else {
            WordShieldScopeResolver.getEffectiveSelectedPackages(getApplication(), state.config)
        }
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialConfig ?: return false
        val current = _uiState.value.config.normalized()
        return ShieldSaveActivationGuard.shouldPromptMasterActivation(
            wasEnabledInitially = initial.isEnabled,
            isEnabledNow = current.isEnabled,
            hasRuleChanges = current.copy(isEnabled = initial.isEnabled) != initial,
            hasEffectiveRules = current.blockedWords.any { WordShieldConfig.isValidWord(it) }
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
                    val base = initialPolicy ?: run {
                        _uiState.update { it.copy(isLoading = false, isMissingRemoteHandoff = true) }
                        _events.send(WordShieldSettingsEvent.MissingRemoteHandoff)
                        onComplete?.invoke(false, null, null)
                        return@launch
                    }
                    val baseDraftLocks = state.guardianLockedTargets
                    val (pushed, fallbackUpdated) = withContext(Dispatchers.IO + NonCancellable) {
                        WordShieldSettingsDataHelper.saveRemotePolicy(app, policyRepository, base, state.wardId, normalizedConfig, baseDraftLocks)
                    }
                    val success = pushed != null
                    val effectiveUpdated = pushed ?: fallbackUpdated
                    if (pushed != null) {
                        initialPolicy = pushed
                        initialConfig = normalizedConfig
                        hasUnpersistedLegacyPruning = false
                    }
                    _uiState.update {
                        val rebasedLocks = if (pushed != null) {
                            if (it.guardianLockedTargets == baseDraftLocks) {
                                pushed.guardianLockedTargets
                            } else {
                                PolicyMergeUtils.mergeMap(
                                    latest = pushed.guardianLockedTargets,
                                    base = baseDraftLocks,
                                    draft = it.guardianLockedTargets
                                )
                            }
                        } else {
                            it.guardianLockedTargets
                        }
                        val dirty = computeHasUnsavedChanges(it.config, rebasedLocks, it.isRemote)
                        it.copy(
                            isLoading = false,
                            isSaved = success,
                            guardianLockedTargets = rebasedLocks,
                            hasUnsavedChanges = if (success) dirty else it.hasUnsavedChanges
                        )
                    }
                    if (success) {
                        _events.send(WordShieldSettingsEvent.SaveSucceeded(effectiveUpdated, null, true, !normalizedConfig.isEnabled, normalizedConfig))
                    } else {
                        _events.send(WordShieldSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, effectiveUpdated, null)
                } else {
                    val (success, updatedPolicy, reconcileResult) = withContext(Dispatchers.IO + NonCancellable) {
                        WordShieldSettingsDataHelper.saveLocalPolicy(app, policyRepository, normalizedConfig)
                    }
                    if (success) {
                        initialPolicy = updatedPolicy
                        initialConfig = normalizedConfig
                        hasUnpersistedLegacyPruning = false
                        refreshEngineStatus()
                        _uiState.update {
                            val dirty = computeHasUnsavedChanges(it.config, it.guardianLockedTargets, it.isRemote)
                            it.copy(isLoading = false, isSaved = true, hasUnsavedChanges = dirty, lastReconcileResult = reconcileResult)
                        }
                        _events.send(WordShieldSettingsEvent.SaveSucceeded(updatedPolicy, reconcileResult, false, !normalizedConfig.isEnabled, normalizedConfig))
                    } else {
                        _uiState.update { it.copy(isLoading = false, errorMessage = app.getString(R.string.word_shield_save_failed_toast)) }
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
