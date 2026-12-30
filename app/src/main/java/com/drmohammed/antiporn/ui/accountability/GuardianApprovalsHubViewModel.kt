package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator
import com.drmohammed.antiporn.accountability.coordinator.GuardianUnlockRequestObserver
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.Locale

/**
 * ViewModel for [GuardianApprovalsHubActivity] retaining approval lists, tab selection,
 * search/filter state, in-flight operations, and Firestore listeners across rotation.
 */
class GuardianApprovalsHubViewModel(
    application: Application,
    private val accountabilityRepository: AccountabilityRepository,
    private val approvalRepository: ApprovalRepository,
    private val partnerDao: PartnerDao,
    private val appNotificationManager: AppNotificationManager,
    private val unlockRequestRepository: UnlockRequestRepository? = null
) : AndroidViewModel(application) {

    @VisibleForTesting internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    @VisibleForTesting internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
    @VisibleForTesting internal var coroutineScopeOverride: CoroutineScope? = null

    @VisibleForTesting
    internal var resolveApprovalAction: suspend (WardApprovalModel, Boolean) -> Boolean = { item, approve ->
        approvalRepository.resolveWardApproval(item.wardId, item.packageName, approve, accountabilityRepository.getMyDisplayName())
    }
    @VisibleForTesting
    internal var resolveUnlockAction: suspend (GuardianUnlockRequest, Boolean, Boolean) -> Result<Unit> = { req, approve, remove ->
        unlockRequestRepository?.resolveUnlockRequest(req.wardUid, req.targetId, approve, remove)
            ?: Result.failure(IllegalStateException("UnlockRequestRepository is not configured"))
    }
    @VisibleForTesting internal var cancelSystemNotificationAction: (Int) -> Unit = { appNotificationManager.cancelSystemNotification(it) }
    @VisibleForTesting internal var nowProvider: () -> Long = { TrustedTimeProvider.currentTimeMillis(getApplication()) }
    @VisibleForTesting internal var attachListenersOverride: ((List<PartnerEntity>) -> Unit)? = null
    @VisibleForTesting internal var resolvePartnerUidAction: suspend (String, String?) -> String = { uid, code ->
        accountabilityRepository.resolveActivePartnerUid(uid, code)
    }

    private val workScope: CoroutineScope get() = coroutineScopeOverride ?: viewModelScope
    private val _uiState = MutableStateFlow(GuardianApprovalsHubUiState())
    val uiState: StateFlow<GuardianApprovalsHubUiState> = _uiState.asStateFlow()
    private val _events = Channel<ApprovalsHubEvent>(Channel.BUFFERED)
    val events: Flow<ApprovalsHubEvent> = _events.receiveAsFlow()
    private val approvalsLock = Any()
    private var isInitialized = false
    @Volatile private var isCleared = false
    private var loadWardsJob: Job? = null

    private val firestoreDelegate = GuardianApprovalsHubFirestoreDelegate(
        workScopeProvider = { workScope },
        defaultDispatcherProvider = { defaultDispatcher },
        approvalsLock = approvalsLock,
        isCleared = { isCleared },
        currentState = { _uiState.value },
        isTargetApp = { pkg, wId, s -> isTargetItem(pkg, wId, s.targetPackage, s.targetWardId, s.canonicalTargetWardId) },
        isTargetLock = { tId, wId, s -> isTargetLockItem(tId, wId, s.targetLockId, s.targetWardId, s.canonicalTargetWardId) }
    )

    fun initialize(
        targetWardId: String?,
        targetPackage: String?,
        forceReset: Boolean = false,
        targetLockId: String? = null,
        initialWardFilterId: String? = null
    ) {
        if (isInitialized && !forceReset) return
        isInitialized = true
        loadWardsJob?.cancel()
        loadWardsJob = null
        firestoreDelegate.cancelTimeoutAndJobs()
        if (forceReset) firestoreDelegate.resetGenerationAndClearCaches()
        firestoreDelegate.detachAll()
        val normalizedInitialFilter = initialWardFilterId?.trim()?.takeIf { it.isNotEmpty() }
        val initialTypeFilter = when {
            !targetLockId.isNullOrBlank() -> ApprovalsHubTypeFilter.LOCKS
            forceReset -> ApprovalsHubTypeFilter.ALL
            else -> _uiState.value.selectedTypeFilter
        }
        synchronized(approvalsLock) {
            _uiState.update { current ->
                current.copy(
                    allApprovals = if (forceReset) emptyList() else current.allApprovals,
                    allLockRequests = if (forceReset) emptyList() else current.allLockRequests,
                    selectedTypeFilter = initialTypeFilter,
                    selectedTabIndex = if (forceReset) 0 else current.selectedTabIndex,
                    hasAutoSelectedTargetTab = false,
                    hasScrolledToTarget = false,
                    isLoading = true,
                    targetWardId = targetWardId,
                    targetPackage = targetPackage,
                    targetLockId = targetLockId,
                    canonicalTargetWardId = null,
                    availableWards = if (forceReset) emptyList() else current.availableWards,
                    selectedWardFilterId = normalizedInitialFilter
                        ?: if (forceReset) null else current.selectedWardFilterId,
                    searchQuery = if (forceReset) "" else current.searchQuery
                )
            }
        }
        loadWardsAndListenApprovals(targetWardId)
    }

    fun selectTab(index: Int) {
        val clamped = index.coerceIn(0, 2)
        _uiState.update { if (it.selectedTabIndex == clamped) it else it.copy(selectedTabIndex = clamped) }
    }
    fun selectTypeFilter(filter: ApprovalsHubTypeFilter) =
        _uiState.update { if (it.selectedTypeFilter == filter) it else it.copy(selectedTypeFilter = filter) }
    fun selectWardFilter(wardId: String?) {
        val normalized = wardId?.trim()?.takeIf { it.isNotEmpty() }
        _uiState.update { if (it.selectedWardFilterId == normalized) it else it.copy(selectedWardFilterId = normalized) }
    }
    fun setSearchQuery(query: String) =
        _uiState.update { if (it.searchQuery == query) it else it.copy(searchQuery = query) }
    fun clearAllFilters() = _uiState.update {
        if (!it.hasActiveFilters()) it
        else it.copy(selectedTypeFilter = ApprovalsHubTypeFilter.ALL, selectedWardFilterId = null, searchQuery = "")
    }
    fun markScrolledToTarget() =
        _uiState.update { if (it.hasScrolledToTarget) it else it.copy(hasScrolledToTarget = true) }

    private fun loadWardsAndListenApprovals(targetWardId: String?) {
        val app = getApplication<Application>()
        loadWardsJob = workScope.launch(ioDispatcher) {
            try {
                val localWards = partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_WARD)
                    .filter { it.status == PartnerEntity.STATUS_ACTIVE }.toMutableList()
                targetWardId?.trim()
                    ?.takeIf { GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(it) && localWards.none { w -> w.id == it } }
                    ?.let { twId ->
                        val specific = partnerDao.getPartnerByIdAndRole(twId, PartnerEntity.ROLE_WARD)
                        if (specific != null && specific.status == PartnerEntity.STATUS_ACTIVE) {
                            localWards.add(specific)
                        } else if (specific == null) {
                            localWards.add(
                                PartnerEntity(
                                    id = twId,
                                    pairingCode = "",
                                    displayName = runCatching { app.getString(R.string.status_ward_badge) }
                                        .getOrDefault(twId)
                                        .ifBlank { twId },
                                    role = PartnerEntity.ROLE_WARD,
                                    status = PartnerEntity.STATUS_ACTIVE,
                                    createdAt = nowProvider()
                                )
                            )
                        }
                    }

                val resolvedTarget = targetWardId?.trim()
                    ?.takeIf { GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(it) }
                    ?.let { resolveValidCanonicalUid(it, null) }
                val resolvedWards = coroutineScope {
                    localWards.map { ward ->
                        async {
                            val canonicalUid = resolveValidCanonicalUid(ward.id, ward.pairingCode)
                            if (canonicalUid != ward.id) ward.copy(id = canonicalUid) else ward
                        }
                    }.awaitAll().distinctBy { it.id }
                }

                val nextAvailableWards = resolvedWards.map { it.id to it.displayName }
                val currentFilter = _uiState.value.selectedWardFilterId
                val resolvedFilter = currentFilter?.let { filterId ->
                    resolveValidCanonicalUid(filterId, localWards.firstOrNull { it.id == filterId }?.pairingCode)
                }
                coroutineContext.ensureActive()
                if (isCleared) return@launch
                _uiState.update { current ->
                    val candidate = if (current.selectedWardFilterId == currentFilter) resolvedFilter else current.selectedWardFilterId
                    val keepFilter = nextAvailableWards.size > 1 && candidate != null && nextAvailableWards.any { it.first == candidate }
                    current.copy(
                        canonicalTargetWardId = resolvedTarget,
                        availableWards = nextAvailableWards,
                        selectedWardFilterId = if (keepFilter) candidate else null
                    )
                }

                if (resolvedWards.isEmpty()) {
                    coroutineContext.ensureActive()
                    if (isCleared) return@launch
                    _uiState.update { it.copy(isLoading = false) }
                    return@launch
                }

                coroutineContext.ensureActive()
                if (isCleared) return@launch
                val override = attachListenersOverride
                if (override != null) {
                    override(resolvedWards)
                } else {
                    firestoreDelegate.attachListeners(
                        wards = resolvedWards,
                        onApprovalsUpdated = { wardId, merged -> processWardApprovals(wardId, merged) },
                        onUnlocksUpdated = { wardId, items -> processWardUnlockRequests(wardId, items) },
                        onAllBucketsLoaded = { _uiState.update { it.copy(isLoading = false) } }
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading wards for approvals hub")
                _uiState.update { it.copy(isLoading = false) }
                _events.send(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_failed))
            }
        }
    }

    @VisibleForTesting
    internal fun mergeWardBuckets(pending: List<WardApprovalModel>, history: List<WardApprovalModel>): List<WardApprovalModel> =
        firestoreDelegate.mergeWardBuckets(pending, history)

    @VisibleForTesting
    internal fun processWardApprovals(wardId: String, itemsForWard: List<WardApprovalModel>, markLoaded: Boolean = false) {
        synchronized(approvalsLock) {
            _uiState.update { current ->
                val merged = current.allApprovals.filterNot { it.wardId == wardId } + itemsForWard
                var nextTab = current.selectedTabIndex
                var nextAuto = current.hasAutoSelectedTargetTab
                if (!current.hasAutoSelectedTargetTab && !current.targetPackage.isNullOrBlank()) {
                    val target = merged.firstOrNull { isTargetItem(it.packageName, it.wardId, current.targetPackage, current.targetWardId, current.canonicalTargetWardId) }
                    if (target != null) {
                        nextAuto = true
                        nextTab = when (target.status.uppercase(Locale.ROOT)) { "PENDING" -> 0; "APPROVED" -> 1; "REJECTED", "CANCELLED" -> 2; else -> 0 }
                    }
                }
                current.copy(
                    allApprovals = merged,
                    selectedTabIndex = nextTab,
                    hasAutoSelectedTargetTab = nextAuto,
                    isLoading = if (markLoaded || itemsForWard.isNotEmpty()) false else current.isLoading
                )
            }
        }
    }

    @VisibleForTesting
    internal fun processWardUnlockRequests(wardId: String, itemsForWard: List<GuardianApprovalHubItem.LockUnlockItem>, markLoaded: Boolean = false) {
        synchronized(approvalsLock) {
            _uiState.update { current ->
                val merged = current.allLockRequests.filterNot { it.wardId == wardId } + itemsForWard
                var nextTab = current.selectedTabIndex
                var nextAuto = current.hasAutoSelectedTargetTab
                if (!current.hasAutoSelectedTargetTab && !current.targetLockId.isNullOrBlank()) {
                    val target = merged.firstOrNull { isTargetLockItem(it.request.targetId, it.wardId, current.targetLockId, current.targetWardId, current.canonicalTargetWardId) }
                    if (target != null) {
                        nextAuto = true
                        nextTab = when (target.request.status) {
                            UnlockRequestStatus.PENDING -> 0
                            UnlockRequestStatus.APPROVED, UnlockRequestStatus.CONSUMED -> 1
                            UnlockRequestStatus.REJECTED, UnlockRequestStatus.CANCELLED -> 2
                        }
                    }
                }
                current.copy(
                    allLockRequests = merged,
                    selectedTabIndex = nextTab,
                    hasAutoSelectedTargetTab = nextAuto,
                    isLoading = if (markLoaded || itemsForWard.isNotEmpty()) false else current.isLoading
                )
            }
        }
    }

    fun resolveLockUnlockRequest(item: GuardianApprovalHubItem.LockUnlockItem, approve: Boolean, removeLock: Boolean = false) =
        executeResolution(lockKey(item.wardId, item.request.targetId), "lock_unlock", R.string.toast_lock_unlock_failed) {
            val result = withTimeout(RESOLUTION_TIMEOUT_MS) { resolveUnlockAction(item.request, approve, removeLock) }
            result.exceptionOrNull()?.let { Timber.tag(TAG).e(it, "Failed resolving lock unlock request") }
            if (result.isSuccess) {
                cancelSystemNotificationAction(
                    GuardianUnlockRequestObserver.computeSystemNotificationId(item.wardId, UnlockRequestDocId.forTarget(item.request.targetId))
                )
            }
            when {
                !result.isSuccess -> R.string.toast_lock_unlock_failed
                approve && removeLock -> R.string.toast_lock_unlock_removed
                approve -> R.string.toast_lock_unlock_approved_once
                else -> R.string.toast_lock_unlock_rejected
            }
        }

    fun resolveApproval(item: WardApprovalModel, approve: Boolean) =
        executeResolution(approvalKey(item.wardId, item.packageName), "app_approval", R.string.toast_approval_failed) {
            if (resolveApprovalAction(item, approve)) {
                cancelSystemNotificationAction(GuardianSupervisionCoordinator.computeSystemNotificationId(item.wardId, item.packageName))
                if (approve) R.string.toast_approval_granted else R.string.toast_approval_rejected
            } else R.string.toast_approval_failed
        }

    private fun executeResolution(itemKey: String, actionLabel: String, failureToastRes: Int, action: suspend () -> Int) {
        if (!workScope.isActive || !tryAcquireInFlightKey(itemKey)) return
        val job = workScope.launch(ioDispatcher) {
            try {
                val toastRes = try { withContext(NonCancellable) { action() } } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Timber.tag(TAG).e(e, "Error resolving %s", actionLabel)
                    failureToastRes
                }
                _events.send(ApprovalsHubEvent.ShowToastRes(toastRes))
            } finally { releaseInFlightKey(itemKey) }
        }
        job.invokeOnCompletion { if (it != null) releaseInFlightKey(itemKey) }
    }

    private fun tryAcquireInFlightKey(itemKey: String): Boolean {
        var added = false
        _uiState.update { current ->
            if (current.inFlightApprovalKeys.contains(itemKey)) { added = false; current }
            else { added = true; current.copy(inFlightApprovalKeys = current.inFlightApprovalKeys + itemKey) }
        }
        return added
    }

    private suspend fun resolveValidCanonicalUid(rawUid: String, pairingCode: String?): String =
        runCatching { resolvePartnerUidAction(rawUid, pairingCode) }.getOrElse { e ->
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed resolving canonical UID"); rawUid
        }.takeIf { GuardianApprovalsHubFirestoreDelegate.isValidFirestoreDocId(it) } ?: rawUid

    private fun releaseInFlightKey(itemKey: String) {
        _uiState.update { it.copy(inFlightApprovalKeys = it.inFlightApprovalKeys - itemKey) }
    }

    private fun isTargetItem(pkg: String, wardId: String, targetPkg: String?, targetWardId: String?, canonicalWardId: String?): Boolean =
        pkg == targetPkg && matchesTargetWard(wardId, targetWardId, canonicalWardId)

    private fun isTargetLockItem(targetId: String, wardId: String, targetLockId: String?, targetWardId: String?, canonicalWardId: String?): Boolean =
        targetId == targetLockId && matchesTargetWard(wardId, targetWardId, canonicalWardId)

    private fun matchesTargetWard(wardId: String, targetWardId: String?, canonicalWardId: String?): Boolean =
        targetWardId.isNullOrBlank() || wardId == targetWardId || wardId == canonicalWardId

    @VisibleForTesting internal fun addListenerForTesting(registration: ListenerRegistration) =
        firestoreDelegate.addListenerForTesting(registration)

    public override fun onCleared() {
        isCleared = true
        loadWardsJob?.cancel()
        loadWardsJob = null
        firestoreDelegate.resetGenerationAndClearCaches()
        firestoreDelegate.cancelTimeoutAndJobs()
        firestoreDelegate.detachAll()
        super.onCleared()
    }

    companion object {
        private const val TAG = "ApprovalsHubViewModel"
        private const val RESOLUTION_TIMEOUT_MS = 15_000L
        fun approvalKey(wardId: String, packageName: String): String = "${wardId}_$packageName"
        fun lockKey(wardId: String, targetId: String): String = "lock_${wardId}_$targetId"
    }
}
