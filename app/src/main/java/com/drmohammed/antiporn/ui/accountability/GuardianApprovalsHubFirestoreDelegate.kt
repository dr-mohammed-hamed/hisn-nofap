package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Firestore real-time snapshot listeners, bucket merging, generation guards,
 * and timeout handling for [GuardianApprovalsHubViewModel].
 */
internal class GuardianApprovalsHubFirestoreDelegate(
    private val workScopeProvider: () -> CoroutineScope,
    private val defaultDispatcherProvider: () -> CoroutineDispatcher,
    private val approvalsLock: Any,
    private val isCleared: () -> Boolean,
    private val currentState: () -> GuardianApprovalsHubUiState,
    private val isTargetApp: (pkg: String, wardId: String, state: GuardianApprovalsHubUiState) -> Boolean,
    private val isTargetLock: (targetId: String, wardId: String, state: GuardianApprovalsHubUiState) -> Boolean
) {
    private val firestoreListeners = mutableListOf<ListenerRegistration>()
    private val attachLock = Any()
    private val wardSnapshotJobs = ConcurrentHashMap<String, Job>()
    private val bucketSnapshotSeq = ConcurrentHashMap<String, AtomicLong>()
    private val wardPendingItems = ConcurrentHashMap<String, List<WardApprovalModel>>()
    private val wardHistoryItems = ConcurrentHashMap<String, List<WardApprovalModel>>()
    private val listenerGeneration = AtomicLong(0L)
    private val timeoutLock = Any()
    @Volatile
    private var loadingTimeoutJob: Job? = null

    fun attachListeners(
        wards: List<PartnerEntity>,
        onApprovalsUpdated: (wardId: String, merged: List<WardApprovalModel>) -> Unit,
        onUnlocksUpdated: (wardId: String, items: List<GuardianApprovalHubItem.LockUnlockItem>) -> Unit,
        onAllBucketsLoaded: () -> Unit
    ) {
        val timeoutGen: Long
        synchronized(attachLock) {
            detachAll()
            if (isCleared()) return
            timeoutGen = listenerGeneration.get()
            synchronized(timeoutLock) {
                loadingTimeoutJob?.cancel()
                loadingTimeoutJob = workScopeProvider().launch {
                    delay(LOADING_TIMEOUT_MS)
                    if (!isCleared() && listenerGeneration.get() == timeoutGen) {
                        onAllBucketsLoaded()
                    }
                }
            }
        }

        val firestore = FirebaseFirestore.getInstance()
        val remainingBuckets = Collections.synchronizedSet(
            wards.flatMap {
                val id = it.id.trim()
                listOf("${id}_$BUCKET_PENDING", "${id}_$BUCKET_HISTORY", "${id}_$BUCKET_UNLOCKS")
            }.toMutableSet()
        )

        fun markBucketResponded(wardId: String, bucketKey: String) {
            if (listenerGeneration.get() != timeoutGen) return
            val allDone = synchronized(remainingBuckets) {
                remainingBuckets.remove("${wardId}_$bucketKey") && remainingBuckets.isEmpty()
            }
            if (allDone) {
                synchronized(timeoutLock) {
                    if (listenerGeneration.get() == timeoutGen) {
                        loadingTimeoutJob?.cancel()
                        loadingTimeoutJob = null
                    }
                }
                onAllBucketsLoaded()
            }
        }

        for (ward in wards) {
            if (isCleared() || listenerGeneration.get() != timeoutGen) break
            val wardId = ward.id.trim()
            if (!isValidFirestoreDocId(wardId)) {
                Timber.tag(TAG).w("Skipping listener attachment for invalid wardId")
                markBucketResponded(wardId, BUCKET_PENDING)
                markBucketResponded(wardId, BUCKET_HISTORY)
                markBucketResponded(wardId, BUCKET_UNLOCKS)
                continue
            }
            val wardName = ward.displayName
            try {
                attachBucketListener(
                    expectedGen = timeoutGen,
                    query = firestore.collection(UnlockRequestRepository.COLLECTION_POLICIES)
                        .document(wardId)
                        .collection(COLLECTION_APPROVALS)
                        .whereEqualTo("status", GuardianApprovalHubItem.STATUS_BUCKET_PENDING)
                        .limit(PENDING_QUERY_LIMIT),
                    wardId = wardId,
                    wardDisplayName = wardName,
                    bucketKey = BUCKET_PENDING,
                    onApprovalsUpdated = onApprovalsUpdated,
                    onErrorOrNull = { markBucketResponded(wardId, BUCKET_PENDING) },
                    onCompleted = { markBucketResponded(wardId, BUCKET_PENDING) }
                )
                attachBucketListener(
                    expectedGen = timeoutGen,
                    query = firestore.collection(UnlockRequestRepository.COLLECTION_POLICIES)
                        .document(wardId)
                        .collection(COLLECTION_APPROVALS)
                        .orderBy("requestedAt", Query.Direction.DESCENDING)
                        .limit(HISTORY_QUERY_LIMIT),
                    wardId = wardId,
                    wardDisplayName = wardName,
                    bucketKey = BUCKET_HISTORY,
                    onApprovalsUpdated = onApprovalsUpdated,
                    onErrorOrNull = { markBucketResponded(wardId, BUCKET_HISTORY) },
                    onCompleted = { markBucketResponded(wardId, BUCKET_HISTORY) }
                )
                attachUnlockRequestListener(
                    expectedGen = timeoutGen,
                    query = firestore.collection(UnlockRequestRepository.COLLECTION_POLICIES)
                        .document(wardId)
                        .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                        .limit(UnlockRequestRepository.MAX_LIST_LIMIT),
                    wardId = wardId,
                    wardDisplayName = wardName,
                    onUnlocksUpdated = onUnlocksUpdated,
                    onErrorOrNull = { markBucketResponded(wardId, BUCKET_UNLOCKS) },
                    onCompleted = { markBucketResponded(wardId, BUCKET_UNLOCKS) }
                )
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed attaching listeners for ward %s", maskId(wardId))
                markBucketResponded(wardId, BUCKET_PENDING)
                markBucketResponded(wardId, BUCKET_HISTORY)
                markBucketResponded(wardId, BUCKET_UNLOCKS)
            }
        }
    }

    private fun attachBucketListener(
        expectedGen: Long,
        query: Query,
        wardId: String,
        wardDisplayName: String,
        bucketKey: String,
        onApprovalsUpdated: (String, List<WardApprovalModel>) -> Unit,
        onErrorOrNull: () -> Unit,
        onCompleted: () -> Unit
    ) = attachSnapshotListener(
        expectedGen = expectedGen, query = query, wardId = wardId, bucketKey = bucketKey,
        onErrorOrNull = onErrorOrNull, onCompleted = onCompleted,
        parse = { docs -> parseApprovalDocuments(docs, wardId, wardDisplayName, currentState()) },
        commit = { parsed ->
            if (bucketKey == BUCKET_PENDING) wardPendingItems[wardId] = parsed
            else wardHistoryItems[wardId] = parsed
            onApprovalsUpdated(wardId, mergeWardBuckets(wardPendingItems[wardId].orEmpty(), wardHistoryItems[wardId].orEmpty()))
        }
    )

    private fun attachUnlockRequestListener(
        expectedGen: Long,
        query: Query,
        wardId: String,
        wardDisplayName: String,
        onUnlocksUpdated: (String, List<GuardianApprovalHubItem.LockUnlockItem>) -> Unit,
        onErrorOrNull: () -> Unit,
        onCompleted: () -> Unit
    ) = attachSnapshotListener(
        expectedGen = expectedGen, query = query, wardId = wardId, bucketKey = BUCKET_UNLOCKS,
        onErrorOrNull = onErrorOrNull, onCompleted = onCompleted,
        parse = { docs -> parseUnlockRequestDocuments(docs, wardId, wardDisplayName, currentState()) },
        commit = { parsed -> onUnlocksUpdated(wardId, parsed) }
    )

    private fun <T> attachSnapshotListener(
        expectedGen: Long,
        query: Query,
        wardId: String,
        bucketKey: String,
        onErrorOrNull: () -> Unit,
        onCompleted: () -> Unit,
        parse: (List<DocumentSnapshot>) -> List<T>,
        commit: (List<T>) -> Unit
    ) {
        if (isCleared() || listenerGeneration.get() != expectedGen) return
        try {
            val listener = query.addSnapshotListener { snapshot, error ->
                if (isCleared() || listenerGeneration.get() != expectedGen) return@addSnapshotListener
                if (error != null) {
                    Timber.tag(TAG).w(error, "Error in %s listener for ward %s", bucketKey, maskId(wardId))
                    onErrorOrNull()
                    return@addSnapshotListener
                }
                if (snapshot == null) { onErrorOrNull(); return@addSnapshotListener }
                if (snapshot.metadata.isFromCache && snapshot.isEmpty) return@addSnapshotListener
                val jobKey = "${wardId}_$bucketKey"
                val seq = bucketSnapshotSeq.computeIfAbsent(jobKey) { AtomicLong(0L) }.incrementAndGet()
                wardSnapshotJobs[jobKey]?.cancel()
                wardSnapshotJobs[jobKey] = workScopeProvider().launch(defaultDispatcherProvider()) {
                    var completedNormally = false
                    try {
                        if (isCleared() || listenerGeneration.get() != expectedGen) return@launch
                        val parsed = parse(snapshot.documents)
                        coroutineContext.ensureActive()
                        var isStale = false
                        synchronized(approvalsLock) {
                            if (isCleared() || listenerGeneration.get() != expectedGen || bucketSnapshotSeq[jobKey]?.get() != seq) {
                                isStale = true
                            } else commit(parsed)
                        }
                        completedNormally = !isStale
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).e(e, "Failed parsing %s snapshot for ward %s", bucketKey, maskId(wardId))
                        completedNormally = true
                    } finally {
                        if (completedNormally) onCompleted()
                    }
                }
            }
            registerListener(listener, expectedGen)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed attaching %s listener for %s", bucketKey, maskId(wardId))
            onErrorOrNull()
        }
    }

    internal fun parseApprovalDocuments(
        documents: List<DocumentSnapshot>,
        wardId: String,
        wardDisplayName: String,
        state: GuardianApprovalsHubUiState
    ): List<WardApprovalModel> {
        val items = mutableListOf<WardApprovalModel>()
        for (doc in documents) {
            try {
                val pkg = doc.getString("packageName")?.takeIf { it.isNotBlank() } ?: doc.id
                if (pkg.isBlank()) continue
                val requestedAt = doc.getLong("requestedAt") ?: doc.getLong("decidedAt") ?: 0L
                items.add(
                    WardApprovalModel(
                        packageName = pkg,
                        appName = doc.getString("appName")?.takeIf { it.isNotBlank() } ?: pkg,
                        wardId = wardId,
                        wardName = wardDisplayName,
                        status = doc.getString("status") ?: GuardianApprovalHubItem.STATUS_BUCKET_PENDING,
                        requestedAt = requestedAt,
                        decidedBy = doc.getString("decidedBy"),
                        decidedAt = doc.getLong("decidedAt"),
                        isHighlighted = isTargetApp(pkg, wardId, state),
                        enforcedStatus = doc.getString("enforcedStatus"),
                        enforcedAt = doc.getLong("enforcedAt")
                    )
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Skipping malformed approval doc %s for ward %s", maskId(doc.id), maskId(wardId))
            }
        }
        return items
    }

    internal fun parseUnlockRequestDocuments(
        documents: List<DocumentSnapshot>,
        wardId: String,
        wardDisplayName: String,
        state: GuardianApprovalsHubUiState
    ): List<GuardianApprovalHubItem.LockUnlockItem> {
        val items = mutableListOf<GuardianApprovalHubItem.LockUnlockItem>()
        for (doc in documents) {
            try {
                val data = doc.data ?: continue
                val parsed = GuardianUnlockRequest.fromMap(data, fallbackId = doc.id) ?: continue
                val normalized = if (parsed.wardUid != wardId) parsed.copy(wardUid = wardId) else parsed
                items.add(
                    GuardianApprovalHubItem.LockUnlockItem(
                        request = normalized,
                        wardName = wardDisplayName,
                        isHighlighted = isTargetLock(normalized.targetId, wardId, state)
                    )
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Skipping malformed unlock request doc %s for ward %s", maskId(doc.id), maskId(wardId))
            }
        }
        return items
    }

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
            if (existing == null || existing.status.equals(GuardianApprovalHubItem.STATUS_BUCKET_PENDING, ignoreCase = true)) {
                byPackage[item.packageName] = item
            }
        }
        return byPackage.values.toList()
    }

    private fun registerListener(listener: ListenerRegistration, expectedGen: Long? = null) {
        synchronized(firestoreListeners) {
            if (isCleared() || (expectedGen != null && listenerGeneration.get() != expectedGen)) {
                listener.remove()
            } else {
                firestoreListeners.add(listener)
            }
        }
    }

    fun addListenerForTesting(registration: ListenerRegistration) {
        registerListener(registration)
    }

    fun cancelTimeoutAndJobs() {
        synchronized(timeoutLock) {
            loadingTimeoutJob?.cancel()
            loadingTimeoutJob = null
        }
        wardSnapshotJobs.values.forEach { it.cancel() }
        wardSnapshotJobs.clear()
    }

    fun resetGenerationAndClearCaches() {
        listenerGeneration.incrementAndGet()
        bucketSnapshotSeq.clear()
        wardPendingItems.clear()
        wardHistoryItems.clear()
    }

    fun detachAll() {
        listenerGeneration.incrementAndGet()
        bucketSnapshotSeq.clear()
        synchronized(firestoreListeners) {
            for (listener in firestoreListeners) listener.remove()
            firestoreListeners.clear()
        }
    }

    companion object {
        private const val TAG = "ApprovalsHubFirestore"
        private const val COLLECTION_APPROVALS = "approvals"
        private const val BUCKET_PENDING = "pending"
        private const val BUCKET_HISTORY = "history"
        private const val BUCKET_UNLOCKS = "unlock_requests"
        private const val PENDING_QUERY_LIMIT = 100L
        private const val HISTORY_QUERY_LIMIT = 200L
        private const val LOADING_TIMEOUT_MS = 3_000L

        private const val MAX_FIRESTORE_DOC_ID_BYTES = 1_500
        private val RESERVED_DOC_ID_REGEX = Regex("^__.*__$")

        internal fun isValidFirestoreDocId(id: String): Boolean =
            id.isNotBlank() &&
                !id.contains('/') &&
                id != "." &&
                id != ".." &&
                !RESERVED_DOC_ID_REGEX.matches(id) &&
                id.toByteArray(Charsets.UTF_8).size <= MAX_FIRESTORE_DOC_ID_BYTES

        private fun maskId(id: String): String = AiTelemetryReporter.maskIdentifier(id)
    }
}
