package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Ward-side real-time Firestore listener for `/policies/{myUid}/unlock_requests`.
 *
 * Strictly enforces Zero-Cloud by Default: never attaches unless cloud sync is enabled
 * AND the device has an active supervisor (`policy.isEffectivelySupervised && !policy.guardianUid.isNullOrBlank()`).
 */
class UnlockRequestSyncBridge(
    context: Context,
    private val policyRepository: PolicyRepository,
    private val grantStore: GuardianApprovalGrantStore,
    private val lockStore: SelfControlLockStore,
    private val unlockRequestRepository: UnlockRequestRepository,
    private val notificationManager: AppNotificationManager
) {
    private val appContext = context.applicationContext ?: context
    private val listenerLock = Any()
    private val snapshotMutex = Mutex()
    private val listenerGeneration = AtomicLong(0L)

    @Volatile
    private var listenerRegistration: ListenerRegistration? = null

    @Volatile
    private var attachedUid: String? = null

    @VisibleForTesting
    internal var syncScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @VisibleForTesting
    internal var isCloudSyncEnabledProvider: () -> Boolean = {
        CloudSyncManager.isCloudSyncEnabled(appContext)
    }

    @VisibleForTesting
    internal var policyProvider: () -> DevicePolicyBundle = {
        policyRepository.getCurrentPolicy()
    }

    @VisibleForTesting
    internal var currentUidProvider: () -> String? = {
        runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: runCatching { AccountabilityRepository.getInstance(appContext).getCachedUid() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
    }

    @VisibleForTesting
    internal var firestoreProvider: () -> FirebaseFirestore = {
        FirebaseFirestore.getInstance()
    }

    @VisibleForTesting
    internal var stringProvider: (Int, Array<out Any>) -> String = { resId, args ->
        val localized = appContext.withAppLocale()
        if (args.isEmpty()) localized.getString(resId) else localized.getString(resId, *args)
    }

    @VisibleForTesting
    internal var languageProvider: () -> String = {
        val locales = appContext.withAppLocale().resources.configuration.locales
        if (locales.size() > 0) locales[0].language else "ar"
    }

    @VisibleForTesting
    internal var trustedTimeProvider: () -> Long = {
        TrustedTimeProvider.currentTimeMillis(appContext)
    }

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = {
        SystemClock.elapsedRealtime()
    }

    fun startIfEligible() {
        reconcile(policyProvider())
    }

    fun reconcile(policy: DevicePolicyBundle) {
        val eligible = isCloudSyncEnabledProvider() &&
            policy.isEffectivelySupervised &&
            !policy.guardianUid.isNullOrBlank()
        if (!eligible) {
            stop()
            return
        }
        val uid = currentUidProvider()?.trim().orEmpty()
        if (uid.isEmpty()) {
            Timber.tag(TAG).d("Deferring UnlockRequestSyncBridge attach: no ward UID available yet")
            return
        }
        attach(uid)
    }

    fun stop() {
        synchronized(listenerLock) {
            listenerGeneration.incrementAndGet()
            listenerRegistration?.remove()
            listenerRegistration = null
            attachedUid = null
        }
        Timber.tag(TAG).d("Stopped UnlockRequestSyncBridge listener")
    }

    private fun attach(uid: String) {
        val gen = synchronized(listenerLock) {
            if (!isCloudSyncEnabledProvider()) return
            if (listenerRegistration != null && attachedUid == uid) return
            listenerRegistration?.remove()
            listenerRegistration = null
            attachedUid = uid
            listenerGeneration.incrementAndGet()
        }
        try {
            val registration = firestoreProvider()
                .collection(UnlockRequestRepository.COLLECTION_POLICIES)
                .document(uid)
                .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                .limit(UnlockRequestRepository.MAX_LIST_LIMIT)
                .addSnapshotListener { snapshot, error ->
                    if (gen != listenerGeneration.get() || !isCloudSyncEnabledProvider()) {
                        return@addSnapshotListener
                    }
                    if (error != null) {
                        Timber.tag(TAG).w("UnlockRequestSyncBridge snapshot error: %s", error.message)
                        return@addSnapshotListener
                    }
                    val changes = snapshot?.documentChanges ?: return@addSnapshotListener
                    syncScope.launch {
                        snapshotMutex.withLock {
                            if (gen != listenerGeneration.get() || !isCloudSyncEnabledProvider()) {
                                return@withLock
                            }
                            for (change in changes) {
                                try {
                                    processUnlockRequestDocument(
                                        docId = change.document.id,
                                        data = change.document.data,
                                        isRemoved = change.type == DocumentChange.Type.REMOVED
                                    )
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    Timber.tag(TAG).w(e, "Failed processing unlock request doc=%s", change.document.id)
                                }
                            }
                        }
                    }
                }
            synchronized(listenerLock) {
                if (gen != listenerGeneration.get() || !isCloudSyncEnabledProvider()) {
                    registration.remove()
                    return
                }
                listenerRegistration = registration
            }
            Timber.tag(TAG).i("Attached UnlockRequestSyncBridge listener")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed attaching UnlockRequestSyncBridge listener")
        }
    }

    @VisibleForTesting
    internal suspend fun processUnlockRequestDocument(
        docId: String,
        data: Map<String, Any?>,
        isRemoved: Boolean = false
    ) {
        val req = GuardianUnlockRequest.fromMap(data, fallbackId = docId) ?: return
        if (!req.isValid()) {
            Timber.tag(TAG).w("Ignoring invalid unlock request document docId=%s", docId)
            return
        }
        val expectedUid = (attachedUid ?: currentUidProvider())?.trim().orEmpty()
        if (expectedUid.isEmpty() || req.wardUid != expectedUid) {
            Timber.tag(TAG).w("Ignoring unlock request doc=%s due to wardUid mismatch", docId)
            return
        }
        val expectedDocId = UnlockRequestDocId.forTarget(req.targetId)
        if (docId != expectedDocId) {
            Timber.tag(TAG).w(
                "Ignoring unlock request doc=%s due to targetId hash mismatch (expected=%s)",
                docId,
                expectedDocId
            )
            return
        }
        if (isRemoved) {
            val removed = grantStore.consumeAndClearIfMatches(req.targetId, req.grantNonce)
            if (!removed && grantStore.getState(req.targetId)?.requestStatus == UnlockRequestStatus.APPROVED) {
                Timber.tag(TAG).w("Failed atomically consuming/clearing removed grant for target=%s", req.targetId)
            }
            return
        }

        val targetLabel = resolveLocalizedLabel(req)
        when (req.status) {
            UnlockRequestStatus.APPROVED -> handleApproved(req, targetLabel)
            UnlockRequestStatus.REJECTED -> handleRejected(req, targetLabel)
            UnlockRequestStatus.PENDING -> {
                if (grantStore.getState(req.targetId)?.requestStatus != UnlockRequestStatus.PENDING) {
                    grantStore.recordPendingRequest(req.targetId, req.requestedAt)
                }
            }
            UnlockRequestStatus.CANCELLED -> {
                val cancelled = grantStore.consumeAndCancelIfMatches(req.targetId, req.grantNonce)
                if (!cancelled && grantStore.getState(req.targetId)?.requestStatus == UnlockRequestStatus.APPROVED) {
                    Timber.tag(TAG).w("Failed atomically consuming/cancelling grant for target=%s", req.targetId)
                }
            }
            UnlockRequestStatus.CONSUMED -> {
                val cleared = grantStore.consumeAndClearIfMatches(req.targetId, req.grantNonce)
                if (!cleared && grantStore.getState(req.targetId)?.requestStatus == UnlockRequestStatus.APPROVED) {
                    Timber.tag(TAG).w("Failed atomically consuming/clearing grant for target=%s", req.targetId)
                }
            }
        }
    }

    private suspend fun handleApproved(req: GuardianUnlockRequest, targetLabel: String) {
        val nonce = req.grantNonce?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (grantStore.isNonceConsumed(nonce)) return

        if (req.resolutionType == UnlockResolutionType.REMOVE_LOCK) {
            val removed = lockStore.removeGuardianApprovalLockByGuardian(req.targetId)
            val stillLocallyLocked =
                SelfControlLockType.GUARDIAN_APPROVAL in lockStore.getRuleFor(req.targetId).activeLocks
            if (!removed && stillLocallyLocked) {
                Timber.tag(TAG).e(
                    "Failed removing local guardian lock for target=%s; deferring nonce consumption for retry",
                    req.targetId
                )
                return
            }
            val consumed = grantStore.recordAndConsumeRemovedGrant(
                targetId = req.targetId,
                grantNonce = nonce,
                decidedAtMs = req.decidedAt ?: 0L,
                nowTrustedMs = trustedTimeProvider(),
                nowElapsedMs = elapsedRealtimeProvider()
            )
            if (!consumed) {
                Timber.tag(TAG).w(
                    "Failed recording consumed REMOVE_LOCK grant for target=%s; deferring ack for retry",
                    req.targetId
                )
                return
            }
            unlockRequestRepository.markRemoteConsumed(req.targetId)
            postWardNotification(
                dedupKey = "ward_unlock_removed_${req.targetId}_$nonce",
                targetId = req.targetId,
                title = formatStr(R.string.notif_ward_unlock_removed_title),
                message = formatStr(R.string.notif_ward_unlock_removed_desc, targetLabel)
            )
        } else {
            val recorded = grantStore.recordApprovedGrant(
                targetId = req.targetId,
                grantNonce = nonce,
                grantDurationMs = req.grantDurationMs,
                decidedAtMs = req.decidedAt ?: 0L
            )
            if (!recorded) return
            postWardNotification(
                dedupKey = "ward_unlock_approved_${req.targetId}_$nonce",
                targetId = req.targetId,
                title = formatStr(R.string.notif_ward_unlock_approved_title),
                message = formatStr(R.string.notif_ward_unlock_approved_desc, targetLabel)
            )
        }
    }

    private fun handleRejected(req: GuardianUnlockRequest, targetLabel: String) {
        val decidedAt = (req.decidedAt ?: 0L).coerceAtLeast(0L)
        val existing = grantStore.getState(req.targetId)
        if (existing?.requestStatus == UnlockRequestStatus.APPROVED && decidedAt <= existing.decidedAtMs) {
            Timber.tag(TAG).w(
                "Ignoring stale REJECTED unlock decision for target=%s (rejectedAt=%s <= approvedAt=%s)",
                req.targetId,
                decidedAt.toString(),
                existing.decidedAtMs.toString()
            )
            return
        }
        val alreadyNotified = existing?.requestStatus == UnlockRequestStatus.REJECTED &&
            decidedAt <= existing.decidedAtMs
        if (alreadyNotified) return

        grantStore.recordRejected(req.targetId, decidedAt)
        postWardNotification(
            dedupKey = "ward_unlock_rejected_${req.targetId}_$decidedAt",
            targetId = req.targetId,
            title = formatStr(R.string.notif_ward_unlock_rejected_title),
            message = formatStr(R.string.notif_ward_unlock_rejected_desc, targetLabel)
        )
    }

    private fun postWardNotification(
        dedupKey: String,
        targetId: String,
        title: String,
        message: String
    ) {
        val notifId = NotificationRegistry.EVENT_WARD_LOCK_UNLOCK_DECISION_ID +
            ((targetId.hashCode() and 0x7FFFFFFF) % 500)
        notificationManager.postEventNotification(
            category = NotificationCategory.GUARDIAN,
            title = title,
            message = message,
            dedupKey = dedupKey,
            cooldownMs = 0L,
            actionType = NotificationActionType.NONE,
            actionPayload = null,
            systemNotificationId = notifId,
            channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
            postSystemNotification = true,
            importance = 2
        )
    }

    private fun resolveLocalizedLabel(req: GuardianUnlockRequest): String {
        val isEnglish = languageProvider().startsWith("en", ignoreCase = true)
        return if (isEnglish) {
            req.targetLabelEn.ifBlank { req.targetLabelAr.ifBlank { req.targetId } }
        } else {
            req.targetLabelAr.ifBlank { req.targetLabelEn.ifBlank { req.targetId } }
        }
    }

    private fun formatStr(resId: Int, vararg args: Any): String = stringProvider(resId, args)

    companion object {
        private const val TAG = "UnlockReqSyncBridge"
    }
}
