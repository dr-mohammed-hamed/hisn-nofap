package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.core.content.edit
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.Locale

/**
 * Coordinates remote Guardian immediate teardown execution, remote self-control QR reset,
 * and idempotent retry gating so [PolicyRepository] remains focused and modular.
 */
internal class RemoteTeardownHandler(
    private val appContext: Context,
    private val executeTeardown: suspend (Long) -> Result<Unit> = { requestedAt ->
        DeviceOwnerTeardownManager.executeGuardianAuthorizedTeardown(appContext, requestedAt)
    },
    private val onTeardownCompletedNotify: (Long) -> Unit = { requestedAt ->
        AppNotificationManager.getInstance(appContext).postEventNotification(
            category = NotificationCategory.GUARDIAN,
            title = appContext.getString(R.string.notif_ward_remote_teardown_completed_title),
            message = appContext.getString(R.string.notif_ward_remote_teardown_completed_msg),
            dedupKey = "ward_teardown_done_$requestedAt",
            cooldownMs = 0L,
            actionType = NotificationActionType.NONE,
            actionPayload = null,
            systemNotificationId = NotificationRegistry.EVENT_WARD_TEARDOWN_COMPLETED_ID,
            channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
            postSystemNotification = true,
            importance = 3
        )
    }
) {
    private val remoteTeardownMutex = Mutex()

    suspend fun checkAndExecutePendingGuardianTeardown(cloudPolicy: DevicePolicyBundle): Boolean {
        return remoteTeardownMutex.withLock {
            val prefs = appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
            val lastProcessed = prefs.getLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_TEARDOWN_AT, 0L)
            if (!shouldExecuteGuardianTeardown(cloudPolicy, lastProcessed)) {
                return@withLock false
            }
            val requestedAt = cloudPolicy.remoteTeardownRequestedAt ?: return@withLock false
            Timber.tag(TAG).w("[GuardianTeardown] Detected guardian immediate teardown request (requestedAt=%d). Executing...", requestedAt)
            val result = executeTeardown(requestedAt)
            if (result.isSuccess) {
                prefs.edit(commit = true) { putLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_TEARDOWN_AT, requestedAt) }
                try {
                    onTeardownCompletedNotify(requestedAt)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed posting ward teardown completion notification")
                }
                true
            } else {
                Timber.tag(TAG).w(
                    result.exceptionOrNull(),
                    "[GuardianTeardown] Execution deferred/failed and will retry: %s",
                    result.exceptionOrNull()?.message
                )
                false
            }
        }
    }

    suspend fun retryPendingGuardianTeardownIfNeeded(currentPolicy: DevicePolicyBundle): Boolean {
        val prefs = appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val lastProcessed = prefs.getLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_TEARDOWN_AT, 0L)
        if (!shouldExecuteGuardianTeardown(currentPolicy, lastProcessed)) {
            return false
        }
        return checkAndExecutePendingGuardianTeardown(currentPolicy)
    }

    @Synchronized
    fun checkAndApplyRemoteSelfControlReset(policy: DevicePolicyBundle) {
        if (!policy.isSupervised || policy.guardianUid.isNullOrBlank()) return
        val remoteResetAt = policy.remoteSelfControlResetRequestedAt ?: return
        if (remoteResetAt <= 0L) return
        val prefs = appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val lastProcessed = prefs.getLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_RESET_AT, 0L)
        if (remoteResetAt > lastProcessed) {
            val rawTarget = policy.remoteSelfControlResetTarget?.trim()
            val isResetAll =
                rawTarget.isNullOrBlank() ||
                rawTarget.equals(DevicePolicyBundle.REMOTE_LOCK_RESET_ALL, ignoreCase = true)
            val targetType = if (isResetAll) null else SelfControlLockType.fromKey(rawTarget.trim().lowercase(Locale.ROOT))
            if (!isResetAll && targetType == null) {
                Timber.tag(TAG).w("Ignoring remote Self-Control reset with unrecognized target: %s", rawTarget)
                prefs.edit(commit = true) { putLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_RESET_AT, remoteResetAt) }
                return
            }
            Timber.tag(TAG).i(
                "[SelfControlDiag] Executing remote Self-Control lock reset requested at %d (target=%s)",
                remoteResetAt,
                targetType?.storageKey ?: DevicePolicyBundle.REMOTE_LOCK_RESET_ALL
            )
            val lockStore = org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                ?: com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore(
                    appContext,
                    com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs(appContext)
                )
            if (targetType != null) {
                lockStore.forceClearLock(targetType)
            } else {
                lockStore.clearAllLocks()
            }
            prefs.edit(commit = true) { putLong(PolicyRepository.KEY_LAST_PROCESSED_REMOTE_RESET_AT, remoteResetAt) }
            val notificationMsg = if (targetType != null) {
                appContext.getString(
                    R.string.notif_self_control_single_lock_reset_by_guardian_msg,
                    resolveLockDisplayName(appContext, targetType)
                )
            } else {
                appContext.getString(R.string.notif_self_control_qr_reset_by_guardian_msg)
            }
            try {
                AppNotificationManager.getInstance(appContext).postEventNotification(
                    category = NotificationCategory.SYSTEM,
                    title = appContext.getString(R.string.notif_self_control_qr_reset_by_guardian_title),
                    message = notificationMsg,
                    dedupKey = "qr_reset_$remoteResetAt",
                    cooldownMs = 0L,
                    actionType = NotificationActionType.NONE,
                    actionPayload = null,
                    systemNotificationId = NotificationRegistry.EVENT_WARD_REQUEST_ID,
                    channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                    postSystemNotification = true,
                    importance = 2
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed posting lock reset notification")
            }
        }
    }

    private fun resolveLockDisplayName(context: Context, type: SelfControlLockType): String = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> context.getString(R.string.lock_name_timelock)
        SelfControlLockType.DELAYED_UNLOCK -> context.getString(R.string.lock_name_delayed_unlock)
        SelfControlLockType.WILLPOWER_WINDOW -> context.getString(R.string.lock_name_willpower)
        SelfControlLockType.CHARGER -> context.getString(R.string.lock_name_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_name_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(R.string.lock_name_secret_code)
        SelfControlLockType.NFC_TAG -> context.getString(R.string.lock_name_nfc)
        SelfControlLockType.QR_CODE -> context.getString(R.string.lock_name_qr)
        SelfControlLockType.GUARDIAN_APPROVAL -> context.getString(R.string.lock_name_guardian_approval)
    }

    companion object {
        private const val TAG = "AntiPorn_PolicyRepo"

        fun shouldExecuteGuardianTeardown(
            cloudPolicy: DevicePolicyBundle,
            lastProcessedRequestedAt: Long
        ): Boolean {
            val requestedAt = cloudPolicy.remoteTeardownRequestedAt ?: return false
            if (requestedAt <= 0L || requestedAt <= lastProcessedRequestedAt) return false
            if (!cloudPolicy.isSupervised || cloudPolicy.guardianUid.isNullOrBlank()) return false
            return cloudPolicy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_PENDING
        }
    }
}
