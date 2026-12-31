package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.auth.GoogleAuthManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.SupervisionRevocationOutcome
import com.drmohammed.antiporn.plus.domain.PlusAccountabilityBadgeSyncer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * ViewModel for AccountabilityFragment.
 * Manages partner synchronization, cached ward policy summaries, emergency breakout flow, and approval counts.
 */
open class AccountabilityViewModel(
    application: Application,
    private val accountabilityRepo: AccountabilityRepository = AccountabilityRepository.getInstance(application),
    private val approvalRepo: ApprovalRepository? = ApprovalRepository.getInstance(application),
    private val googleAuthManager: GoogleAuthManager? = GoogleAuthManager.getInstance(application),
    private val policyRepository: PolicyRepository? = PolicyRepository.getInstance(application),
    private val guardianSupervisionCoordinator: GuardianSupervisionCoordinator? = null,
    private val plusAccountabilityBadgeSyncer: PlusAccountabilityBadgeSyncer? = null
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = createIoDispatcher()
    @VisibleForTesting
    internal var mainDispatcher: CoroutineDispatcher = createMainDispatcher()
    @VisibleForTesting
    internal var policyProvider: suspend () -> DevicePolicyBundle = {
        policyRepository?.getCurrentPolicy() ?: DevicePolicyBundle.defaultPolicy()
    }
    @VisibleForTesting
    internal var startFirestoreSyncAction: () -> Unit = { policyRepository?.startFirestoreSync() }
    @VisibleForTesting
    internal var rollbackCloudSyncAction: suspend (Application) -> Unit = {
        CloudSyncManager.checkAndAutoRollbackIfUnsupervisedSuspend(it)
    }

    private val _uiState = MutableStateFlow(AccountabilityUiState())
    val uiState: StateFlow<AccountabilityUiState> = _uiState.asStateFlow()

    private val _pairingCodeAutoRefreshedPending = MutableStateFlow(false)
    val pairingCodeAutoRefreshedPending: StateFlow<Boolean> = _pairingCodeAutoRefreshedPending.asStateFlow()
    private val _pendingUnverifiedRevoke = MutableStateFlow<PendingUnverifiedRevoke?>(null)
    internal val pendingUnverifiedRevoke: StateFlow<PendingUnverifiedRevoke?> = _pendingUnverifiedRevoke.asStateFlow()
    fun consumePendingUnverifiedRevoke() { _pendingUnverifiedRevoke.value = null }

    private val pairingDelegate = AccountabilityPairingDelegate(
        appProvider = { getApplication() }, scope = viewModelScope,
        ioDispatcherProvider = { ioDispatcher }, mainDispatcherProvider = { mainDispatcher },
        accountabilityRepo = accountabilityRepo, uiState = _uiState,
        pairingCodeAutoRefreshedPending = _pairingCodeAutoRefreshedPending,
        policyProvider = { policyProvider }, startFirestoreSyncAction = { startFirestoreSyncAction },
        rollbackCloudSyncAction = { rollbackCloudSyncAction }, logError = ::safeLogError
    )
    private val wardSyncDelegate = AccountabilityWardSyncDelegate(
        appProvider = { getApplication() }, scope = viewModelScope,
        ioDispatcherProvider = { ioDispatcher }, mainDispatcherProvider = { mainDispatcher },
        accountabilityRepo = accountabilityRepo, plusAccountabilityBadgeSyncer = plusAccountabilityBadgeSyncer,
        uiState = _uiState, logWarn = ::safeLogWarn, logError = ::safeLogError
    )

    private val wardsFlowRevision = AtomicLong(0L)
    private val guardiansFlowRevision = AtomicLong(0L)
    private val inFlightRevokeWards = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val loadPartnersJobLock = Any()
    @Volatile
    private var loadPartnersJob: Job? = null
    private var breakoutCountdownJob: Job? = null

    init {
        @Suppress("LeakingThis")
        if (shouldAutoObserveOnInit()) {
            observePolicyFlow()
            observeCloudSyncFlow()
            observeUidChanges()
            observePartnersFlows()
            observePendingApprovalsCount()
            refreshAll()
        }
    }

    @VisibleForTesting protected open fun shouldAutoObserveOnInit(): Boolean = true
    @VisibleForTesting protected open fun createIoDispatcher(): CoroutineDispatcher = Dispatchers.IO
    @VisibleForTesting protected open fun createMainDispatcher(): CoroutineDispatcher = Dispatchers.Main
    fun consumePairingCodeAutoRefreshed() { _pairingCodeAutoRefreshedPending.value = false }
    @VisibleForTesting internal fun observeUidChanges() = pairingDelegate.observeUidChanges()
    fun loadPairingCode() = pairingDelegate.loadPairingCode()
    fun startTemporaryPairingSession(onComplete: (Result<String>) -> Unit) = pairingDelegate.startTemporaryPairingSession(onComplete)
    fun cancelTemporaryPairingSession(onComplete: ((Boolean) -> Unit)? = null) = pairingDelegate.cancelTemporaryPairingSession(onComplete)
    fun refreshWardPolicies(wards: List<PartnerEntity>, force: Boolean = false) = wardSyncDelegate.refreshWardPolicies(wards, force)
    @VisibleForTesting internal suspend fun awaitWardPolicies() = wardSyncDelegate.awaitWardPolicies()
    fun invalidateWardPolicy(wardId: String) = wardSyncDelegate.invalidateWardPolicy(wardId)

    private fun observePartnersFlows() {
        viewModelScope.launch(ioDispatcher) {
            try {
                accountabilityRepo.wardsFlow.collect { wards ->
                    wardsFlowRevision.incrementAndGet()
                    withContext(mainDispatcher) { _uiState.update { it.copy(wards = wards) } }
                    wardSyncDelegate.refreshWardPolicies(wards, force = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed observing wardsFlow", e)
            }
        }
        viewModelScope.launch(ioDispatcher) {
            try {
                accountabilityRepo.guardiansFlow.collect { guardians ->
                    val resolved = guardians.ifEmpty {
                        try {
                            accountabilityRepo.getGuardians()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            safeLogError("Failed self-healing guardians on empty flow emission", e)
                            emptyList()
                        }
                    }
                    guardiansFlowRevision.incrementAndGet()
                    withContext(mainDispatcher) { _uiState.update { it.copy(guardians = resolved) } }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                safeLogError("Failed observing guardiansFlow", e)
            }
        }
    }

    private fun observeCloudSyncFlow() {
        viewModelScope.launch(mainDispatcher) {
            var lastEnabled: Boolean? = null
            CloudSyncManager.isCloudSyncEnabledFlow.collect { enabled ->
                _uiState.update { it.copy(isCloudSyncEnabled = enabled) }
                if (enabled && lastEnabled == false) {
                    loadPartners()
                    loadPendingApprovals()
                }
                lastEnabled = enabled
            }
        }
    }

    private fun observePolicyFlow() {
        val repo = policyRepository ?: return
        viewModelScope.launch(mainDispatcher) {
            repo.currentPolicyFlow.collect { policy ->
                _uiState.update {
                    it.copy(
                        isSupervised = policy.isSupervised,
                        breakoutStatus = policy.breakoutStatus,
                        breakoutUnlockAt = policy.breakoutUnlockAt
                    )
                }
                if (policy.isSupervised) startBreakoutTicker(policy) else {
                    stopBreakoutTicker()
                    loadPairingCode()
                }
                loadPartners()
                updateGoogleSecurityState()
            }
        }
    }

    fun refreshAll(forcePolicyRefresh: Boolean = false) {
        loadDisplayName()
        updateGoogleSecurityState()
        loadPairingCode()
        loadPartners(forcePolicyRefresh = forcePolicyRefresh)
        loadPendingApprovals()
        wardSyncDelegate.syncOwnPlusBadge()
    }

    fun onPullToRefresh() {
        _uiState.update { it.copy(isRefreshing = true) }
        viewModelScope.launch(mainDispatcher) {
            try {
                refreshAll(forcePolicyRefresh = true)
                while (true) {
                    val job = loadPartnersJob
                    if (job == null || job.isCompleted) break
                    job.join()
                    if (loadPartnersJob === job) break
                }
                wardSyncDelegate.awaitWardPolicies()
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun loadDisplayName() {
        viewModelScope.launch(ioDispatcher) {
            val name = accountabilityRepo.getMyDisplayName()
            withContext(mainDispatcher) { _uiState.update { it.copy(myDisplayName = name) } }
        }
    }

    fun updateGoogleSecurityState() {
        _uiState.update {
            it.copy(
                isGoogleLinked = googleAuthManager?.isLinkedWithGoogle() ?: false,
                googleAccountEmail = googleAuthManager?.getLinkedEmail()
            )
        }
    }

    fun enableCloudAsGuardian() {
        viewModelScope.launch(ioDispatcher) {
            CloudSyncManager.setCloudSyncEnabled(getApplication(), true)
            withContext(mainDispatcher) { loadPartners() }
        }
    }

    fun loadPartners(forcePolicyRefresh: Boolean = false) {
        synchronized(loadPartnersJobLock) {
            loadPartnersJob?.cancel()
            loadPartnersJob = viewModelScope.launch(ioDispatcher) {
                try {
                    val wardsRev = wardsFlowRevision.get()
                    val guardiansRev = guardiansFlowRevision.get()
                    val wards = accountabilityRepo.getWards()
                    val guardians = accountabilityRepo.getGuardians()
                    withContext(mainDispatcher) {
                        _uiState.update { current ->
                            current.copy(
                                wards = if (wardsFlowRevision.get() == wardsRev) wards else current.wards,
                                guardians = if (guardiansFlowRevision.get() == guardiansRev) guardians else current.guardians
                            )
                        }
                    }
                    wardSyncDelegate.refreshCanonicalUids(wards)
                    wardSyncDelegate.refreshWardPolicies(wards, force = forcePolicyRefresh)
                    wardSyncDelegate.refreshPartnerPlusBadges(wards, guardians)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    safeLogError("Failed loading partner records", e)
                }
            }
        }
    }

    @VisibleForTesting
    internal fun observePendingApprovalsCount() {
        val coordinator = guardianSupervisionCoordinator ?: return
        viewModelScope.launch(mainDispatcher) {
            coordinator.pendingApprovalsCountFlow.collect { count ->
                _uiState.update { if (it.pendingApprovalsCount == count) it else it.copy(pendingApprovalsCount = count) }
            }
        }
        viewModelScope.launch(mainDispatcher) {
            coordinator.pendingCountsByWardFlow.collect { countsMap ->
                _uiState.update { if (it.pendingCountsByWard == countsMap) it else it.copy(pendingCountsByWard = countsMap) }
            }
        }
    }

    fun loadPendingApprovals() {
        val coordinator = guardianSupervisionCoordinator
        if (coordinator != null) {
            _uiState.update {
                it.copy(
                    pendingApprovalsCount = coordinator.pendingApprovalsCountFlow.value,
                    pendingCountsByWard = coordinator.pendingCountsByWardFlow.value
                )
            }
            return
        }
        wardSyncDelegate.loadPendingApprovalsFromFirestore()
    }

    private fun startBreakoutTicker(policy: DevicePolicyBundle) {
        breakoutCountdownJob?.cancel()
        val unlockAt = policy.breakoutUnlockAt
        if (policy.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_PENDING && unlockAt != null) {
            val app = getApplication<Application>()
            breakoutCountdownJob = viewModelScope.launch(mainDispatcher) {
                while (isActive) {
                    val remainingMs = (unlockAt - TrustedTimeProvider.currentTimeMillis(app)).coerceAtLeast(0L)
                    _uiState.update { it.copy(breakoutRemainingMs = remainingMs) }
                    if (remainingMs <= 0L) break
                    delay(1000L)
                }
            }
        } else {
            _uiState.update { it.copy(breakoutRemainingMs = 0L) }
        }
    }

    private fun stopBreakoutTicker() {
        breakoutCountdownJob?.cancel()
        breakoutCountdownJob = null
        _uiState.update { it.copy(breakoutRemainingMs = 0L) }
    }

    fun requestEmergencyBreakout(onResult: (Result<Long>) -> Unit) = viewModelScope.launch(ioDispatcher) {
        val result = accountabilityRepo.requestEmergencyBreakout()
        withContext(mainDispatcher) { onResult(result) }
    }
    fun cancelEmergencyBreakout(onResult: (Result<Unit>) -> Unit) = viewModelScope.launch(ioDispatcher) {
        val result = runCatching { accountabilityRepo.cancelEmergencyBreakout() }
            .getOrElse { e -> if (e is CancellationException) throw e; Result.failure(e) }
        withContext(mainDispatcher) { onResult(result) }
    }
    fun executeEmergencyBreakout(onResult: (Result<Unit>) -> Unit) = viewModelScope.launch(ioDispatcher) {
        val result = runCatching { accountabilityRepo.executeEmergencyBreakout() }
            .getOrElse { e -> if (e is CancellationException) throw e; Result.failure(e) }
        withContext(mainDispatcher) { loadPairingCode(); loadPartners(); onResult(result) }
    }
    fun setMyDisplayName(name: String, onResult: ((Result<Unit>) -> Unit)? = null) = viewModelScope.launch(ioDispatcher) {
        val result = accountabilityRepo.setMyDisplayName(name)
        withContext(mainDispatcher) { if (result.isSuccess) _uiState.update { it.copy(myDisplayName = name) }; onResult?.invoke(result) }
    }
    suspend fun fetchWardPolicy(wardUid: String): DevicePolicyBundle? = accountabilityRepo.fetchWardPolicy(wardUid)
    fun revokeSupervision(wardUid: String, onResult: (Result<Unit>) -> Unit) =
        launchGuardedWardRevoke(wardUid, { accountabilityRepo.revokeSupervision(wardUid) }, { it.isSuccess }, onResult)
    fun revokeSupervisionWithOutcome(wardUid: String, onResult: (SupervisionRevocationOutcome) -> Unit) =
        launchGuardedWardRevoke(wardUid, { accountabilityRepo.revokeSupervisionWithOutcome(wardUid) }, { it is SupervisionRevocationOutcome.RevokedOnServer }) { out ->
            if (out is SupervisionRevocationOutcome.UnverifiedPermissionDenied) _pendingUnverifiedRevoke.value = PendingUnverifiedRevoke(out.wardUid, _uiState.value.wards.firstOrNull { it.id == out.wardUid || it.id == wardUid }?.displayName.orEmpty())
            onResult(out)
        }
    fun removeWardFromListOnly(wardUid: String, onResult: (Result<Unit>) -> Unit) =
        launchGuardedWardRevoke(wardUid, { accountabilityRepo.removeWardFromGuardianListOnly(wardUid) }, { it.isSuccess }, onResult)
    private fun <T> launchGuardedWardRevoke(wardUid: String, op: suspend () -> T, shouldReload: (T) -> Boolean, onResult: (T) -> Unit) {
        if (wardUid.isBlank() || !inFlightRevokeWards.add(wardUid)) return
        viewModelScope.launch(ioDispatcher) {
            val out = try { op() } finally { inFlightRevokeWards.remove(wardUid) }
            withContext(mainDispatcher) { if (shouldReload(out)) loadPartners(); onResult(out) }
        }
    }
    fun pairWithCode(code: String, role: String, onResult: (Result<PartnerEntity>) -> Unit) {
        var acquired = false
        _uiState.update { if (it.isPairingInProgress) { acquired = false; it } else { acquired = true; it.copy(isPairingInProgress = true) } }
        if (!acquired) return
        viewModelScope.launch(ioDispatcher) {
            val result = try { accountabilityRepo.pairWithCode(code, role) } finally { _uiState.update { it.copy(isPairingInProgress = false) } }
            withContext(mainDispatcher) {
                if (result.isSuccess) { pairingDelegate.cancelPairingCountdown(); _uiState.update { it.copy(isTemporaryPairingActive = false, pairingRemainingMs = 0L) }; loadPartners(); loadPairingCode() }
                onResult(result)
            }
        }
    }

    fun renamePartner(partnerId: String, newName: String, role: String = PartnerEntity.ROLE_WARD, onResult: (Result<Unit>) -> Unit) =
        viewModelScope.launch(ioDispatcher) {
            val result = accountabilityRepo.renamePartner(partnerId, newName, role)
            withContext(mainDispatcher) { if (result.isSuccess) loadPartners(); onResult(result) }
        }

    override fun onCleared() {
        stopBreakoutTicker()
        synchronized(loadPartnersJobLock) { loadPartnersJob?.cancel(); loadPartnersJob = null }
        wardSyncDelegate.clear()
        pairingDelegate.clear()
        super.onCleared()
    }

    private fun safeLogWarn(message: String, throwable: Throwable? = null) = Timber.tag(TAG).w(throwable, "%s", message)
    private fun safeLogError(message: String, throwable: Throwable? = null) = Timber.tag(TAG).e(throwable, "%s", message)

    companion object {
        private const val TAG = "AntiPorn_AccVM"
    }
}
