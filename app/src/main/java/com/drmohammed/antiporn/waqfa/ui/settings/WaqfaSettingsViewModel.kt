package com.drmohammed.antiporn.waqfa.ui.settings

import android.app.Application
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveWaqfaRuntimeStatus
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.accountability.withGuardianLockMode
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStats
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore
import com.drmohammed.antiporn.waqfa.data.WaqfaRetreatStatsStore
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import java.util.Locale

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

data class WaqfaSelectedAppPreview(
    val packageName: String,
    val appName: String
)

data class WaqfaSettingsUiState(
    val config: WaqfaConfig = WaqfaConfig(),
    val isRemote: Boolean = false,
    val wardId: String? = null,
    val isLoading: Boolean = false,
    val isSaved: Boolean = false,
    val errorMessage: String? = null,
    val engineType: WaqfaEngineType = WaqfaEngineType.DORMANT,
    val hasUsageStatsPermission: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val runtimeStatus: ShieldRuntimeStatus = ShieldRuntimeStatus.OFF,
    val wardHasAccessibilityService: Boolean? = null,
    val wardHasUsageStats: Boolean? = null,
    val pendingUsageAccessPrompt: Boolean = false,
    val weeklyRetreatCount: Int = 0,
    val dhikrStats: WaqfaDhikrStats = WaqfaDhikrStats(),
    val selectedAppPreviews: List<WaqfaSelectedAppPreview> = emptyList(),
    val hasUnsavedChanges: Boolean = false,
    val needsLegacyInstantModeMigration: Boolean = false,
    val guardianLockedTargets: Map<String, String> = emptyMap()
)

class WaqfaSettingsViewModel(
    application: Application,
    private val policyRepository: PolicyRepository = PolicyRepository.getInstance(application),
    private val sessionManager: WaqfaSessionManager = WaqfaSessionManager.getInstance(application),
    private val retreatStatsStore: WaqfaRetreatStatsStore? = WaqfaRetreatStatsStore(application),
    private val dhikrStatsStore: WaqfaDhikrStatsStore? = WaqfaDhikrStatsStore(application)
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(WaqfaSettingsUiState())
    val uiState: StateFlow<WaqfaSettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<WaqfaSettingsEvent>(Channel.BUFFERED)
    val events: Flow<WaqfaSettingsEvent> = _events.receiveAsFlow()

    private var initialPolicy: DevicePolicyBundle? = null
    private var initialConfig: WaqfaConfig? = null

    fun getInitialConfig(): WaqfaConfig? = initialConfig
    private var isInitialized = false
    private var appPreviewsJob: Job? = null
    private var appPreviewsGeneration: Long = 0L
    private var weeklyRetreatJob: Job? = null
    private var dhikrStatsJob: Job? = null
    private var dhikrStatsGeneration: Long = 0L
    private var dhikrStatsObserverJob: Job? = null
    private var engineStatusJob: Job? = null

    @VisibleForTesting
    internal var appLabelsLoaderOverride: ((Set<String>) -> List<WaqfaSelectedAppPreview>)? = null

    @VisibleForTesting
    internal var engineStatusOverride: (() -> Pair<Boolean, Boolean>)? = null

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    fun initialize(
        isRemote: Boolean,
        wardId: String?,
        policyJson: String?,
        preResolvedPolicy: DevicePolicyBundle? = null
    ) {
        if (isInitialized) {
            refreshEngineStatus()
            return
        }
        isInitialized = true
        val parsedJsonPolicy = preResolvedPolicy ?: if (!policyJson.isNullOrBlank()) {
            DevicePolicyBundle.fromJsonOrNull(policyJson).also {
                if (it == null) {
                    Timber.tag(TAG).w("Failed parsing remote policyJson for Waqfa")
                }
            }
        } else {
            null
        }

        if (isRemote && wardId.isNullOrBlank()) {
            Timber.tag(TAG).e("Missing wardId for remote Waqfa settings; refusing initialization")
            _uiState.update { it.copy(isRemote = true, wardId = wardId) }
            _events.trySend(WaqfaSettingsEvent.RemoteLoadFailed)
            return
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
        val needsMigration = policy.waqfaConfig.useInstantAccessibilityMode

        _uiState.update {
            it.copy(
                config = policy.waqfaConfig,
                isRemote = isRemote,
                wardId = wardId,
                wardHasAccessibilityService = policy.wardHasAccessibilityService,
                wardHasUsageStats = policy.wardHasUsageStats,
                needsLegacyInstantModeMigration = needsMigration,
                guardianLockedTargets = policy.guardianLockedTargets,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    current = policy.waqfaConfig,
                    initial = initialConfig,
                    guardianLocks = policy.guardianLockedTargets
                )
            )
        }

        refreshEngineStatus()
        loadSelectedAppPreviews(policy.waqfaConfig.targetPackages, isRemote, wardId)
        if (!isRemote) {
            refreshLocalStats()
        }
    }

    /**
     * Refreshes local-only retreat and dhikr stats when viewing local Waqfa settings.
     */
    fun refreshLocalStats() {
        if (_uiState.value.isRemote) return
        if (retreatStatsStore != null) {
            loadWeeklyRetreatCount()
        }
        if (dhikrStatsStore != null) {
            loadDhikrStats()
        }
    }

    private fun loadDhikrStats() {
        val store = dhikrStatsStore ?: return
        if (dhikrStatsObserverJob == null && !_uiState.value.isRemote) {
            dhikrStatsObserverJob = activeScope.launch {
                store.statsUpdated.collect {
                    if (!_uiState.value.isRemote) {
                        loadDhikrStats()
                    }
                }
            }
        }
        val gen = ++dhikrStatsGeneration
        dhikrStatsJob?.cancel()
        dhikrStatsJob = activeScope.launch(Dispatchers.IO) {
            val stats = try {
                store.getStats()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed loading dhikr stats for settings")
                return@launch
            }
            if (gen != dhikrStatsGeneration) return@launch
            _uiState.update { state ->
                if (state.isRemote || gen != dhikrStatsGeneration) state else state.copy(dhikrStats = stats)
            }
        }
    }

    private fun loadWeeklyRetreatCount() {
        val store = retreatStatsStore ?: return
        weeklyRetreatJob?.cancel()
        weeklyRetreatJob = activeScope.launch(Dispatchers.IO) {
            val count = try {
                store.getWeeklyRetreatCount()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed loading weekly retreat count for settings")
                0
            }
            _uiState.update { state ->
                if (state.isRemote) state else state.copy(weeklyRetreatCount = count)
            }
        }
    }

    private fun loadSelectedAppPreviews(packages: Set<String>, isRemote: Boolean, wardId: String?) {
        val gen = ++appPreviewsGeneration
        appPreviewsJob?.cancel()
        if (packages.isEmpty()) {
            _uiState.update { it.copy(selectedAppPreviews = emptyList()) }
            return
        }
        val override = appLabelsLoaderOverride
        appPreviewsJob = activeScope.launch(Dispatchers.IO) {
            val previews = try {
                when {
                    override != null -> override(packages)
                    !isRemote -> resolveLocalAppPreviews(packages)
                    else -> resolveRemoteAppPreviews(packages, wardId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed loading selected app previews for Waqfa settings")
                packages.map { WaqfaSelectedAppPreview(packageName = it, appName = it) }
                    .sortedBy { it.appName.lowercase(Locale.ROOT) }
            }
            _uiState.update { state ->
                if (appPreviewsGeneration == gen &&
                    state.config.targetPackages == packages &&
                    state.isRemote == isRemote &&
                    state.wardId == wardId
                ) {
                    state.copy(selectedAppPreviews = previews)
                } else {
                    state
                }
            }
        }
    }

    private fun resolveLocalAppPreviews(packages: Set<String>): List<WaqfaSelectedAppPreview> {
        val pm = getApplication<Application>().packageManager
        return packages.map { pkg ->
            val label = try {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                ""
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed resolving app label for %s", pkg)
                ""
            }
            WaqfaSelectedAppPreview(
                packageName = pkg,
                appName = label.ifBlank { pkg }
            )
        }.sortedBy { it.appName.lowercase(Locale.ROOT) }
    }

    private suspend fun resolveRemoteAppPreviews(
        packages: Set<String>,
        wardId: String?
    ): List<WaqfaSelectedAppPreview> {
        if (wardId.isNullOrBlank()) {
            return packages.map { WaqfaSelectedAppPreview(packageName = it, appName = it) }
                .sortedBy { it.appName.lowercase(Locale.ROOT) }
        }
        val firestore = FirebaseFirestore.getInstance()
        var inventoryDoc: DocumentSnapshot? = null
        try {
            inventoryDoc = firestore.collection("inventories").document(wardId).get().await()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                Timber.tag(TAG).w(e, "Permission denied reading remote inventory for Waqfa previews")
            } else {
                Timber.tag(TAG).w(e, "Failed fetching remote inventory from server, falling back to cache")
                try {
                    inventoryDoc = firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
                } catch (cacheEx: Exception) {
                    if (cacheEx is CancellationException) throw cacheEx
                    Timber.tag(TAG).w(cacheEx, "Failed fetching inventory from cache")
                }
            }
        }

        val rawApps = (inventoryDoc?.get("apps") as? List<*>) ?: emptyList<Any?>()
        val nameMap = mutableMapOf<String, String>()
        for (raw in rawApps) {
            val rawMap = raw as? Map<*, *> ?: continue
            val stringKeyMap = rawMap.entries
                .mapNotNull { (k, v) -> (k as? String)?.let { it to v } }
                .toMap()
            val dto = InstalledAppDto.fromMap(stringKeyMap)
            if (dto.packageName.isNotBlank() && dto.appName.isNotBlank()) {
                nameMap[dto.packageName] = dto.appName
            }
        }

        return packages.map { pkg ->
            WaqfaSelectedAppPreview(
                packageName = pkg,
                appName = nameMap[pkg].takeUnless { it.isNullOrBlank() } ?: pkg
            )
        }.sortedBy { it.appName.lowercase(Locale.ROOT) }
    }

    private fun computeHasUnsavedChanges(
        current: WaqfaConfig,
        initial: WaqfaConfig?,
        guardianLocks: Map<String, String> = _uiState.value.guardianLockedTargets
    ): Boolean {
        val locksChanged = _uiState.value.isRemote &&
            guardianLocks != initialPolicy?.guardianLockedTargets.orEmpty()
        return locksChanged || (initial != null &&
            current.copy(useInstantAccessibilityMode = false) != initial.copy(useInstantAccessibilityMode = false))
    }

    fun setGuardianTargetLockMode(targetId: String, mode: GuardianTargetLockMode?) {
        _uiState.update { state ->
            if (!state.isRemote) return@update state
            val updatedLocks = state.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            state.copy(
                guardianLockedTargets = updatedLocks,
                hasUnsavedChanges = computeHasUnsavedChanges(state.config, initialConfig, updatedLocks)
            )
        }
    }

    private fun updateConfig(transform: (WaqfaConfig) -> WaqfaConfig) {
        _uiState.update { state ->
            val updated = transform(state.config)
            state.copy(
                config = updated,
                hasUnsavedChanges = computeHasUnsavedChanges(
                    current = updated,
                    initial = initialConfig
                )
            )
        }
    }

    fun buildPreviewConfigJson(): String =
        _uiState.value.config.copy(
            targetPackages = emptySet(),
            useInstantAccessibilityMode = false
        ).toJson().toString()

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
        val override = engineStatusOverride
        if (override != null) {
            val pair = override()
            applyLocalEngineStatus(WaqfaLocalStatusTuple(pair.first, pair.second, pair.first, false))
            return
        }

        engineStatusJob?.cancel()
        engineStatusJob = activeScope.launch(Dispatchers.IO) {
            val bound = HisnAccessibilityService.instance != null ||
                ForegroundAppEventBus.getInstance(app).isAccessibilityActive.value
            val ready = AccessibilitySelfActivator.isServiceEnabledInSettings(app) ||
                OnDemandA11yController.isStandbyHealthy(app) ||
                AccessibilitySelfActivator.canWriteSecureSettings(app)
            applyLocalEngineStatus(
                WaqfaLocalStatusTuple(
                    bound || ready,
                    CurfewForegroundWatcher.hasUsageStatsPermission(app),
                    bound,
                    ready
                )
            )
        }
    }

    private fun applyLocalEngineStatus(tuple: WaqfaLocalStatusTuple) {
        val (a11yActive, hasUsage, isA11yBound, isA11yReadyOnDemand) = tuple
        val engine = when {
            a11yActive -> WaqfaEngineType.INSTANT_0MS
            hasUsage -> WaqfaEngineType.USAGE_STATS_FALLBACK
            else -> WaqfaEngineType.DORMANT
        }

        _uiState.update { current ->
            val status = resolveWaqfaRuntimeStatus(
                isEnabledInPolicy = current.config.isEnabled,
                hasApps = current.config.targetPackages.isNotEmpty(),
                isA11yActive = isA11yBound,
                isA11yReadyOnDemand = isA11yReadyOnDemand,
                hasUsageStats = hasUsage
            )
            current.copy(
                engineType = engine,
                hasUsageStatsPermission = hasUsage,
                isAccessibilityActive = a11yActive,
                runtimeStatus = status
            )
        }
    }

    private data class WaqfaLocalStatusTuple(
        val a11yEffective: Boolean,
        val hasUsageStats: Boolean,
        val isA11yBound: Boolean,
        val isA11yReadyOnDemand: Boolean
    )

    fun setWaqfaEnabled(enabled: Boolean) {
        updateConfig { it.copy(isEnabled = enabled) }
        refreshEngineStatus()
    }

    fun clearPendingPrompts() {
        _uiState.update { it.copy(pendingUsageAccessPrompt = false) }
    }

    fun setTargetPackages(packages: Set<String>) {
        _uiState.update { state ->
            val updatedConfig = state.config.copy(targetPackages = packages)
            state.copy(
                config = updatedConfig,
                selectedAppPreviews = state.selectedAppPreviews.filter { it.packageName in packages },
                hasUnsavedChanges = computeHasUnsavedChanges(
                    current = updatedConfig,
                    initial = initialConfig
                )
            )
        }
        val currentState = _uiState.value
        loadSelectedAppPreviews(packages, currentState.isRemote, currentState.wardId)
    }

    fun setReasonRequired(required: Boolean) {
        updateConfig { it.copy(isReasonRequired = required) }
    }

    fun setProgressiveDelayEnabled(enabled: Boolean) {
        updateConfig { it.copy(isProgressiveDelayEnabled = enabled) }
    }

    fun setPauseMode(mode: WaqfaPauseMode) {
        updateConfig { it.copy(pauseMode = mode) }
    }

    fun setDhikrTargetCount(count: Int) {
        val clamped = count.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        updateConfig { it.copy(dhikrTargetCount = clamped) }
    }

    fun setDhikrOptionId(optionId: String) {
        val normalized = WaqfaDhikrOption.fromId(optionId).id
        updateConfig { it.copy(dhikrOptionId = normalized) }
    }

    fun setDhikrCustomPhrase(phrase: String) {
        val bounded = WaqfaConfig.truncatePreservingSurrogatePairs(phrase, WaqfaConfig.MAX_DHIKR_CUSTOM_LENGTH)
        updateConfig { it.copy(dhikrCustomPhrase = bounded) }
    }

    fun setDhikrHapticEnabled(enabled: Boolean) {
        updateConfig { it.copy(dhikrHapticEnabled = enabled) }
    }

    fun setDhikrRapidTapAction(action: WaqfaRapidTapAction) {
        updateConfig { it.copy(dhikrRapidTapAction = action) }
    }

    fun setDhikrRapidTapMessage(message: String) {
        val bounded = WaqfaConfig.truncatePreservingSurrogatePairs(message, WaqfaConfig.MAX_DHIKR_WARNING_LENGTH)
        updateConfig { it.copy(dhikrRapidTapMessage = bounded) }
    }

    fun setShowGateStatsDuringPause(show: Boolean) {
        updateConfig { it.copy(showGateStatsDuringPause = show) }
    }

    fun setTimeoutReactionType(type: WaqfaTimeoutReactionType) {
        updateConfig { it.copy(timeoutReactionType = type) }
    }

    fun setCooldownMinutes(minutes: Int) {
        val valid = minutes.coerceIn(1, 180)
        updateConfig { it.copy(cooldownMinutes = valid) }
    }

    fun incrementCooldownMinutes() {
        setCooldownMinutes(_uiState.value.config.cooldownMinutes + 1)
    }

    fun decrementCooldownMinutes() {
        setCooldownMinutes(_uiState.value.config.cooldownMinutes - 1)
    }

    fun setAllowOpenSession(allow: Boolean) {
        updateConfig { it.copy(allowOpenSession = allow) }
    }

    fun setAllowCustomDuration(allow: Boolean) {
        updateConfig { it.copy(allowCustomDuration = allow) }
    }

    fun addQuickDuration(minutes: Int) {
        val valid = minutes.coerceIn(1, 180)
        val currentList = _uiState.value.config.quickDurationsMinutes.toMutableList()
        if (!currentList.contains(valid)) {
            currentList.add(valid)
            currentList.sort()
            updateConfig { it.copy(quickDurationsMinutes = currentList) }
        }
    }

    fun removeQuickDuration(minutes: Int): Boolean {
        val currentList = _uiState.value.config.quickDurationsMinutes.toMutableList()
        if (currentList.size <= 1) {
            return false // Cannot remove the last remaining duration
        }
        val removed = currentList.remove(minutes)
        if (removed) {
            updateConfig { it.copy(quickDurationsMinutes = currentList) }
        }
        return removed
    }

    fun shouldPromptMasterActivation(): Boolean {
        val initial = initialConfig ?: return false
        val current = _uiState.value.config
        val hasRuleChanges = current.copy(isEnabled = initial.isEnabled, useInstantAccessibilityMode = false) !=
            initial.copy(useInstantAccessibilityMode = false)
        val hasEffectiveRules = current.targetPackages.isNotEmpty()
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
        val submittedRawConfig = state.config.copy(useInstantAccessibilityMode = false)
        val configToSave = submittedRawConfig.copy(
            dhikrCustomPhrase = WaqfaConfig.sanitizeCustomPhrase(submittedRawConfig.dhikrCustomPhrase),
            dhikrRapidTapMessage = WaqfaConfig.sanitizeWarningMessage(submittedRawConfig.dhikrRapidTapMessage)
        )
        _uiState.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                pendingUsageAccessPrompt = false
            )
        }

        activeScope.launch {
            try {
                val app = getApplication<Application>()
                if (state.isRemote) {
                    val pushed = withContext(Dispatchers.IO + NonCancellable) {
                        val base = initialPolicy ?: policyRepository.getCurrentPolicy()
                        val ward = state.wardId
                        if (!ward.isNullOrBlank()) {
                            val accRepo = AccountabilityRepository.getInstance(app)
                            policyRepository.mergeAndPushRemotePolicyPatch(
                                wardUid = ward,
                                fallbackPolicy = base,
                                guardianUidFallback = accRepo.getCachedUid(),
                                guardianNameFallback = accRepo.getMyDisplayName()
                            ) { latest ->
                                latest.copy(
                                    waqfaConfig = configToSave,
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
                            Timber.tag(TAG).e("Cannot push remote Waqfa policy: blank wardId")
                            null
                        }
                    }
                    val success = pushed != null
                    if (success) {
                        initialPolicy = pushed
                        initialConfig = pushed.waqfaConfig
                        val savedConfig = pushed.waqfaConfig
                        _uiState.update { current ->
                            val editedInFlight = current.config.copy(useInstantAccessibilityMode = false) != submittedRawConfig
                            val nextConfig = if (editedInFlight) current.config else savedConfig
                            current.copy(
                                config = nextConfig,
                                isLoading = false,
                                isSaved = true,
                                needsLegacyInstantModeMigration = false,
                                guardianLockedTargets = pushed.guardianLockedTargets,
                                hasUnsavedChanges = computeHasUnsavedChanges(nextConfig, savedConfig, pushed.guardianLockedTargets)
                            )
                        }
                        _events.send(
                            WaqfaSettingsEvent.SaveSucceeded(
                                updatedPolicy = pushed,
                                reconcileResult = null,
                                pendingUsageAccessPrompt = false,
                                isRemote = true,
                                savedWhileDisabled = !configToSave.isEnabled
                            )
                        )
                    } else {
                        _uiState.update { it.copy(isLoading = false, isSaved = false) }
                        _events.send(WaqfaSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, if (success) pushed else null, null)
                } else {
                    val resultPair = withContext(Dispatchers.IO + NonCancellable) {
                        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
                            .isEffectivelyProtectedByAccessibility(app)

                        val updatedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
                            latest.copy(waqfaConfig = configToSave)
                        }
                        var reconcileResult: AccessibilityReconcileResult? = null
                        if (updatedPolicy != null) {
                            sessionManager.updateConfig(configToSave)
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
                        updatedPolicy to reconcileResult
                    }

                    val (updatedPolicy, reconcileResult) = resultPair
                    val success = updatedPolicy != null
                    if (updatedPolicy != null) {
                        initialPolicy = updatedPolicy
                        initialConfig = updatedPolicy.waqfaConfig
                        refreshEngineStatus()

                        val autoUpgraded = computeAutoUpgradedByOtherFeature(updatedPolicy)
                        val hasUsage = _uiState.value.hasUsageStatsPermission
                        val isA11yNowActive = _uiState.value.isAccessibilityActive
                        val needsUsagePrompt = !updatedPolicy.waqfaConfig.useInstantAccessibilityMode &&
                            updatedPolicy.waqfaConfig.isEnabled &&
                            updatedPolicy.waqfaConfig.targetPackages.isNotEmpty() &&
                            !autoUpgraded &&
                            !hasUsage &&
                            !isA11yNowActive
                        val savedConfig = updatedPolicy.waqfaConfig

                        _uiState.update { current ->
                            val editedInFlight = current.config.copy(useInstantAccessibilityMode = false) != submittedRawConfig
                            val nextConfig = if (editedInFlight) current.config else savedConfig
                            current.copy(
                                config = nextConfig,
                                isLoading = false,
                                isSaved = true,
                                needsLegacyInstantModeMigration = false,
                                guardianLockedTargets = updatedPolicy.guardianLockedTargets,
                                hasUnsavedChanges = computeHasUnsavedChanges(nextConfig, savedConfig, updatedPolicy.guardianLockedTargets),
                                pendingUsageAccessPrompt = needsUsagePrompt
                            )
                        }
                        _events.send(
                            WaqfaSettingsEvent.SaveSucceeded(
                                updatedPolicy = updatedPolicy,
                                reconcileResult = reconcileResult,
                                pendingUsageAccessPrompt = needsUsagePrompt,
                                isRemote = false,
                                savedWhileDisabled = !configToSave.isEnabled
                            )
                        )
                    } else {
                        val failedMsg = app.getString(com.drmohammed.antiporn.R.string.waqfa_settings_save_failed_toast)
                        _uiState.update { it.copy(isLoading = false, errorMessage = failedMsg) }
                        _events.send(WaqfaSettingsEvent.SaveFailed)
                    }
                    onComplete?.invoke(success, if (success) updatedPolicy else null, reconcileResult)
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

        internal fun shouldAutoExpandFlexibleOptions(config: WaqfaConfig): Boolean =
            config.allowOpenSession ||
                (config.pauseMode == WaqfaPauseMode.DHIKR_COUNTER &&
                    config.dhikrRapidTapAction == WaqfaRapidTapAction.WARN_ONLY)

        internal fun shouldShowSaveBar(
            hasUnsavedChanges: Boolean,
            needsLegacyInstantModeMigration: Boolean
        ): Boolean = hasUnsavedChanges || needsLegacyInstantModeMigration
    }
}
