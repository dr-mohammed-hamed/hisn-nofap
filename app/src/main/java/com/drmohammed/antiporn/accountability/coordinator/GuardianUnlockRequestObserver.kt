package com.drmohammed.antiporn.accountability.coordinator

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.notification.repository.NotificationRepository
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages `/policies/{wardUid}/unlock_requests` real-time listeners for [GuardianSupervisionCoordinator].
 * Posts status bar + in-app notifications for pending unlock requests and clears alerts when resolved.
 */
class GuardianUnlockRequestObserver(
    context: Context,
    private val notificationManager: AppNotificationManager,
    private val notificationRepository: NotificationRepository
) {
    private val appContext = context.applicationContext ?: context
    private val attachLock = Any()
    private val nextGeneration = AtomicLong(0L)
    private val listenerGenerations = ConcurrentHashMap<String, Long>()
    private val listeners = ConcurrentHashMap<String, ListenerRegistration>()
    private val wardMutexes = ConcurrentHashMap<String, Mutex>()
    private val countLock = Any()

    private val _pendingCountsByWard = MutableStateFlow<Map<String, Int>>(emptyMap())
    val pendingCountsByWardFlow: StateFlow<Map<String, Int>> = _pendingCountsByWard.asStateFlow()

    @Volatile
    @VisibleForTesting
    internal var firestoreProvider: () -> FirebaseFirestore = { FirebaseFirestore.getInstance() }

    @Volatile
    @VisibleForTesting
    internal var observerScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    @VisibleForTesting
    internal var isActiveProvider: () -> Boolean = { true }

    internal var onPendingCountChanged: ((wardUid: String, count: Int) -> Unit)? = null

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

    fun attach(wardUid: String, wardName: String) {
        if (wardUid.isBlank()) return
        val generation = synchronized(attachLock) {
            if (listenerGenerations.containsKey(wardUid)) return
            val gen = nextGeneration.incrementAndGet()
            listenerGenerations[wardUid] = gen
            gen
        }
        val maskedUid = AiTelemetryReporter.maskIdentifier(wardUid)
        try {
            val registration = firestoreProvider()
                .collection(UnlockRequestRepository.COLLECTION_POLICIES)
                .document(wardUid)
                .collection(UnlockRequestRepository.COLLECTION_UNLOCK_REQUESTS)
                .limit(UnlockRequestRepository.MAX_LIST_LIMIT)
                .addSnapshotListener { snapshot, error ->
                    if (!isActiveProvider() || listenerGenerations[wardUid] != generation) return@addSnapshotListener
                    if (error != null) {
                        Timber.tag(TAG).w("unlock_requests snapshot error for ward=%s: %s", maskedUid, error.message)
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    observerScope.launch {
                        val mutex = wardMutexes.computeIfAbsent(wardUid) { Mutex() }
                        mutex.withLock {
                            if (!isActiveProvider() || listenerGenerations[wardUid] != generation) return@withLock
                            val pendingCount = snapshot.documents.count { doc ->
                                UnlockRequestStatus.fromWireValue(doc.getString(GuardianUnlockRequest.FIELD_STATUS)) ==
                                    UnlockRequestStatus.PENDING
                            }
                            updatePendingCount(wardUid, pendingCount, generation)
                            for (change in snapshot.documentChanges) {
                                try {
                                    processDocumentChange(
                                        wardUid = wardUid,
                                        wardName = wardName,
                                        docId = change.document.id,
                                        data = change.document.data,
                                        isRemoved = change.type == DocumentChange.Type.REMOVED
                                    )
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    Timber.tag(TAG).w(e, "Failed handling unlock request doc=%s for ward=%s", change.document.id, maskedUid)
                                }
                            }
                        }
                    }
                }
            val shouldKeep = synchronized(attachLock) {
                if (listenerGenerations[wardUid] == generation) {
                    listeners[wardUid] = registration
                    true
                } else {
                    false
                }
            }
            if (!shouldKeep) {
                runCatching { registration.remove() }.onFailure {
                    Timber.tag(TAG).w(it, "Failed removing stale mid-attach unlock_requests listener")
                }
            } else {
                Timber.tag(TAG).i("Attached unlock_requests observer for ward=%s", maskedUid)
            }
        } catch (e: Exception) {
            synchronized(attachLock) {
                if (listenerGenerations[wardUid] == generation) {
                    listenerGenerations.remove(wardUid)
                    listeners.remove(wardUid)
                }
            }
            Timber.tag(TAG).e(e, "Failed attaching unlock_requests observer for ward=%s", maskedUid)
        }
    }

    fun detach(wardUid: String) {
        val reg = synchronized(attachLock) {
            listenerGenerations.remove(wardUid)
            listeners.remove(wardUid)
        }
        reg?.let {
            runCatching { it.remove() }.onFailure { e ->
                Timber.tag(TAG).w(e, "Failed removing unlock_requests listener")
            }
        }
        wardMutexes.remove(wardUid)
        removePendingCount(wardUid)
    }

    fun pruneInactive(activeWardUids: Set<String>) {
        val removedEntries = synchronized(attachLock) {
            val inactiveKeys = listenerGenerations.keys.filter { it !in activeWardUids }
            inactiveKeys.map { key ->
                listenerGenerations.remove(key)
                key to listeners.remove(key)
            }
        }
        for ((key, reg) in removedEntries) {
            reg?.let {
                runCatching { it.remove() }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Failed pruning unlock_requests listener")
                }
            }
            wardMutexes.remove(key)
            removePendingCount(key)
        }
    }

    fun detachAll() {
        val registrations = synchronized(attachLock) {
            val snapshot = listeners.values.toList()
            listenerGenerations.clear()
            listeners.clear()
            snapshot
        }
        for (reg in registrations) {
            runCatching { reg.remove() }.onFailure {
                Timber.tag(TAG).w(it, "Failed detaching unlock_requests listener")
            }
        }
        wardMutexes.clear()
        synchronized(countLock) {
            val previousKeys = _pendingCountsByWard.value.keys.toList()
            _pendingCountsByWard.value = emptyMap()
            previousKeys.forEach { onPendingCountChanged?.invoke(it, 0) }
        }
    }

    @VisibleForTesting
    internal suspend fun processDocumentChange(
        wardUid: String,
        wardName: String,
        docId: String,
        data: Map<String, Any?>,
        isRemoved: Boolean = false
    ) {
        val req = GuardianUnlockRequest.fromMap(data, fallbackId = docId) ?: return
        if (req.wardUid != wardUid || UnlockRequestDocId.forTarget(req.targetId) != docId) {
            Timber.tag(TAG).w(
                "Ignoring mismatched unlock request doc=%s for ward=%s",
                docId,
                AiTelemetryReporter.maskIdentifier(wardUid)
            )
            return
        }
        val dedupKey = "guardian_lock_req_${wardUid}_$docId"
        val systemNotifId = computeSystemNotificationId(wardUid, docId)
        val actionPayload = "lock|$wardUid|${req.targetId}"

        if (!isRemoved && req.status == UnlockRequestStatus.PENDING) {
            val summary = resolveLocalizedSummary(req)
            notificationManager.postEventNotification(
                category = NotificationCategory.APPROVALS,
                title = formatStr(R.string.notif_guardian_unlock_req_title),
                message = formatStr(R.string.notif_guardian_unlock_req_desc, wardName, summary),
                dedupKey = dedupKey,
                cooldownMs = 10 * 60 * 1000L,
                actionType = NotificationActionType.OPEN_APPROVALS_HUB,
                actionPayload = actionPayload,
                systemNotificationId = systemNotifId,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 2
            )
            return
        }

        notificationManager.cancelSystemNotification(systemNotifId)
        updateResolvedInAppNotification(dedupKey, req.status, isRemoved, actionPayload)
    }

    private suspend fun updateResolvedInAppNotification(
        dedupKey: String,
        status: UnlockRequestStatus,
        isRemoved: Boolean,
        actionPayload: String
    ) {
        val existing = notificationRepository.getNotificationByDedupKey(dedupKey) ?: return
        val suffixResId = when {
            isRemoved || status == UnlockRequestStatus.CANCELLED -> R.string.notif_ward_unlock_status_cancelled
            status == UnlockRequestStatus.APPROVED -> R.string.notif_ward_unlock_status_approved
            status == UnlockRequestStatus.CONSUMED -> R.string.notif_ward_unlock_status_consumed
            status == UnlockRequestStatus.REJECTED -> R.string.notif_ward_unlock_status_rejected
            else -> return
        }
        val suffix = "(${formatStr(suffixResId)})"
        val updatedTitle = if (existing.title.contains(suffix)) existing.title else "${existing.title} $suffix"
        if (existing.title == updatedTitle && existing.isRead && existing.actionPayload == actionPayload) return
        notificationRepository.saveNotification(
            existing.copy(
                title = updatedTitle,
                actionType = NotificationActionType.OPEN_APPROVALS_HUB,
                actionPayload = existing.actionPayload?.takeIf { it.isNotBlank() } ?: actionPayload,
                isRead = true
            ),
            cooldownMs = 0L
        )
    }

    private fun updatePendingCount(wardUid: String, count: Int, generation: Long) {
        val normalized = count.coerceAtLeast(0)
        synchronized(countLock) {
            if (listenerGenerations[wardUid] != generation) return
            val updated = _pendingCountsByWard.value.toMutableMap()
            if (normalized == 0) updated.remove(wardUid) else updated[wardUid] = normalized
            _pendingCountsByWard.value = updated
            onPendingCountChanged?.invoke(wardUid, normalized)
        }
    }

    private fun removePendingCount(wardUid: String) {
        synchronized(countLock) {
            val updated = _pendingCountsByWard.value.toMutableMap()
            val removed = updated.remove(wardUid) != null
            if (removed) {
                _pendingCountsByWard.value = updated
                onPendingCountChanged?.invoke(wardUid, 0)
            }
        }
    }

    private fun resolveLocalizedSummary(req: GuardianUnlockRequest): String {
        val isEnglish = languageProvider().startsWith("en", ignoreCase = true)
        return if (isEnglish) {
            req.actionSummaryEn.ifBlank { req.targetLabelEn.ifBlank { req.actionSummaryAr.ifBlank { req.targetId } } }
        } else {
            req.actionSummaryAr.ifBlank { req.targetLabelAr.ifBlank { req.actionSummaryEn.ifBlank { req.targetId } } }
        }
    }

    private fun formatStr(resId: Int, vararg args: Any): String = stringProvider(resId, args)

    companion object {
        private const val TAG = "GuardianUnlockObserver"

        private const val LOCK_UNLOCK_NOTIF_BASE_ID =
            com.drmohammed.antiporn.notification.registry.NotificationRegistry.EVENT_GUARDIAN_LOCK_UNLOCK_REQ_ID
        private const val LOCK_UNLOCK_NOTIF_RANGE = 500

        fun computeSystemNotificationId(wardUid: String, docId: String): Int {
            val offset = ((wardUid + "_" + docId).hashCode() and 0x7FFFFFFF) % LOCK_UNLOCK_NOTIF_RANGE
            return LOCK_UNLOCK_NOTIF_BASE_ID + offset
        }
    }
}
