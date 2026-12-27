package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID

/**
 * Outcome of atomically submitting a `PENDING` unlock request document.
 */
sealed interface SubmitRequestOutcome {
    data class Existing(val request: GuardianUnlockRequest) : SubmitRequestOutcome
    data class Submitted(val request: GuardianUnlockRequest) : SubmitRequestOutcome
}

/**
 * Raised when a transactional unlock-request transition sees a conflicting document status.
 */
class UnlockRequestConflictException(
    message: String,
    val actualStatus: UnlockRequestStatus? = null
) : IllegalStateException(message)

/**
 * Abstraction over Firestore operations for `/policies/{wardUid}/unlock_requests/{docId}`,
 * enabling fast pure-JVM testing without Android or Firebase mocking.
 */
interface UnlockRequestRemoteBackend {
    suspend fun getRequest(wardUid: String, docId: String): GuardianUnlockRequest?
    suspend fun setRequest(wardUid: String, docId: String, data: Map<String, Any?>)
    suspend fun updateRequest(wardUid: String, docId: String, updates: Map<String, Any?>)

    suspend fun submitPendingIfInactive(
        wardUid: String,
        docId: String,
        pendingRequest: GuardianUnlockRequest
    ): SubmitRequestOutcome {
        val existing = getRequest(wardUid, docId)
        return if (existing?.status == UnlockRequestStatus.PENDING ||
            existing?.status == UnlockRequestStatus.APPROVED
        ) {
            SubmitRequestOutcome.Existing(existing)
        } else {
            setRequest(wardUid, docId, pendingRequest.toMap())
            SubmitRequestOutcome.Submitted(pendingRequest)
        }
    }

    suspend fun cancelPendingRequest(wardUid: String, docId: String, updatedAtMs: Long) {
        val existing = getRequest(wardUid, docId)
            ?: throw UnlockRequestConflictException("Unlock request does not exist", actualStatus = null)
        if (existing.status != UnlockRequestStatus.PENDING) {
            throw UnlockRequestConflictException(
                "Cannot cancel unlock request in status ${existing.status}",
                actualStatus = existing.status
            )
        }
        updateRequest(
            wardUid = wardUid,
            docId = docId,
            updates = mapOf(
                GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.CANCELLED.wireValue,
                GuardianUnlockRequest.FIELD_UPDATED_AT to updatedAtMs
            )
        )
    }

    suspend fun resolvePendingRequest(wardUid: String, docId: String, updates: Map<String, Any?>) {
        val existing = getRequest(wardUid, docId)
            ?: throw UnlockRequestConflictException("Unlock request does not exist", actualStatus = null)
        if (existing.status != UnlockRequestStatus.PENDING) {
            throw UnlockRequestConflictException(
                "Unlock request is no longer pending (status=${existing.status})",
                actualStatus = existing.status
            )
        }
        updateRequest(wardUid, docId, updates)
    }
}

/**
 * Central repository managing the lifecycle of per-target Guardian Approval unlock requests:
 * Ward submission, cancellation, atomic local grant consumption, and Guardian resolution.
 */
class UnlockRequestRepository @VisibleForTesting internal constructor(
    private val grantStore: GuardianApprovalGrantStore,
    private val lockStore: SelfControlLockStore?,
    @get:VisibleForTesting internal var currentTimeMillisProvider: () -> Long,
    @get:VisibleForTesting internal var currentUidProvider: suspend () -> String,
    @get:VisibleForTesting internal var guardianNameProvider: () -> String,
    @get:VisibleForTesting internal var policyProvider: () -> DevicePolicyBundle,
    @get:VisibleForTesting internal var removeGuardianLockedTargetRemote:
        suspend (wardUid: String, targetId: String, guardianUid: String?, guardianName: String?) -> Boolean,
    @get:VisibleForTesting internal var remoteBackend: UnlockRequestRemoteBackend = FirestoreUnlockRequestBackend(),
    @get:VisibleForTesting internal var nonceGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    constructor(
        context: Context,
        policyRepository: PolicyRepository,
        accountabilityRepository: AccountabilityRepository,
        grantStore: GuardianApprovalGrantStore,
        lockStore: SelfControlLockStore
    ) : this(
        grantStore = grantStore,
        lockStore = lockStore,
        currentTimeMillisProvider = {
            TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
        },
        currentUidProvider = { accountabilityRepository.getOrCreateCurrentUid() },
        guardianNameProvider = { accountabilityRepository.getMyDisplayName() },
        policyProvider = { policyRepository.getCurrentPolicy() },
        removeGuardianLockedTargetRemote = { wardUid, targetId, guardianUid, guardianName ->
            val updated = policyRepository.mergeAndPushRemotePolicyPatch(
                wardUid = wardUid,
                fallbackPolicy = DevicePolicyBundle.defaultPolicy().copy(
                    isSupervised = true,
                    guardianUid = guardianUid,
                    guardianName = guardianName
                ),
                guardianUidFallback = guardianUid,
                guardianNameFallback = guardianName,
                requireRemotePolicy = true
            ) { base ->
                if (targetId in base.guardianLockedTargets) {
                    base.copy(guardianLockedTargets = base.guardianLockedTargets - targetId)
                } else {
                    base
                }
            }
            updated != null
        }
    )

    /**
     * Submits a single-tap `PENDING` unlock request for [targetId].
     * Idempotent when an active `PENDING` or `APPROVED` request already exists on the server.
     */
    suspend fun submitUnlockRequest(
        targetId: String,
        targetLabelAr: String,
        targetLabelEn: String,
        actionSummaryAr: String,
        actionSummaryEn: String
    ): Result<GuardianUnlockRequest> = withContext(Dispatchers.IO) {
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty() || cleanTarget.length > GuardianUnlockRequest.MAX_TARGET_ID_LENGTH) {
            return@withContext Result.failure(IllegalArgumentException("Invalid unlock request targetId"))
        }
        val policy = policyProvider()
        if (!policy.isEffectivelySupervised || policy.guardianUid.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException("Device is not actively supervised"))
        }
        try {
            val wardUid = currentUidProvider().trim()
            if (wardUid.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Missing authenticated ward UID"))
            }
            val docId = UnlockRequestDocId.forTarget(cleanTarget)
            val now = currentTimeMillisProvider()
            val request = GuardianUnlockRequest(
                targetId = cleanTarget,
                wardUid = wardUid,
                actionSummaryAr = actionSummaryAr,
                actionSummaryEn = actionSummaryEn,
                targetLabelAr = targetLabelAr,
                targetLabelEn = targetLabelEn,
                status = UnlockRequestStatus.PENDING,
                requestedAt = now,
                updatedAt = now,
                decidedBy = null,
                decidedAt = null,
                resolutionType = null,
                grantNonce = null,
                grantDurationMs = GuardianApprovalBounds.READY_WINDOW_MS,
                consumedAt = null
            )
            when (val outcome = remoteBackend.submitPendingIfInactive(wardUid, docId, request)) {
                is SubmitRequestOutcome.Existing -> {
                    val existing = outcome.request
                    if (existing.status == UnlockRequestStatus.PENDING) {
                        val requestedAt = existing.requestedAt.takeIf { it > 0L } ?: now
                        grantStore.recordPendingRequest(cleanTarget, requestedAt)
                    } else if (existing.status == UnlockRequestStatus.APPROVED) {
                        val nonce = existing.grantNonce?.trim().orEmpty()
                        if (nonce.isNotEmpty() &&
                            existing.resolutionType != UnlockResolutionType.REMOVE_LOCK &&
                            !grantStore.isNonceConsumed(nonce)
                        ) {
                            grantStore.recordApprovedGrant(
                                targetId = cleanTarget,
                                grantNonce = nonce,
                                grantDurationMs = existing.grantDurationMs,
                                decidedAtMs = existing.decidedAt ?: 0L
                            )
                        }
                    }
                    Result.success(existing)
                }
                is SubmitRequestOutcome.Submitted -> {
                    grantStore.recordPendingRequest(cleanTarget, now)
                    Timber.tag(TAG).i("Submitted unlock request for target=%s", cleanTarget)
                    Result.success(outcome.request)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed submitting unlock request for target=%s", cleanTarget)
            Result.failure(e)
        }
    }

    /**
     * Cancels the Ward's own `PENDING` unlock request for [targetId].
     */
    suspend fun cancelUnlockRequest(targetId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("targetId is blank"))
        }
        try {
            val wardUid = currentUidProvider().trim()
            if (wardUid.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Missing authenticated ward UID"))
            }
            val docId = UnlockRequestDocId.forTarget(cleanTarget)
            val now = currentTimeMillisProvider()
            remoteBackend.cancelPendingRequest(wardUid = wardUid, docId = docId, updatedAtMs = now)
            grantStore.recordCancelled(cleanTarget)
            Timber.tag(TAG).i("Cancelled unlock request for target=%s", cleanTarget)
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed cancelling unlock request for target=%s", cleanTarget)
            Result.failure(e)
        }
    }

    /**
     * Atomically consumes the local approved grant FIRST (guaranteeing offline replay defense),
     * then best-effort transitions the remote Firestore document `APPROVED -> CONSUMED`.
     */
    suspend fun markGrantConsumed(targetId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("targetId is blank"))
        }
        val consumedNonce = grantStore.consumeGrant(cleanTarget)
        if (consumedNonce == null) {
            val currentState = grantStore.getState(cleanTarget)
            return@withContext if (currentState?.requestStatus == UnlockRequestStatus.CONSUMED) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("No active approved grant for $cleanTarget"))
            }
        }
        bestEffortMarkRemoteConsumed(cleanTarget)
        Result.success(Unit)
    }

    private val remoteAckScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Marks an already-locally-handled remote `APPROVED` document (such as `REMOVE_LOCK`) as `CONSUMED`.
     */
    internal suspend fun markRemoteConsumed(targetId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("targetId is blank"))
        }
        bestEffortMarkRemoteConsumed(cleanTarget)
        Result.success(Unit)
    }

    /**
     * Schedules a best-effort remote `APPROVED -> CONSUMED` acknowledgment after local consumption.
     */
    fun scheduleMarkRemoteConsumed(targetId: String) {
        val cleanTarget = targetId.trim()
        if (cleanTarget.isEmpty()) return
        remoteAckScope.launch {
            try {
                bestEffortMarkRemoteConsumed(cleanTarget)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Scheduled remote CONSUMED ack failed for target=%s", cleanTarget)
            }
        }
    }

    private suspend fun bestEffortMarkRemoteConsumed(cleanTarget: String) {
        try {
            val wardUid = currentUidProvider().trim()
            if (wardUid.isEmpty()) return
            val docId = UnlockRequestDocId.forTarget(cleanTarget)
            val now = currentTimeMillisProvider()
            remoteBackend.updateRequest(
                wardUid = wardUid,
                docId = docId,
                updates = mapOf(
                    GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.CONSUMED.wireValue,
                    GuardianUnlockRequest.FIELD_CONSUMED_AT to now,
                    GuardianUnlockRequest.FIELD_UPDATED_AT to now
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Remote CONSUMED ack deferred for target=%s", cleanTarget)
        }
    }

    /**
     * Guardian-side resolution of a ward's `PENDING` unlock request.
     * When [approve] and [removeLock] are both true, also strips [targetId] from the ward's
     * remote `DevicePolicyBundle.guardianLockedTargets`.
     */
    suspend fun resolveUnlockRequest(
        wardUid: String,
        targetId: String,
        approve: Boolean,
        removeLock: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanWard = wardUid.trim()
        val cleanTarget = targetId.trim()
        if (cleanWard.isEmpty() || cleanTarget.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("wardUid and targetId must be non-blank"))
        }
        try {
            val guardianUid = currentUidProvider().trim().ifEmpty { null }
            val guardianName = guardianNameProvider().trim().ifEmpty { "Guardian" }
            val docId = UnlockRequestDocId.forTarget(cleanTarget)
            val now = currentTimeMillisProvider()

            val updates: Map<String, Any?> = if (approve) {
                val resolutionType = if (removeLock) {
                    UnlockResolutionType.REMOVE_LOCK
                } else {
                    UnlockResolutionType.GRANT_ONCE
                }
                val grantNonce = nonceGenerator().trim()
                if (grantNonce.length < GuardianUnlockRequest.MIN_GRANT_NONCE_LENGTH) {
                    return@withContext Result.failure(IllegalStateException("Generated grant nonce is too short"))
                }
                linkedMapOf<String, Any?>(
                    GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.APPROVED.wireValue,
                    GuardianUnlockRequest.FIELD_DECIDED_BY to guardianName,
                    GuardianUnlockRequest.FIELD_DECIDED_AT to now,
                    GuardianUnlockRequest.FIELD_UPDATED_AT to now,
                    GuardianUnlockRequest.FIELD_RESOLUTION_TYPE to resolutionType.wireValue,
                    GuardianUnlockRequest.FIELD_GRANT_NONCE to grantNonce,
                    GuardianUnlockRequest.FIELD_GRANT_DURATION_MS to GuardianApprovalBounds.READY_WINDOW_MS
                ).apply {
                    if (guardianUid != null) put(FIELD_DECIDED_BY_UID, guardianUid)
                }
            } else {
                linkedMapOf<String, Any?>(
                    GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.REJECTED.wireValue,
                    GuardianUnlockRequest.FIELD_DECIDED_BY to guardianName,
                    GuardianUnlockRequest.FIELD_DECIDED_AT to now,
                    GuardianUnlockRequest.FIELD_UPDATED_AT to now,
                    GuardianUnlockRequest.FIELD_RESOLUTION_TYPE to null,
                    GuardianUnlockRequest.FIELD_GRANT_NONCE to null
                ).apply {
                    if (guardianUid != null) put(FIELD_DECIDED_BY_UID, guardianUid)
                }
            }

            var removedFromPolicy = false
            if (approve && removeLock) {
                val preExisting = remoteBackend.getRequest(cleanWard, docId)
                if (preExisting?.status != UnlockRequestStatus.PENDING) {
                    return@withContext Result.failure(
                        UnlockRequestConflictException(
                            "Unlock request is no longer pending (status=${preExisting?.status})",
                            actualStatus = preExisting?.status
                        )
                    )
                }
                removedFromPolicy = removeGuardianLockedTargetRemote(
                    cleanWard,
                    cleanTarget,
                    guardianUid,
                    guardianName
                )
                if (!removedFromPolicy) {
                    Timber.tag(TAG).e("Failed removing target=%s from guardianLockedTargets on ward policy", cleanTarget)
                    return@withContext Result.failure(
                        IllegalStateException("Failed updating ward policy locked targets; request remains pending")
                    )
                }
            }

            try {
                remoteBackend.resolvePendingRequest(cleanWard, docId, updates)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnlockRequestConflictException) {
                if (removedFromPolicy) {
                    Timber.tag(TAG).w(
                        e,
                        "Remote lock was already removed for target=%s, but request changed concurrently (status=%s)",
                        cleanTarget,
                        e.actualStatus
                    )
                    return@withContext Result.failure(
                        UnlockRequestConflictException(
                            "Remote lock was already removed, but the request is no longer pending (status=${e.actualStatus})",
                            actualStatus = e.actualStatus
                        )
                    )
                }
                return@withContext Result.failure(e)
            } catch (e: Exception) {
                if (removedFromPolicy) {
                    Timber.tag(TAG).w(
                        e,
                        "Remote lock was already removed for target=%s; recording approval failed and retrying is safe",
                        cleanTarget
                    )
                    return@withContext Result.failure(
                        IllegalStateException(
                            "Remote lock was already removed, but recording approval failed; retry is safe: ${e.message}",
                            e
                        )
                    )
                }
                throw e
            }

            Timber.tag(TAG).i(
                "Resolved unlock request target=%s approve=%b removeLock=%b",
                cleanTarget,
                approve,
                removeLock
            )
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed resolving unlock request target=%s", cleanTarget)
            Result.failure(e)
        }
    }

    /**
     * Releases any local Guardian Approval lock state on demand (used after supervision teardown).
     */
    fun releaseLocalGuardianLocks() {
        lockStore?.releaseAllGuardianApprovalLocks()
        grantStore.clearAll()
    }

    private class FirestoreUnlockRequestBackend : UnlockRequestRemoteBackend {
        private val firestore: FirebaseFirestore
            get() = FirebaseFirestore.getInstance()

        private fun docRef(wardUid: String, docId: String) =
            firestore.collection(COLLECTION_POLICIES)
                .document(wardUid)
                .collection(COLLECTION_UNLOCK_REQUESTS)
                .document(docId)

        override suspend fun getRequest(wardUid: String, docId: String): GuardianUnlockRequest? {
            val snap = docRef(wardUid, docId).get().await()
            val data = snap?.takeIf { it.exists() }?.data ?: return null
            return GuardianUnlockRequest.fromMap(data, fallbackId = docId)
        }

        override suspend fun setRequest(wardUid: String, docId: String, data: Map<String, Any?>) {
            docRef(wardUid, docId).set(data).await()
        }

        override suspend fun updateRequest(wardUid: String, docId: String, updates: Map<String, Any?>) {
            docRef(wardUid, docId).update(updates).await()
        }

        override suspend fun submitPendingIfInactive(
            wardUid: String,
            docId: String,
            pendingRequest: GuardianUnlockRequest
        ): SubmitRequestOutcome {
            val ref = docRef(wardUid, docId)
            return firestore.runTransaction { tx ->
                val snap = tx.get(ref)
                val existing = snap.takeIf { it.exists() }?.data?.let {
                    GuardianUnlockRequest.fromMap(it, fallbackId = docId)
                }
                if (existing?.status == UnlockRequestStatus.PENDING ||
                    existing?.status == UnlockRequestStatus.APPROVED
                ) {
                    SubmitRequestOutcome.Existing(existing)
                } else {
                    tx.set(ref, pendingRequest.toMap())
                    SubmitRequestOutcome.Submitted(pendingRequest)
                }
            }.await()
        }

        override suspend fun cancelPendingRequest(wardUid: String, docId: String, updatedAtMs: Long) {
            val ref = docRef(wardUid, docId)
            firestore.runTransaction { tx ->
                val snap = tx.get(ref)
                val data = snap.takeIf { it.exists() }?.data
                    ?: throw UnlockRequestConflictException("Unlock request does not exist", actualStatus = null)
                val status = UnlockRequestStatus.fromWireValue(data[GuardianUnlockRequest.FIELD_STATUS] as? String)
                if (status != UnlockRequestStatus.PENDING) {
                    throw UnlockRequestConflictException(
                        "Cannot cancel unlock request in status $status",
                        actualStatus = status
                    )
                }
                tx.update(
                    ref,
                    mapOf(
                        GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.CANCELLED.wireValue,
                        GuardianUnlockRequest.FIELD_UPDATED_AT to updatedAtMs
                    )
                )
            }.await()
        }

        override suspend fun resolvePendingRequest(wardUid: String, docId: String, updates: Map<String, Any?>) {
            val ref = docRef(wardUid, docId)
            firestore.runTransaction { tx ->
                val snap = tx.get(ref)
                val data = snap.takeIf { it.exists() }?.data
                    ?: throw UnlockRequestConflictException("Unlock request does not exist", actualStatus = null)
                val status = UnlockRequestStatus.fromWireValue(data[GuardianUnlockRequest.FIELD_STATUS] as? String)
                if (status != UnlockRequestStatus.PENDING) {
                    throw UnlockRequestConflictException(
                        "Unlock request is no longer pending (status=$status)",
                        actualStatus = status
                    )
                }
                tx.update(ref, updates)
            }.await()
        }
    }

    companion object {
        private const val TAG = "UnlockRequestRepo"
        private const val FIELD_DECIDED_BY_UID = "decidedByUid"
        const val COLLECTION_POLICIES = "policies"
        const val COLLECTION_UNLOCK_REQUESTS = "unlock_requests"
        const val MAX_LIST_LIMIT = 100L
    }
}
