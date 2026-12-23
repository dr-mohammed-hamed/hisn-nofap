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
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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

data class GuardianApprovalsHubUiState(
    val allApprovals: List<WardApprovalModel> = emptyList(),
    val allLockRequests: List<GuardianApprovalHubItem.LockUnlockItem> = emptyList(),
    val selectedTypeFilter: ApprovalsHubTypeFilter = ApprovalsHubTypeFilter.ALL,
    val selectedTabIndex: Int = 0,
    val hasAutoSelectedTargetTab: Boolean = false,
    val hasScrolledToTarget: Boolean = false,
    val inFlightApprovalKeys: Set<String> = emptySet(),
    val isLoading: Boolean = true,
    val targetWardId: String? = null,
    val targetPackage: String? = null,
    val targetLockId: String? = null,
    val canonicalTargetWardId: String? = null,
    val availableWards: List<Pair<String, String>> = emptyList(),
    val selectedWardFilterId: String? = null
) {
    private fun targetStatusForSelectedTab(): String = when (selectedTabIndex) {
        0 -> GuardianApprovalHubItem.STATUS_BUCKET_PENDING
        1 -> GuardianApprovalHubItem.STATUS_BUCKET_APPROVED
        2 -> GuardianApprovalHubItem.STATUS_BUCKET_REJECTED
        else -> GuardianApprovalHubItem.STATUS_BUCKET_PENDING
    }

    private fun itemsForTypeFilter(): List<GuardianApprovalHubItem> = when (selectedTypeFilter) {
        ApprovalsHubTypeFilter.ALL ->
            allApprovals.map { GuardianApprovalHubItem.AppApprovalItem(it) } + allLockRequests
        ApprovalsHubTypeFilter.APPS ->
            allApprovals.map { GuardianApprovalHubItem.AppApprovalItem(it) }
        ApprovalsHubTypeFilter.LOCKS -> allLockRequests
    }

    fun filteredItemsForSelectedTab(): List<GuardianApprovalHubItem> {
        val targetStatus = targetStatusForSelectedTab()
        return itemsForTypeFilter()
            .filter { item ->
                (selectedWardFilterId == null || item.wardId == selectedWardFilterId) &&
                    item.statusBucket.equals(targetStatus, ignoreCase = true)
            }
            .sortedByDescending { it.requestedAt }
    }

    fun filteredApprovalsForSelectedTab(): List<WardApprovalModel> {
        val targetStatus = targetStatusForSelectedTab()
        return allApprovals
            .filter {
                (selectedWardFilterId == null || it.wardId == selectedWardFilterId) &&
                    it.status.equals(targetStatus, ignoreCase = true)
            }
            .sortedByDescending { it.requestedAt }
    }

    fun countForStatus(status: String): Int =
        itemsForTypeFilter().count { item ->
            (selectedWardFilterId == null || item.wardId == selectedWardFilterId) &&
                item.statusBucket.equals(status, ignoreCase = true)
        }
}

sealed class ApprovalsHubEvent {
    data class ShowToastRes(val resId: Int) : ApprovalsHubEvent()
}

/**
 * ViewModel for [GuardianApprovalsHubActivity] retaining approval lists, tab selection,
 * target scroll state, in-flight approval operations, and Firestore listeners across rotation.
 */
class GuardianApprovalsHubViewModel(
    application: Application,
    private val accountabilityRepository: AccountabilityRepository,
    private val approvalRepository: ApprovalRepository,
    private val partnerDao: PartnerDao,
    private val appNotificationManager: AppNotificationManager,
    private val unlockRequestRepository: UnlockRequestRepository? = null
) : AndroidViewModel(application) {

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    @VisibleForTesting
    internal var coroutineScopeOverride: CoroutineScope? = null

    @VisibleForTesting
    internal var resolveApprovalAction: suspend (WardApprovalModel, Boolean) -> Boolean = { item, approve ->
        val guardianName = accountabilityRepository.getMyDisplayName()
        approvalRepository.resolveWardApproval(
            wardUid = item.wardId,
            packageName = item.packageName,
            approve = approve,
            guardianName = guardianName
        )
    }

    @VisibleForTesting
    internal var resolveUnlockAction: suspend (GuardianUnlockRequest, Boolean, Boolean) -> Result<Unit> =
        { request, approve, removeLock ->
            val repo = unlockRequestRepository
            if (repo == null) {
                Result.failure(IllegalStateException("UnlockRequestRepository is not configured"))
            } else {
                repo.resolveUnlockRequest(
                    wardUid = request.wardUid,
                    targetId = request.targetId,
                    approve = approve,
                    removeLock = removeLock
                )
            }
        }

    @VisibleForTesting
    internal var cancelSystemNotificationAction: (Int) -> Unit = { notifId ->
        appNotificationManager.cancelSystemNotification(notifId)
    }

    @VisibleForTesting
    internal var nowProvider: () -> Long = {
        TrustedTimeProvider.currentTimeMillis(getApplication())
    }

    @VisibleForTesting
    internal var attachListenersOverride: ((List<PartnerEntity>) -> Unit)? = null

    @VisibleForTesting
    internal var resolvePartnerUidAction: suspend (String, String?) -> String = { uid, code ->
        accountabilityRepository.resolveActivePartnerUid(uid, code)
    }

    private val workScope: CoroutineScope
        get() = coroutineScopeOverride ?: viewModelScope

    private val _uiState = MutableStateFlow(GuardianApprovalsHubUiState())
    val uiState: StateFlow<GuardianApprovalsHubUiState> = _uiState.asStateFlow()

    private val _events = Channel<ApprovalsHubEvent>(Channel.BUFFERED)
    val events: Flow<ApprovalsHubEvent> = _events.receiveAsFlow()

    private val firestoreListeners = mutableListOf<ListenerRegistration>()
    private val wardSnapshotJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val wardPendingItems = java.util.concurrent.ConcurrentHashMap<String, List<WardApprovalModel>>()
    private val wardHistoryItems = java.util.concurrent.ConcurrentHashMap<String, List<WardApprovalModel>>()
    private val listenerGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var loadingTimeoutJob: Job? = null
    private val approvalsLock = Any()
    private var isInitialized = false
    @Volatile
    private var isCleared = false
    private var loadWardsJob: Job? = null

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
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = null
        cancelSnapshotJobs()
        if (forceReset) {
            listenerGeneration.incrementAndGet()
            wardPendingItems.clear()
            wardHistoryItems.clear()
        }
        detachFirestoreListeners()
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
                        ?: if (forceReset) null else current.selectedWardFilterId
                )
            }
        }
        loadWardsAndListenApprovals(targetWardId)
    }

    fun selectTab(index: Int) {
        val clamped = index.coerceIn(0, 2)
        _uiState.update { current ->
            if (current.selectedTabIndex == clamped) current else current.copy(selectedTabIndex = clamped)
        }
    }

    fun selectTypeFilter(filter: ApprovalsHubTypeFilter) {
        _uiState.update { current ->
            if (current.selectedTypeFilter == filter) current else current.copy(selectedTypeFilter = filter)
        }
    }

    fun selectWardFilter(wardId: String?) {
        _uiState.update { current ->
            if (current.selectedWardFilterId == wardId) current
            else current.copy(selectedWardFilterId = wardId)
        }
    }

    fun markScrolledToTarget() {
        _uiState.update { current ->
            if (current.hasScrolledToTarget) current else current.copy(hasScrolledToTarget = true)
        }
    }

    private fun loadWardsAndListenApprovals(targetWardId: String?) {
        val app = getApplication<Application>()
        loadWardsJob = workScope.launch(ioDispatcher) {
            try {
                val localWards = partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_WARD).toMutableList()
                targetWardId?.let { twId ->
                    if (twId.isNotBlank() && localWards.none { it.id == twId }) {
                        // main's composite-key fix: only accept a partner that is actually a ward.
                        val specificPartner = partnerDao.getPartnerByIdAndRole(twId, PartnerEntity.ROLE_WARD)
                        if (specificPartner != null) {
                            localWards.add(specificPartner)
                        } else {
                            localWards.add(
                                PartnerEntity(
                                    id = twId,
                                    pairingCode = "",
                                    displayName = runCatching { app.getString(R.string.status_ward_badge) }.getOrDefault(twId),
                                    role = PartnerEntity.ROLE_WARD,
                                    status = PartnerEntity.STATUS_ACTIVE,
                                    createdAt = nowProvider()
                                )
                            )
                        }
                    }
                }

                val resolvedTarget = targetWardId?.let { twId ->
                    if (twId.isNotBlank()) resolvePartnerUidAction(twId, null) else null
                }

                val resolvedWards = localWards.map { ward ->
                    val canonicalUid = resolvePartnerUidAction(ward.id, ward.pairingCode)
                    if (canonicalUid != ward.id) ward.copy(id = canonicalUid) else ward
                }.distinctBy { it.id }

                val nextAvailableWards = resolvedWards.map { ward -> ward.id to ward.displayName }
                val currentFilter = _uiState.value.selectedWardFilterId
                val resolvedFilter = currentFilter?.let { filterId ->
                    val matchingCode = localWards.firstOrNull { it.id == filterId }?.pairingCode
                    val canonical = resolvePartnerUidAction(filterId, matchingCode)
                    canonical.takeIf { it.isNotBlank() } ?: filterId
                }
                _uiState.update { current ->
                    val candidate = if (current.selectedWardFilterId == currentFilter) {
                        resolvedFilter
                    } else {
                        current.selectedWardFilterId
                    }
                    val keepFilter = nextAvailableWards.size > 1 &&
                        candidate != null &&
                        nextAvailableWards.any { it.first == candidate }
                    current.copy(
                        canonicalTargetWardId = resolvedTarget,
                        availableWards = nextAvailableWards,
                        selectedWardFilterId = if (keepFilter) candidate else null
                    )
                }

                if (resolvedWards.isEmpty()) {
                    _uiState.update { it.copy(isLoading = false) }
                    return@launch
                }

                coroutineContext.ensureActive()
                val override = attachListenersOverride
                if (override != null) {
                    override(resolvedWards)
                } else {
                    attachFirestoreListeners(resolvedWards)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed loading wards for approvals hub")
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun attachFirestoreListeners(wards: List<PartnerEntity>) {
        detachFirestoreListeners()
        if (isCleared) return
        val firestore = FirebaseFirestore.getInstance()
        val remainingBuckets = java.util.Collections.synchronizedSet(
            wards.flatMap {
                listOf("${it.id}_$BUCKET_PENDING", "${it.id}_$BUCKET_HISTORY", "${it.id}_$BUCKET_UNLOCKS")
            }.toMutableSet()
        )

        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = workScope.launch {
            kotlinx.coroutines.delay(3_000L)
            if (!isCleared) {
                _uiState.update { if (it.isLoading) it.copy(isLoading = false) else it }
            }
        }

        fun markBucketResponded(wardId: String, bucketKey: String) {
            if (remainingBuckets.remove("${wardId}_$bucketKey") && remainingBuckets.isEmpty()) {
                loadingTimeoutJob?.cancel()
                loadingTimeoutJob = null
                _uiState.update { it.copy(isLoading = false) }
            }
        }

        for (ward in wards) {
            if (isCleared) break
            val wardId = ward.id
            val wardDisplayName = ward.displayName
            attachBucketListener(
                query = firestore.collection("policies").document(wardId)
                    .collection("approvals")
                    .whereEqualTo("status", "PENDING")
                    .limit(100),
                wardId = wardId,
                wardDisplayName = wardDisplayName,
                bucketKey = BUCKET_PENDING,
                onEmptyCache = { /* Wait for server snapshot or timeout to avoid empty-state flash */ },
                onErrorOrNull = { markBucketResponded(wardId, BUCKET_PENDING) },
                onCompleted = { markBucketResponded(wardId, BUCKET_PENDING) }
            )
            attachBucketListener(
                query = firestore.collection("policies").document(wardId)
                    .collection("approvals")
                    .orderBy("requestedAt", com.google.firebase.firestore.Query.Direction.DESCENDING)
                    .limit(200),
                wardId = wardId,
                wardDisplayName = wardDisplayName,
                bucketKey = BUCKET_HISTORY,
                onEmptyCache = { /* Wait for server snapshot or timeout to avoid empty-state flash */ },
                onErrorOrNull = { markBucketResponded(wardId, BUCKET_HISTORY) },
                onCompleted = { markBucketResponded(wardId, BUCKET_HISTORY) }
            )
            attachUnlockRequestListener(
                query = firestore.collection(UnlockRequestRepository.COLLECTION_POLICIES)
                    .document(wardId)
                    .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                    .limit(UnlockRequestRepository.MAX_LIST_LIMIT),
                wardId = wardId,
                wardDisplayName = wardDisplayName,
                onErrorOrNull = { markBucketResponded(wardId, BUCKET_UNLOCKS) },
                onCompleted = { markBucketResponded(wardId, BUCKET_UNLOCKS) }
            )
        }
    }

    private fun attachUnlockRequestListener(
        query: com.google.firebase.firestore.Query,
        wardId: String,
        wardDisplayName: String,
        onErrorOrNull: () -> Unit,
        onCompleted: () -> Unit
    ) {
        val gen = listenerGeneration.get()
        try {
            val listener = query.addSnapshotListener { snapshot, error ->
                if (isCleared || listenerGeneration.get() != gen) return@addSnapshotListener
                if (error != null) {
                    Timber.tag(TAG).w(error, "Error in unlock_requests listener for ward %s", wardId)
                    onErrorOrNull()
                    return@addSnapshotListener
                }
                if (snapshot == null) {
                    onErrorOrNull()
                    return@addSnapshotListener
                }
                if (snapshot.metadata.isFromCache && snapshot.isEmpty) {
                    return@addSnapshotListener
                }
                val jobKey = "${wardId}_$BUCKET_UNLOCKS"
                wardSnapshotJobs[jobKey]?.cancel()
                wardSnapshotJobs[jobKey] = workScope.launch(defaultDispatcher) {
                    var completedNormally = false
                    try {
                        if (isCleared || listenerGeneration.get() != gen) return@launch
                        val currentState = _uiState.value
                        val parsed = parseUnlockRequestDocuments(
                            documents = snapshot.documents,
                            wardId = wardId,
                            wardDisplayName = wardDisplayName,
                            currentState = currentState
                        )
                        coroutineContext.ensureActive()
                        var isStale = false
                        synchronized(approvalsLock) {
                            if (isCleared || listenerGeneration.get() != gen) {
                                isStale = true
                            } else {
                                processWardUnlockRequests(wardId, parsed)
                            }
                        }
                        completedNormally = !isStale
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).e(e, "Failed parsing unlock_requests snapshot for ward %s", wardId)
                        completedNormally = true
                    } finally {
                        if (completedNormally) onCompleted()
                    }
                }
            }
            registerListener(listener)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed attaching unlock_requests listener for %s", wardId)
            onErrorOrNull()
        }
    }

    private fun registerListener(listener: ListenerRegistration) {
        synchronized(firestoreListeners) {
            if (isCleared) {
                listener.remove()
            } else {
                firestoreListeners.add(listener)
            }
        }
    }

    private fun parseUnlockRequestDocuments(
        documents: List<com.google.firebase.firestore.DocumentSnapshot>,
        wardId: String,
        wardDisplayName: String,
        currentState: GuardianApprovalsHubUiState
    ): List<GuardianApprovalHubItem.LockUnlockItem> {
        val items = mutableListOf<GuardianApprovalHubItem.LockUnlockItem>()
        for (doc in documents) {
            try {
                val data = doc.data ?: continue
                val parsed = GuardianUnlockRequest.fromMap(data, fallbackId = doc.id) ?: continue
                val normalized = if (parsed.wardUid != wardId) parsed.copy(wardUid = wardId) else parsed
                val isHighlighted = isTargetLockItem(
                    targetId = normalized.targetId,
                    wardId = wardId,
                    targetLockId = currentState.targetLockId,
                    targetWardId = currentState.targetWardId,
                    canonicalTargetWardId = currentState.canonicalTargetWardId
                )
                items.add(
                    GuardianApprovalHubItem.LockUnlockItem(
                        request = normalized,
                        wardName = wardDisplayName,
                        isHighlighted = isHighlighted
                    )
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Skipping malformed unlock request doc %s for ward %s", doc.id, wardId)
            }
        }
        return items
    }

    private fun attachBucketListener(
        query: com.google.firebase.firestore.Query,
        wardId: String,
        wardDisplayName: String,
        bucketKey: String,
        onEmptyCache: () -> Unit,
        onErrorOrNull: () -> Unit,
        onCompleted: () -> Unit
    ) {
        try {
            val listener = query.addSnapshotListener { snapshot, error ->
                if (isCleared) return@addSnapshotListener
                if (error != null) {
                    Timber.tag(TAG).w(error, "Error in %s listener for ward %s", bucketKey, wardId)
                    onErrorOrNull()
                    return@addSnapshotListener
                }
                if (snapshot == null) {
                    onErrorOrNull()
                    return@addSnapshotListener
                }
                if (snapshot.metadata.isFromCache && snapshot.isEmpty) {
                    onEmptyCache()
                    return@addSnapshotListener
                }

                val jobKey = "${wardId}_$bucketKey"
                wardSnapshotJobs[jobKey]?.cancel()
                wardSnapshotJobs[jobKey] = workScope.launch(defaultDispatcher) {
                    var completedNormally = false
                    try {
                        if (isCleared) return@launch
                        val currentState = _uiState.value
                        val parsed = parseApprovalDocuments(
                            documents = snapshot.documents,
                            wardId = wardId,
                            wardDisplayName = wardDisplayName,
                            currentState = currentState
                        )
                        coroutineContext.ensureActive()
                        synchronized(approvalsLock) {
                            if (bucketKey == BUCKET_PENDING) {
                                wardPendingItems[wardId] = parsed
                            } else {
                                wardHistoryItems[wardId] = parsed
                            }
                            val merged = mergeWardBuckets(
                                pending = wardPendingItems[wardId].orEmpty(),
                                history = wardHistoryItems[wardId].orEmpty()
                            )
                            processWardApprovals(wardId, merged)
                        }
                        completedNormally = true
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).e(e, "Failed parsing %s snapshot for ward %s", bucketKey, wardId)
                        completedNormally = true
                    } finally {
                        if (completedNormally) onCompleted()
                    }
                }
            }
            registerListener(listener)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed attaching %s listener for %s", bucketKey, wardId)
            onErrorOrNull()
        }
    }

    private fun parseApprovalDocuments(
        documents: List<com.google.firebase.firestore.DocumentSnapshot>,
        wardId: String,
        wardDisplayName: String,
        currentState: GuardianApprovalsHubUiState
    ): List<WardApprovalModel> {
        val items = mutableListOf<WardApprovalModel>()
        for (doc in documents) {
            try {
                val pkg = doc.getString("packageName") ?: doc.id
                if (pkg.isBlank()) continue
                val name = doc.getString("appName") ?: pkg
                val status = doc.getString("status") ?: "PENDING"
                val requestedAt = doc.getLong("requestedAt") ?: doc.getLong("decidedAt") ?: 0L
                val decidedBy = doc.getString("decidedBy")
                val decidedAt = doc.getLong("decidedAt")
                val enforcedStatus = doc.getString("enforcedStatus")
                val enforcedAt = doc.getLong("enforcedAt")
                val isHighlighted = isTargetItem(
                    pkg = pkg,
                    wardId = wardId,
                    targetPackage = currentState.targetPackage,
                    targetWardId = currentState.targetWardId,
                    canonicalTargetWardId = currentState.canonicalTargetWardId
                )
                items.add(
                    WardApprovalModel(
                        packageName = pkg,
                        appName = name,
                        wardId = wardId,
                        wardName = wardDisplayName,
                        status = status,
                        requestedAt = requestedAt,
                        decidedBy = decidedBy,
                        decidedAt = decidedAt,
                        isHighlighted = isHighlighted,
                        enforcedStatus = enforcedStatus,
                        enforcedAt = enforcedAt
                    )
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Skipping malformed approval doc %s for ward %s", doc.id, wardId)
            }
        }
        return items
    }

    @VisibleForTesting
    internal fun mergeWardBuckets(
        pending: List<WardApprovalModel>,
        history: List<WardApprovalModel>
    ): List<WardApprovalModel> {
        val byPackage = LinkedHashMap<String, WardApprovalModel>(pending.size + history.size)
        for (item in history) {
            byPackage[item.packageName] = item
        }
        for (item in pending) {
            val existing = byPackage[item.packageName]
            if (existing == null || existing.status.equals("PENDING", ignoreCase = true)) {
                byPackage[item.packageName] = item
            }
        }
        return byPackage.values.toList()
    }

    @VisibleForTesting
    internal fun processWardApprovals(
        wardId: String,
        itemsForWard: List<WardApprovalModel>,
        markLoaded: Boolean = false
    ) {
        synchronized(approvalsLock) {
            _uiState.update { current ->
                val merged = current.allApprovals.filterNot { it.wardId == wardId } + itemsForWard
                var nextTabIndex = current.selectedTabIndex
                var nextAutoSelected = current.hasAutoSelectedTargetTab

                if (!current.hasAutoSelectedTargetTab && !current.targetPackage.isNullOrBlank()) {
                    val targetItem = merged.firstOrNull {
                        isTargetItem(
                            pkg = it.packageName,
                            wardId = it.wardId,
                            targetPackage = current.targetPackage,
                            targetWardId = current.targetWardId,
                            canonicalTargetWardId = current.canonicalTargetWardId
                        )
                    }
                    if (targetItem != null) {
                        nextAutoSelected = true
                        nextTabIndex = when (targetItem.status.uppercase()) {
                            "PENDING" -> 0
                            "APPROVED" -> 1
                            "REJECTED" -> 2
                            else -> 0
                        }
                    }
                }

                val nextIsLoading = if (markLoaded || itemsForWard.isNotEmpty()) false else current.isLoading

                current.copy(
                    allApprovals = merged,
                    selectedTabIndex = nextTabIndex,
                    hasAutoSelectedTargetTab = nextAutoSelected,
                    isLoading = nextIsLoading
                )
            }
        }
    }

    @VisibleForTesting
    internal fun processWardUnlockRequests(
        wardId: String,
        itemsForWard: List<GuardianApprovalHubItem.LockUnlockItem>,
        markLoaded: Boolean = false
    ) {
        synchronized(approvalsLock) {
            _uiState.update { current ->
                val merged = current.allLockRequests.filterNot { it.wardId == wardId } + itemsForWard
                var nextTabIndex = current.selectedTabIndex
                var nextAutoSelected = current.hasAutoSelectedTargetTab
                if (!current.hasAutoSelectedTargetTab && !current.targetLockId.isNullOrBlank()) {
                    val targetItem = merged.firstOrNull {
                        isTargetLockItem(
                            targetId = it.request.targetId,
                            wardId = it.wardId,
                            targetLockId = current.targetLockId,
                            targetWardId = current.targetWardId,
                            canonicalTargetWardId = current.canonicalTargetWardId
                        )
                    }
                    if (targetItem != null && targetItem.request.status != UnlockRequestStatus.CANCELLED) {
                        nextAutoSelected = true
                        nextTabIndex = when (targetItem.request.status) {
                            UnlockRequestStatus.PENDING -> 0
                            UnlockRequestStatus.APPROVED,
                            UnlockRequestStatus.CONSUMED -> 1
                            UnlockRequestStatus.REJECTED -> 2
                            UnlockRequestStatus.CANCELLED -> current.selectedTabIndex
                        }
                    }
                }
                val nextIsLoading = if (markLoaded || itemsForWard.isNotEmpty()) false else current.isLoading
                current.copy(
                    allLockRequests = merged,
                    selectedTabIndex = nextTabIndex,
                    hasAutoSelectedTargetTab = nextAutoSelected,
                    isLoading = nextIsLoading
                )
            }
        }
    }

    fun resolveLockUnlockRequest(
        item: GuardianApprovalHubItem.LockUnlockItem,
        approve: Boolean,
        removeLock: Boolean = false
    ) {
        if (!workScope.isActive) return
        val itemKey = lockKey(item.wardId, item.request.targetId)
        if (!tryAcquireInFlightKey(itemKey)) return

        val job = workScope.launch(ioDispatcher) {
            try {
                val success = try {
                    withContext(NonCancellable) {
                        val result = resolveUnlockAction(item.request, approve, removeLock)
                        if (result.isSuccess) {
                            val docId = UnlockRequestDocId.forTarget(item.request.targetId)
                            val systemNotifId = GuardianUnlockRequestObserver
                                .computeSystemNotificationId(item.wardId, docId)
                            cancelSystemNotificationAction(systemNotifId)
                        }
                        result.isSuccess
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Timber.tag(TAG).e(e, "Error resolving unlock request for %s", item.request.targetId)
                    false
                }
                val toastRes = when {
                    !success -> R.string.toast_lock_unlock_failed
                    approve && removeLock -> R.string.toast_lock_unlock_removed
                    approve -> R.string.toast_lock_unlock_approved_once
                    else -> R.string.toast_lock_unlock_rejected
                }
                _events.send(ApprovalsHubEvent.ShowToastRes(toastRes))
            } finally {
                releaseInFlightKey(itemKey)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) releaseInFlightKey(itemKey)
        }
    }

    fun resolveApproval(item: WardApprovalModel, approve: Boolean) {
        if (!workScope.isActive) return
        val itemKey = approvalKey(item.wardId, item.packageName)
        if (!tryAcquireInFlightKey(itemKey)) return

        val job = workScope.launch(ioDispatcher) {
            try {
                val success = try {
                    withContext(NonCancellable) {
                        val resolved = resolveApprovalAction(item, approve)
                        if (resolved) {
                            val systemNotifId = GuardianSupervisionCoordinator
                                .computeSystemNotificationId(item.wardId, item.packageName)
                            cancelSystemNotificationAction(systemNotifId)
                        }
                        resolved
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Timber.tag(TAG).e(e, "Error resolving approval for %s", item.packageName)
                    false
                }

                if (success) {
                    val toastRes = if (approve) {
                        R.string.toast_approval_granted
                    } else {
                        R.string.toast_approval_rejected
                    }
                    _events.send(ApprovalsHubEvent.ShowToastRes(toastRes))
                } else {
                    _events.send(ApprovalsHubEvent.ShowToastRes(R.string.toast_approval_failed))
                }
            } finally {
                releaseInFlightKey(itemKey)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) releaseInFlightKey(itemKey)
        }
    }

    private fun tryAcquireInFlightKey(itemKey: String): Boolean {
        var added = false
        _uiState.update { current ->
            if (current.inFlightApprovalKeys.contains(itemKey)) {
                current
            } else {
                added = true
                current.copy(inFlightApprovalKeys = current.inFlightApprovalKeys + itemKey)
            }
        }
        return added
    }

    private fun releaseInFlightKey(itemKey: String) {
        _uiState.update { it.copy(inFlightApprovalKeys = it.inFlightApprovalKeys - itemKey) }
    }

    private fun isTargetItem(
        pkg: String,
        wardId: String,
        targetPackage: String?,
        targetWardId: String?,
        canonicalTargetWardId: String?
    ): Boolean = pkg == targetPackage && matchesTargetWard(wardId, targetWardId, canonicalTargetWardId)

    private fun isTargetLockItem(
        targetId: String,
        wardId: String,
        targetLockId: String?,
        targetWardId: String?,
        canonicalTargetWardId: String?
    ): Boolean = targetId == targetLockId && matchesTargetWard(wardId, targetWardId, canonicalTargetWardId)

    private fun matchesTargetWard(
        wardId: String,
        targetWardId: String?,
        canonicalTargetWardId: String?
    ): Boolean = targetWardId.isNullOrBlank() || wardId == targetWardId || wardId == canonicalTargetWardId

    @VisibleForTesting
    internal fun addListenerForTesting(registration: ListenerRegistration) {
        synchronized(firestoreListeners) {
            if (isCleared) {
                registration.remove()
            } else {
                firestoreListeners.add(registration)
            }
        }
    }

    private fun detachFirestoreListeners() {
        synchronized(firestoreListeners) {
            for (listener in firestoreListeners) {
                listener.remove()
            }
            firestoreListeners.clear()
        }
    }

    private fun cancelSnapshotJobs() {
        wardSnapshotJobs.values.forEach { it.cancel() }
        wardSnapshotJobs.clear()
    }

    public override fun onCleared() {
        isCleared = true
        listenerGeneration.incrementAndGet()
        loadWardsJob?.cancel()
        loadWardsJob = null
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = null
        cancelSnapshotJobs()
        wardPendingItems.clear()
        wardHistoryItems.clear()
        detachFirestoreListeners()
        super.onCleared()
    }

    companion object {
        private const val TAG = "ApprovalsHubViewModel"
        private const val BUCKET_PENDING = "pending"
        private const val BUCKET_HISTORY = "history"
        private const val BUCKET_UNLOCKS = "unlock_requests"

        fun approvalKey(wardId: String, packageName: String): String = "${wardId}_$packageName"
        fun lockKey(wardId: String, targetId: String): String = "lock_${wardId}_$targetId"
    }
}
