package com.drmohammed.antiporn.ui.control.gate.engine

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsActivity
import timber.log.Timber

/**
 * Local notification worker fired when an Emergency Recovery countdown completes.
 * Re-validates live state before notifying so sleep/offline drift is safely rescheduled
 * and cancelled/completed requests remain silent.
 */
class EmergencyRecoveryReadyWorker(
    appContext: Context,
    params: WorkerParameters,
    private val lockStore: SelfControlLockStore,
    private val appNotificationManager: AppNotificationManager
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val rawType = inputData.getString(KEY_LOCK_TYPE).orEmpty()
        val type = SelfControlLockType.fromKey(rawType)
        if (type == null || !type.supportsEmergencyDelay) return Result.success()

        if (!lockStore.isEmergencyRecoveryRequested(type)) return Result.success()

        return if (!lockStore.isEmergencyRecoveryElapsed(type)) {
            val remainingMs = lockStore.getEmergencyRecoveryRemainingMs(type)
            EmergencyRecoveryNotificationScheduler.rescheduleFromWorker(
                applicationContext,
                type,
                remainingMs
            )
            Result.success()
        } else {
            val token = lockStore.getEmergencyRecoveryRequestToken(type)
            if (token == null || !EmergencyRecoveryNotificationScheduler.isTokenNotified(applicationContext, type, token)) {
                val posted = postReadyNotification(type, expectedToken = token)
                if (posted && token != null && lockStore.getEmergencyRecoveryRequestToken(type) == token) {
                    EmergencyRecoveryNotificationScheduler.markTokenNotified(applicationContext, type, token)
                }
            }
            Result.success()
        }
    }

    private fun postReadyNotification(type: SelfControlLockType, expectedToken: String?): Boolean {
        appNotificationManager.ensureChannelsCreated()

        if (!appNotificationManager.canPostNotification()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        val liveToken = lockStore.getEmergencyRecoveryRequestToken(type)
        if (!lockStore.isEmergencyRecoveryRequested(type) ||
            !lockStore.isEmergencyRecoveryElapsed(type) ||
            (expectedToken != null && liveToken != expectedToken) ||
            (liveToken != null && EmergencyRecoveryNotificationScheduler.isTokenNotified(applicationContext, type, liveToken))
        ) {
            return false
        }

        val notificationId = computeNotificationId(type)
        val lockName = LockTargetLabelResolver.resolveLockTypeName(applicationContext, type)
        val openIntent = Intent(applicationContext, SelfControlLockSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(SelfControlLockSettingsActivity.EXTRA_FOCUS_EMERGENCY_TYPE, type.storageKey)
        }
        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = applicationContext.getString(R.string.notif_emergency_recovery_ready_title)
        val body = applicationContext.getString(R.string.notif_emergency_recovery_ready_body, lockName)

        val notification = NotificationCompat.Builder(
            applicationContext,
            NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS
        )
            .setSmallIcon(R.drawable.ic_lock_open_rounded)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        return runCatching {
            NotificationManagerCompat.from(applicationContext).notify(type.storageKey, notificationId, notification)
        }.onFailure { error ->
            Timber.e(error, "Failed posting emergency recovery ready notification for %s", type.storageKey)
        }.isSuccess
    }

    companion object {
        const val KEY_LOCK_TYPE = "lock_type"

        internal fun computeNotificationId(type: SelfControlLockType): Int {
            return NotificationRegistry.EVENT_EMERGENCY_RECOVERY_READY_BASE_ID + type.ordinal
        }
    }
}
