package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Coordinates App Manager state, filters, daily quotas, policy mutations, and persistence
 * via [RemoteAppManagerDataLoader], [ManagedAppStateAggregator], [RemoteAppManagerSaveUseCase],
 * and [RemoteAppManagerStateReducer].
 */
class RemoteAppManagerViewModel(
    application: Application,
    private val policyRepository: PolicyRepository,
    private val accountabilityRepository: AccountabilityRepository,
    private val approvalRepository: ApprovalRepository,
    private val appTimerRepository: AppTimerRepository,
    private val aggregator: ManagedAppStateAggregator,
    private val dataLoader: RemoteAppManagerDataLoader,
    private val saveUseCase: RemoteAppManagerSaveUseCase
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(RemoteAppManagerUiState())
    val uiState: StateFlow<RemoteAppManagerUiState> = _uiState.asStateFlow()

    val localPolicyFlow: StateFlow<DevicePolicyBundle> = policyRepository.currentPolicyFlow

    private val _events = Channel<RemoteAppManagerEvent>(Channel.BUFFERED)
    val events: Flow<RemoteAppManagerEvent> = _events.receiveAsFlow()

    private var inventoryListener: ListenerRegistration? = null
    private var isInitialized = false
    private val mutationMutex = Mutex()
    private var loadJob: kotlinx.coroutines.Job? = null
    private var matchScanJob: kotlinx.coroutines.Job? = null
    private val loadGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    private val activeScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    @VisibleForTesting
    internal var projectionRunningProvider: () -> Boolean = { ScreenAiProjectionService.isRunning }

    @VisibleForTesting
    internal var standaloneActiveProvider: () -> Boolean = { HisnAccessibilityService.isStandaloneAiActive }

    @VisibleForTesting
    internal var standbyHealthyProvider: (Application) -> Boolean = { OnDemandA11yController.isStandbyHealthy(it) }

    @VisibleForTesting
    internal var standbyDormantOrWakePendingProvider: (Application) -> Boolean = { app ->
        OnDemandA11yController.isStandbyDormant(app) || OnDemandA11yController.isWakePending()
    }

    @VisibleForTesting
    internal fun resolveLocalAiRunning(policy: DevicePolicyBundle): Boolean =
        computeLocalAiRunning(
            isProjectionRunning = projectionRunningProvider(),
            isStandaloneActive = standaloneActiveProvider(),
            policy = policy,
            isStandbyHealthy = runCatching { standbyHealthyProvider(getApplication()) }.getOrDefault(false),
            isStandbyOrWakePending = runCatching { standbyDormantOrWakePendingProvider(getApplication()) }.getOrDefault(false)
        )

    fun initialize(isLocalMode: Boolean, wardId: String, wardName: String) {
        if (isInitialized) return
        isInitialized = true
        _uiState.update { it.copy(isLocalMode = isLocalMode, wardId = wardId, wardName = wardName) }
        loadData()
        if (isLocalMode) observeLocalStreams()
    }

    fun loadData() {
        _uiState.update { it.copy(isLoading = true) }
        val gen = loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            loadDataSuspending(gen)
        }
    }

    private suspend fun loadDataSuspending(expectedGen: Long = loadGeneration.incrementAndGet()) {
        val state = _uiState.value
        try {
            if (state.isLocalMode) {
                val snap = dataLoader.loadLocalSnapshot(getApplication())
                val latestSnap = if (policyRepository.getCurrentPolicy().version > snap.policy.version) {
                    snap.copy(policy = policyRepository.getCurrentPolicy())
                } else {
                    snap
                }
                val aiRunning = resolveLocalAiRunning(latestSnap.policy)
                if (expectedGen != loadGeneration.get()) return
                _uiState.update {
                    val effectiveSnap = if (it.currentPolicy.version > latestSnap.policy.version) {
                        latestSnap.copy(policy = it.currentPolicy)
                    } else {
                        latestSnap
                    }
                    val effectiveAiRunning = resolveLocalAiRunning(effectiveSnap.policy)
                    RemoteAppManagerStateReducer.applySnapshot(it, effectiveSnap, effectiveAiRunning, aggregator)
                        .copy(isLoading = false, isPolicyLoadFailed = false, errorMessage = null)
                }
            } else {
                when (val result = dataLoader.loadRemoteSnapshot(getApplication(), state.wardId)) {
                    is RemoteSnapshotResult.PolicyLoadFailed -> {
                        if (expectedGen != loadGeneration.get()) return
                        val err = getApplication<Application>().getString(R.string.toast_guardian_policy_save_failed)
                        _uiState.update { it.copy(isLoading = false, isPolicyLoadFailed = true, errorMessage = err) }
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_guardian_policy_save_failed, isLong = true))
                    }
                    is RemoteSnapshotResult.Success -> {
                        if (expectedGen != loadGeneration.get()) return
                        val p = result.snapshot.policy
                        val aiRunning = p.isScreenAiEnabledGlobally && p.wardHasAccessibilityService == true
                        _uiState.update {
                            RemoteAppManagerStateReducer.applySnapshot(it, result.snapshot, aiRunning, aggregator)
                                .copy(isLoading = false, isPolicyLoadFailed = false, errorMessage = null)
                        }
                        attachInventoryListener(state.wardId)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed loading app manager data")
            if (expectedGen == loadGeneration.get()) {
                _uiState.update { it.copy(isLoading = false, isPolicyLoadFailed = !it.isLocalMode, errorMessage = e.message) }
            }
        }
    }

    fun filter(query: String) {
        _uiState.update { RemoteAppManagerStateReducer.recomputeDerived(it.copy(searchQuery = query), aggregator) }
    }

    fun selectFilter(filter: ManagedAppFilter) {
        _uiState.update { RemoteAppManagerStateReducer.recomputeDerived(it.copy(selectedFilter = filter), aggregator) }
    }

    fun setDailyLimitMinutes(packageName: String, limitMinutes: Int?) {
        when (val result = RemoteAppManagerStateReducer.updateDailyLimit(_uiState.value, packageName, limitMinutes, aggregator)) {
            is DailyLimitUpdateOutcome.Applied -> _uiState.update { result.newState }
            DailyLimitUpdateOutcome.LockedByGuardian -> viewModelScope.launch {
                _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
            }
            is DailyLimitUpdateOutcome.FloorViolated -> {
                val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
            }
        }
    }

    fun setMaxSessionMinutes(packageName: String, sessionMinutes: Int?) {
        when (val result = RemoteAppManagerStateReducer.updateMaxSessionMinutes(_uiState.value, packageName, sessionMinutes, aggregator)) {
            is DailyLimitUpdateOutcome.Applied -> _uiState.update { result.newState }
            DailyLimitUpdateOutcome.LockedByGuardian -> viewModelScope.launch {
                _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
            }
            is DailyLimitUpdateOutcome.FloorViolated -> {
                val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
            }
        }
    }

    fun setSessionCooldownMinutes(cooldownMinutes: Int): Boolean {
        return when (val result = RemoteAppManagerStateReducer.updateSessionCooldownMinutes(_uiState.value, cooldownMinutes, aggregator)) {
            is SessionCooldownUpdateOutcome.Applied -> {
                _uiState.update { result.newState }
                true
            }
            SessionCooldownUpdateOutcome.InvalidRange -> {
                activeScope.launch {
                    _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_control_cooldown_invalid_range, isLong = true))
                }
                false
            }
            SessionCooldownUpdateOutcome.LockedByGuardian -> {
                activeScope.launch {
                    _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
                }
                false
            }
            is SessionCooldownUpdateOutcome.FloorViolated -> {
                val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
                false
            }
        }
    }

    fun commitLocalDailyLimitMinutes(
        packageName: String,
        limitMinutes: Int?,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        commitLocalMutation(onResult) { current ->
            when (val result = RemoteAppManagerStateReducer.updateDailyLimit(current, packageName, limitMinutes, aggregator)) {
                is DailyLimitUpdateOutcome.Applied -> LocalCandidate.Apply(result.newState)
                DailyLimitUpdateOutcome.LockedByGuardian -> {
                    activeScope.launch {
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
                    }
                    LocalCandidate.Rejected(errorResId = R.string.app_timer_locked_by_guardian)
                }
                is DailyLimitUpdateOutcome.FloorViolated -> {
                    val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                    activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
                    LocalCandidate.Rejected(errorMessage = msg)
                }
            }
        }
    }

    fun commitLocalMaxSessionMinutes(
        packageName: String,
        sessionMinutes: Int?,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        commitLocalMutation(onResult) { current ->
            when (val result = RemoteAppManagerStateReducer.updateMaxSessionMinutes(current, packageName, sessionMinutes, aggregator)) {
                is DailyLimitUpdateOutcome.Applied -> LocalCandidate.Apply(result.newState)
                DailyLimitUpdateOutcome.LockedByGuardian -> {
                    activeScope.launch {
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
                    }
                    LocalCandidate.Rejected(errorResId = R.string.app_timer_locked_by_guardian)
                }
                is DailyLimitUpdateOutcome.FloorViolated -> {
                    val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                    activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
                    LocalCandidate.Rejected(errorMessage = msg)
                }
            }
        }
    }

    fun commitLocalSessionCooldownMinutes(
        cooldownMinutes: Int,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        commitLocalMutation(onResult) { current ->
            when (val result = RemoteAppManagerStateReducer.updateSessionCooldownMinutes(current, cooldownMinutes, aggregator)) {
                is SessionCooldownUpdateOutcome.Applied -> LocalCandidate.Apply(result.newState)
                SessionCooldownUpdateOutcome.InvalidRange -> {
                    activeScope.launch {
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_control_cooldown_invalid_range, isLong = true))
                    }
                    LocalCandidate.Rejected(errorResId = R.string.app_control_cooldown_invalid_range)
                }
                SessionCooldownUpdateOutcome.LockedByGuardian -> {
                    activeScope.launch {
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_timer_locked_by_guardian, isLong = true))
                    }
                    LocalCandidate.Rejected(errorResId = R.string.app_timer_locked_by_guardian)
                }
                is SessionCooldownUpdateOutcome.FloorViolated -> {
                    val msg = getApplication<Application>().getString(R.string.app_timer_monotonic_floor_violation, result.floorMinutes)
                    activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastString(msg, isLong = true)) }
                    LocalCandidate.Rejected(errorMessage = msg)
                }
            }
        }
    }

    fun commitLocalAppScheduleWindows(
        packageName: String,
        windows: List<com.drmohammed.antiporn.core.model.AppScheduleWindow>,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        commitLocalMutation(onResult) { current ->
            when (val result = RemoteAppManagerStateReducer.updateAppScheduleWindows(current, packageName, windows, aggregator)) {
                is AppScheduleUpdateOutcome.Applied -> LocalCandidate.Apply(result.newState)
                AppScheduleUpdateOutcome.LockedByGuardian -> {
                    activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_locked_by_guardian, isLong = true)) }
                    LocalCandidate.Rejected(errorResId = R.string.app_schedule_locked_by_guardian)
                }
                AppScheduleUpdateOutcome.GuardianWindowProtected -> {
                    activeScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_guardian_protected_toast, isLong = true)) }
                    LocalCandidate.Rejected(errorResId = R.string.app_schedule_guardian_protected_toast)
                }
            }
        }
    }

    fun commitLocalFreeze247(packageName: String, isFrozen: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleFreeze247(current, packageName, isFrozen, aggregator))
        }
    }

    fun commitLocalCurfewWhitelist(packageName: String, isAllowed: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleCurfewWhitelist(current, packageName, isAllowed, aggregator))
        }
    }

    fun commitLocalCurfewVpnBypass(packageName: String, isBypassed: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleCurfewVpnBypass(current, packageName, isBypassed, aggregator))
        }
    }

    fun commitLocalProtectedApp(packageName: String, isProtected: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleProtectedApp(current, packageName, isProtected, aggregator))
        }
    }

    fun commitLocalWaqfaTarget(packageName: String, enabled: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleWaqfaTarget(current, packageName, enabled, aggregator))
        }
    }

    fun commitLocalPageShieldPage(packageName: String, pageId: String, enabled: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.togglePageShieldPage(current, packageName, pageId, enabled, aggregator))
        }
    }

    fun commitLocalHiddenBrowserTarget(packageName: String, enabled: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleHiddenBrowserTarget(current, packageName, enabled, aggregator))
        }
    }

    fun commitLocalAiScanTarget(packageName: String, isTarget: Boolean, onResult: ((LocalInstantSaveOutcome) -> Unit)? = null) {
        commitLocalMutation(onResult) { current ->
            LocalCandidate.Apply(RemoteAppManagerStateReducer.toggleAiScanTarget(current, packageName, isTarget, aggregator))
        }
    }

    fun commitLocalNewInstallFreezeConfig(
        config: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        val normalized = config.normalized()
        var previousForScan: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig? = null
        commitLocalMutation(onResult = { outcome ->
            if (outcome.status == LocalInstantSaveStatus.SAVED &&
                _uiState.value.isLocalMode &&
                normalized.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM &&
                normalized != previousForScan
            ) {
                scanMatchedInstalledAppsForCustomFreeze(normalized)
            }
            onResult?.invoke(outcome)
        }) { current ->
            previousForScan = current.newInstallFreezeConfig.normalized()
            LocalCandidate.Apply(
                current.copy(
                    newInstallFreezeConfig = normalized,
                    lockNewInstallsUntilApproved = (normalized.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL)
                )
            )
        }
    }

    private sealed interface LocalCandidate {
        data class Apply(val candidate: RemoteAppManagerUiState) : LocalCandidate
        data class Rejected(val errorResId: Int? = null, val errorMessage: String? = null) : LocalCandidate
    }

    /**
     * Serializes local instant-save mutations through [mutationMutex] so rapid consecutive taps
     * each compute their candidate on the latest committed state without dropping updates.
     */
    private fun commitLocalMutation(
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null,
        buildCandidate: (RemoteAppManagerUiState) -> LocalCandidate
    ) {
        val initialCheck = _uiState.value
        if (initialCheck.isLoading || initialCheck.isRepairing) {
            onResult?.invoke(
                LocalInstantSaveOutcome(
                    status = LocalInstantSaveStatus.FAILED_PERSIST,
                    errorResId = R.string.toast_app_manager_save_failed
                )
            )
            return
        }
        activeScope.launch(ioDispatcher) {
            mutationMutex.withLock {
                val latest = _uiState.value
                if (!latest.isLocalMode) {
                    when (val built = buildCandidate(latest)) {
                        is LocalCandidate.Apply -> {
                            _uiState.value = built.candidate
                            onResult?.invoke(
                                LocalInstantSaveOutcome(
                                    status = if (built.candidate.hasUnsavedChanges) {
                                        LocalInstantSaveStatus.SAVED
                                    } else {
                                        LocalInstantSaveStatus.NO_OP
                                    }
                                )
                            )
                        }
                        is LocalCandidate.Rejected -> onResult?.invoke(
                            LocalInstantSaveOutcome(
                                status = LocalInstantSaveStatus.REJECTED_WITH_MESSAGE,
                                errorResId = built.errorResId,
                                errorMessage = built.errorMessage
                            )
                        )
                    }
                    return@withLock
                }
                if (latest.isLoading || latest.isRepairing) {
                    onResult?.invoke(
                        LocalInstantSaveOutcome(
                            status = LocalInstantSaveStatus.FAILED_PERSIST,
                            errorResId = R.string.toast_app_manager_save_failed
                        )
                    )
                    return@withLock
                }
                val candidate = when (val built = buildCandidate(latest)) {
                    is LocalCandidate.Apply -> built.candidate
                    is LocalCandidate.Rejected -> {
                        onResult?.invoke(
                            LocalInstantSaveOutcome(
                                status = LocalInstantSaveStatus.REJECTED_WITH_MESSAGE,
                                errorResId = built.errorResId,
                                errorMessage = built.errorMessage
                            )
                        )
                        return@withLock
                    }
                }
                if (!candidate.hasUnsavedChanges) {
                    onResult?.invoke(LocalInstantSaveOutcome(status = LocalInstantSaveStatus.NO_OP))
                    return@withLock
                }
                val previousPolicy = latest.currentPolicy
                _uiState.update { candidate.copy(isSaving = true) }
                try {
                    when (val result = saveUseCase.saveChanges(getApplication(), candidate)) {
                        is SaveChangesOutcome.Success -> {
                            _uiState.update {
                                RemoteAppManagerStateReducer.applyPolicyBaselines(
                                    it.copy(isSaving = false),
                                    result.updatedPolicy,
                                    aggregator
                                )
                            }
                            _events.send(RemoteAppManagerEvent.InstantSaveResult(success = true))
                            onResult?.invoke(LocalInstantSaveOutcome(status = LocalInstantSaveStatus.SAVED))
                        }
                        is SaveChangesOutcome.PartialApprovalFailure -> {
                            _uiState.update {
                                RemoteAppManagerStateReducer.applyPolicyBaselines(
                                    it.copy(isSaving = false),
                                    result.updatedPolicy,
                                    aggregator
                                )
                            }
                            _events.send(
                                RemoteAppManagerEvent.InstantSaveResult(
                                    success = false,
                                    errorResId = R.string.toast_app_manager_save_failed
                                )
                            )
                            onResult?.invoke(
                                LocalInstantSaveOutcome(
                                    status = LocalInstantSaveStatus.FAILED_PERSIST,
                                    errorResId = R.string.toast_app_manager_save_failed
                                )
                            )
                        }
                        SaveChangesOutcome.PartialOrFailed -> {
                            _uiState.update {
                                RemoteAppManagerStateReducer.applyPolicyBaselines(
                                    it.copy(isSaving = false),
                                    previousPolicy,
                                    aggregator
                                )
                            }
                            _events.send(
                                RemoteAppManagerEvent.InstantSaveResult(
                                    success = false,
                                    errorResId = R.string.toast_app_manager_save_failed
                                )
                            )
                            onResult?.invoke(
                                LocalInstantSaveOutcome(
                                    status = LocalInstantSaveStatus.FAILED_PERSIST,
                                    errorResId = R.string.toast_app_manager_save_failed
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error persisting local instant change in RemoteAppManagerViewModel")
                    _uiState.update {
                        RemoteAppManagerStateReducer.applyPolicyBaselines(
                            it.copy(isSaving = false),
                            previousPolicy,
                            aggregator
                        )
                    }
                    _events.send(
                        RemoteAppManagerEvent.InstantSaveResult(
                            success = false,
                            errorResId = R.string.toast_app_manager_save_failed
                        )
                    )
                    onResult?.invoke(
                        LocalInstantSaveOutcome(
                            status = LocalInstantSaveStatus.FAILED_PERSIST,
                            errorResId = R.string.toast_app_manager_save_failed
                        )
                    )
                }
            }
        }
    }

    /**
     * Runs the full local policy persistence/apply pipeline for a single control change
     * so `initialPolicy` baselines advance cleanly and `hasUnsavedChanges` remains `false`.
     */
    fun commitLocalSingleChange(
        candidate: RemoteAppManagerUiState,
        onResult: ((LocalInstantSaveOutcome) -> Unit)? = null
    ) {
        commitLocalMutation(onResult) { LocalCandidate.Apply(candidate) }
    }

    fun setAppSchedule(packageName: String, window: com.drmohammed.antiporn.core.model.AppScheduleWindow?) {
        when (val res = RemoteAppManagerStateReducer.updateAppSchedule(_uiState.value, packageName, window, aggregator)) {
            is AppScheduleUpdateOutcome.Applied -> _uiState.update { res.newState }
            AppScheduleUpdateOutcome.LockedByGuardian -> viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_locked_by_guardian, isLong = true)) }
            AppScheduleUpdateOutcome.GuardianWindowProtected -> viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_guardian_protected_toast, isLong = true)) }
        }
    }

    fun setAppScheduleWindows(packageName: String, windows: List<com.drmohammed.antiporn.core.model.AppScheduleWindow>) {
        when (val res = RemoteAppManagerStateReducer.updateAppScheduleWindows(_uiState.value, packageName, windows, aggregator)) {
            is AppScheduleUpdateOutcome.Applied -> _uiState.update { res.newState }
            AppScheduleUpdateOutcome.LockedByGuardian -> viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_locked_by_guardian, isLong = true)) }
            AppScheduleUpdateOutcome.GuardianWindowProtected -> viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.app_schedule_guardian_protected_toast, isLong = true)) }
        }
    }

    fun setFreeze247(packageName: String, isFrozen: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleFreeze247(it, packageName, isFrozen, aggregator) }
    }

    fun setCurfewWhitelist(packageName: String, isAllowed: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleCurfewWhitelist(it, packageName, isAllowed, aggregator) }
    }

    fun setCurfewVpnBypass(packageName: String, isBypassed: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleCurfewVpnBypass(it, packageName, isBypassed, aggregator) }
    }

    fun setProtectedApp(packageName: String, isProtected: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleProtectedApp(it, packageName, isProtected, aggregator) }
    }

    fun setWaqfaTarget(packageName: String, enabled: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleWaqfaTarget(it, packageName, enabled, aggregator) }
    }

    fun setPageShieldPage(packageName: String, pageId: String, enabled: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.togglePageShieldPage(it, packageName, pageId, enabled, aggregator) }
    }

    fun setHiddenBrowserTarget(packageName: String, enabled: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleHiddenBrowserTarget(it, packageName, enabled, aggregator) }
    }

    fun setAiScanTarget(packageName: String, isTarget: Boolean) {
        _uiState.update { RemoteAppManagerStateReducer.toggleAiScanTarget(it, packageName, isTarget, aggregator) }
    }

    fun setLockNewInstalls(enabled: Boolean) {
        val mode = if (enabled) {
            com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
        } else {
            com.drmohammed.antiporn.core.model.NewInstallFreezeMode.OFF
        }
        setNewInstallFreezeConfig(com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(mode = mode))
    }

    fun setNewInstallFreezeConfig(config: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig) {
        val normalized = config.normalized()
        val previous = _uiState.value.newInstallFreezeConfig.normalized()
        _uiState.update {
            it.copy(
                newInstallFreezeConfig = normalized,
                lockNewInstallsUntilApproved = (normalized.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL)
            )
        }
        matchScanJob?.cancel()
        if (_uiState.value.isLocalMode &&
            normalized.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM &&
            normalized != previous
        ) {
            scanMatchedInstalledAppsForCustomFreeze(normalized)
        }
    }

    private fun scanMatchedInstalledAppsForCustomFreeze(
        normalized: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
    ) {
        matchScanJob?.cancel()
        matchScanJob = activeScope.launch(ioDispatcher) {
            try {
                val state = _uiState.value
                val alreadyFrozen = state.allApps
                    .filter { it.isSuspended }
                    .map { it.packageName }
                    .toSet() +
                    state.customBlacklist +
                    state.localPendingApprovalPkgs +
                    state.localRejectedApprovalPkgs
                val matches = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
                    .findMatchingInstalledApps(getApplication(), normalized, alreadyFrozen)
                if (matches.isNotEmpty() && _uiState.value.newInstallFreezeConfig.normalized() == normalized) {
                    _events.send(RemoteAppManagerEvent.PromptFreezeInstalledMatches(matches))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("Hisn_RemoteAppMgrVM").w(e, "Failed scanning installed apps matching custom freeze config")
            }
        }
    }

    fun freezeMatchedInstalledAppsToPending(packageNames: List<String>) {
        if (packageNames.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            mutationMutex.withLock {
                try {
                    val context = getApplication<Application>()
                    val approvalRepo = com.drmohammed.antiporn.data.repository.ApprovalRepository.getInstance(context)
                    val rejectedLower = _uiState.value.localRejectedApprovalPkgs
                        .map { it.lowercase() }
                        .toSet()
                    val frozenPkgs = linkedSetOf<String>()
                    for (pkg in packageNames.distinct()) {
                        if (pkg.lowercase() in rejectedLower) continue
                        val ok = approvalRepo.freezeAndSubmitApprovalLocal(
                            packageName = pkg,
                            showToast = false,
                            isHighRisk = com.drmohammed.antiporn.core.policy.AppPolicyRegistry.isHighRisk(pkg)
                        )
                        if (ok) frozenPkgs += pkg
                    }
                    if (frozenPkgs.isNotEmpty()) {
                        _uiState.update { state ->
                            val updatedApps = state.allApps.map { app ->
                                if (app.packageName in frozenPkgs) app.copy(isSuspended = true) else app
                            }
                            RemoteAppManagerStateReducer.recomputeDerived(
                                state.copy(
                                    allApps = updatedApps,
                                    localPendingApprovalPkgs = state.localPendingApprovalPkgs + frozenPkgs
                                ),
                                aggregator
                            )
                        }
                        runCatching { approvalRepo.syncPendingApprovalsToCloud() }
                            .onFailure { Timber.tag("Hisn_RemoteAppMgrVM").w(it, "Failed syncing matched pending approvals to cloud") }
                        _events.send(
                            RemoteAppManagerEvent.ShowPluralToastRes(
                                pluralResId = R.plurals.toast_matched_apps_frozen_count,
                                quantity = frozenPkgs.size,
                                isLong = false
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag("Hisn_RemoteAppMgrVM").e(e, "Failed freezing matched installed apps to pending")
                    _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.assistant_error_generic, isLong = false))
                }
            }
        }
    }

    fun setGuardianTargetLockMode(
        targetId: String,
        mode: com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode?
    ) {
        _uiState.update { current ->
            if (current.isLocalMode) return@update current
            current.copy(
                guardianLockedTargets = current.guardianLockedTargets.withGuardianLockMode(targetId, mode)
            )
        }
    }

    fun mergeSubScreenPolicyResult(updatedPolicy: DevicePolicyBundle) {
        _uiState.update { RemoteAppManagerStateReducer.mergeSubScreenPolicyResult(it, updatedPolicy, aggregator) }
    }

    fun executeQuickUnsuspend(overview: ManagedAppOverview) {
        val dto = _uiState.value.allApps.firstOrNull { it.packageName == overview.packageName }
            ?: InstalledAppDto(
                packageName = overview.packageName,
                appName = overview.appName,
                isSuspended = overview.isPhysicallySuspended,
                activeFreezeOwners = overview.activeFreezeOwners,
                freezeUntilEpochMs = overview.freezeUntilEpochMs
            )
        executeQuickUnsuspend(dto)
    }

    fun executeQuickUnsuspend(app: InstalledAppDto) {
        val snapshot = _uiState.value
        if (!snapshot.isLocalMode && snapshot.isPolicyLoadFailed) {
            viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_guardian_policy_save_failed, isLong = true)) }
            return
        }
        if (snapshot.isLoading || snapshot.isSaving || snapshot.isRepairing) return

        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            mutationMutex.withLock {
                val context = getApplication<Application>()
                try {
                    val outcome = saveUseCase.executeQuickUnsuspend(context, _uiState.value, app)
                    handleQuickUnsuspendOutcome(context, app, outcome)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Quick unsuspend failed for %s", app.packageName)
                    _events.send(
                        RemoteAppManagerEvent.ShowToastString(
                            context.getString(R.string.toast_quick_unsuspend_failed, e.localizedMessage ?: context.getString(R.string.error_unknown)),
                            isLong = true
                        )
                    )
                } finally {
                    _uiState.update { it.copy(isLoading = false) }
                }
            }
        }
    }

    fun executeRepairStuckApps() {
        val state = _uiState.value
        if (state.isRepairing || state.isSaving) return
        if (state.hasUnsavedChanges) {
            viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.dialog_unsaved_changes_msg)) }
            return
        }
        _uiState.update { it.copy(isRepairing = true, isLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            mutationMutex.withLock {
                val context = getApplication<Application>()
                try {
                    val count = dataLoader.repairStuckApps(context)
                    if (count > 0) {
                        _events.send(RemoteAppManagerEvent.ShowToastString(context.getString(R.string.toast_repair_stuck_apps_success, count), isLong = true))
                        loadDataSuspending()
                    } else {
                        _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_no_stuck_apps))
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed repairing stuck suspended apps")
                    _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_self_policy_save_failed))
                } finally {
                    _uiState.update { it.copy(isRepairing = false, isLoading = false) }
                }
            }
        }
    }

    fun saveChanges() {
        val snapshot = _uiState.value
        if (!snapshot.isLocalMode && snapshot.isPolicyLoadFailed) {
            viewModelScope.launch { _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_guardian_policy_save_failed, isLong = true)) }
            return
        }
        if (snapshot.isSaving || snapshot.isLoading || snapshot.isRepairing || !snapshot.hasUnsavedChanges) return

        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch(Dispatchers.IO) {
            mutationMutex.withLock {
                try {
                    when (val result = saveUseCase.saveChanges(getApplication(), _uiState.value)) {
                        is SaveChangesOutcome.Success -> {
                            _uiState.update {
                                RemoteAppManagerStateReducer.applyPolicyBaselines(it.copy(isSaving = false), result.updatedPolicy, aggregator)
                            }
                            _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_app_manager_saved))
                            _events.send(RemoteAppManagerEvent.SaveSuccess)
                        }
                        is SaveChangesOutcome.PartialApprovalFailure -> {
                            _uiState.update {
                                RemoteAppManagerStateReducer.applyPolicyBaselines(it.copy(isSaving = false), result.updatedPolicy, aggregator)
                            }
                            _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_app_manager_save_failed, isLong = true))
                        }
                        SaveChangesOutcome.PartialOrFailed -> {
                            _uiState.update { it.copy(isSaving = false) }
                            _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_app_manager_save_failed, isLong = true))
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error saving policies in RemoteAppManagerViewModel")
                    _uiState.update { it.copy(isSaving = false) }
                    _events.send(RemoteAppManagerEvent.ShowToastRes(R.string.toast_app_manager_save_failed, isLong = true))
                }
            }
        }
    }

    private suspend fun handleQuickUnsuspendOutcome(
        context: Application,
        app: InstalledAppDto,
        outcome: QuickUnsuspendOutcome
    ) {
        val pkg = app.packageName
        val displayName = app.appName.ifBlank { pkg }
        when (outcome) {
            is QuickUnsuspendOutcome.SuccessLocal -> {
                _uiState.update { current ->
                    val updatedApps = current.allApps.map { if (it.packageName == pkg) it.copy(isSuspended = false) else it }
                    RemoteAppManagerStateReducer.recomputeDerived(
                        current.copy(
                            allApps = updatedApps,
                            localPendingApprovalPkgs = current.localPendingApprovalPkgs - pkg,
                            localRejectedApprovalPkgs = current.localRejectedApprovalPkgs - pkg
                        ),
                        aggregator
                    )
                }
                _events.send(RemoteAppManagerEvent.ShowToastString(context.getString(R.string.toast_quick_unsuspend_local_success, displayName)))
            }
            is QuickUnsuspendOutcome.SuccessRemote -> {
                _uiState.update { current ->
                    val updatedApps = if (outcome.approvalResolved) {
                        current.allApps.map { if (it.packageName == pkg) it.copy(isSuspended = false) else it }
                    } else current.allApps
                    RemoteAppManagerStateReducer.recomputeDerived(
                        current.copy(
                            customBlacklist = current.customBlacklist - pkg,
                            initialBlacklist = current.initialBlacklist - pkg,
                            currentPolicy = outcome.updatedPolicy,
                            allApps = updatedApps
                        ),
                        aggregator
                    )
                }
                _events.send(
                    RemoteAppManagerEvent.ShowToastString(
                        context.getString(R.string.toast_quick_unsuspend_remote_sent, displayName, _uiState.value.wardName),
                        isLong = true
                    )
                )
            }
            is QuickUnsuspendOutcome.InfoDeferredCurfew -> _events.send(
                RemoteAppManagerEvent.ShowToastString(context.getString(R.string.notif_self_qr_approval_deferred_curfew_desc, displayName), isLong = true)
            )
            is QuickUnsuspendOutcome.ErrorRes -> _events.send(RemoteAppManagerEvent.ShowToastRes(outcome.resId, outcome.isLong))
            is QuickUnsuspendOutcome.ErrorString -> _events.send(RemoteAppManagerEvent.ShowToastString(outcome.message, outcome.isLong))
        }
    }

    private fun observeLocalStreams() {
        viewModelScope.launch {
            policyRepository.currentPolicyFlow.collect { policy ->
                _uiState.update { current ->
                    if (!current.isLocalMode || current.hasUnsavedChanges || current.isSaving) {
                        current
                    } else {
                        RemoteAppManagerStateReducer.applyPolicyBaselines(current, policy, aggregator)
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                ScreenAiProjectionService.isRunningFlow,
                HisnAccessibilityService.isStandaloneAiActiveFlow,
                policyRepository.currentPolicyFlow
            ) { proj, standalone, policy ->
                val app = getApplication<Application>()
                val healthy = if (policy.isScreenAiEnabledGlobally) {
                    runCatching { standbyHealthyProvider(app) }.getOrDefault(false)
                } else {
                    false
                }
                val standbyOrWakePending = if (policy.isScreenAiEnabledGlobally) {
                    runCatching { standbyDormantOrWakePendingProvider(app) }.getOrDefault(false)
                } else {
                    false
                }
                computeLocalAiRunning(
                    isProjectionRunning = proj,
                    isStandaloneActive = standalone,
                    policy = policy,
                    isStandbyHealthy = healthy,
                    isStandbyOrWakePending = standbyOrWakePending
                )
            }.collect { running ->
                if (!_uiState.value.isLocalMode) return@collect
                _uiState.update { if (it.isScreenAiServiceRunning == running) it else it.copy(isScreenAiServiceRunning = running) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            AppFreezeLeaseManager.activeLeasesFlow.collect { leases ->
                if (!_uiState.value.isLocalMode) return@collect
                _uiState.update { RemoteAppManagerStateReducer.recomputeDerived(it.copy(localActiveLeasesByPkg = leases), aggregator) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            appTimerRepository.observeUsageMapForToday().collect { _ ->
                if (!_uiState.value.isLocalMode) return@collect
                val todayKey = AppTimerDateBoundaryHelper.currentDateKey(getApplication())
                val usageMap = dataLoader.buildLocalUsageMillisMap(getApplication(), todayKey)
                _uiState.update {
                    RemoteAppManagerStateReducer.recomputeDerived(
                        it.copy(localTodayUsageMillisByPkg = usageMap, todayDateKey = todayKey),
                        aggregator
                    )
                }
            }
        }
    }

    private val inventoryParseSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private fun attachInventoryListener(wardId: String) {
        inventoryListener?.remove()
        inventoryListener = dataLoader.attachRemoteInventoryListener(wardId) { snapshot ->
            val seq = inventoryParseSeq.incrementAndGet()
            viewModelScope.launch(Dispatchers.Default) {
                val sorted = dataLoader.parseAndSortInventory(snapshot, _uiState.value.currentPolicy)
                if (inventoryParseSeq.get() != seq) return@launch
                _uiState.update { RemoteAppManagerStateReducer.recomputeDerived(it.copy(allApps = sorted), aggregator) }
            }
        }
    }

    override fun onCleared() {
        inventoryListener?.remove()
        inventoryListener = null
        AppIconResolver.clear()
        super.onCleared()
    }

    companion object {
        private const val TAG = "AntiPorn_RemoteAppVM"

        @VisibleForTesting
        internal fun computeLocalAiRunning(
            isProjectionRunning: Boolean,
            isStandaloneActive: Boolean,
            policy: DevicePolicyBundle,
            isStandbyHealthy: Boolean,
            isStandbyOrWakePending: Boolean = false
        ): Boolean = isProjectionRunning ||
            isStandaloneActive ||
            (policy.isScreenAiEnabledGlobally && (isStandbyHealthy || isStandbyOrWakePending))

        @VisibleForTesting
        internal fun applyAppManagerDiffOntoLatest(
            latest: DevicePolicyBundle,
            state: RemoteAppManagerUiState
        ): DevicePolicyBundle = RemoteAppManagerSaveUseCase.applyDiffOntoLatest(latest, state)
    }
}
