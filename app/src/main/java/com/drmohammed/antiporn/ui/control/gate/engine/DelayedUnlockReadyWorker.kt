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
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsActivity
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Local notification worker fired when a self-control Delayed Unlock countdown completes.
 * Re-validates live state before notifying so sleep/offline drift is safely rescheduled
 * and cancelled/consumed requests remain silent.
 */
class DelayedUnlockReadyWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val targetId = inputData.getString(KEY_TARGET_ID).orEmpty()
        if (targetId.isBlank()) return Result.success()

        val store = GlobalContext.getOrNull()?.getOrNull<SelfControlLockStore>()
            ?: runCatching { SelfControlLockStore(applicationContext) }
                .onFailure { error ->
                    Timber.e(error, "Failed fallback SelfControlLockStore init in DelayedUnlockReadyWorker")
                }
                .getOrNull()
            ?: return Result.success()

        return when (val status = store.getDelayedUnlockStatus(targetId)) {
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                DelayedUnlockNotificationScheduler.rescheduleFromWorker(
                    applicationContext,
                    targetId,
                    status.remainingMs
                )
                Result.success()
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                postReadyNotification(targetId)
                Result.success()
            }
            else -> Result.success()
        }
    }

    private fun postReadyNotification(targetId: String) {
        val notifManager = GlobalContext.getOrNull()?.getOrNull<AppNotificationManager>()
            ?: runCatching { AppNotificationManager.getInstance(applicationContext) }
                .onFailure { error ->
                    Timber.e(error, "Unable to acquire AppNotificationManager in DelayedUnlockReadyWorker")
                }
                .getOrNull()
        notifManager?.ensureChannelsCreated()

        if (notifManager != null && !notifManager.canPostNotification()) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val notificationId = computeNotificationId(targetId)
        val targetLabel = LockTargetLabelResolver.resolveTargetLabel(applicationContext, targetId)
        val openIntent = Intent(applicationContext, SelfControlLockSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(
            applicationContext,
            NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS
        )
            .setSmallIcon(R.drawable.ic_lock_open_rounded)
            .setContentTitle(applicationContext.getString(R.string.notif_delayed_unlock_ready_title))
            .setContentText(
                applicationContext.getString(R.string.notif_delayed_unlock_ready_body, targetLabel)
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    applicationContext.getString(R.string.notif_delayed_unlock_ready_body, targetLabel)
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(applicationContext).notify(targetId, notificationId, notification)
        }.onFailure { error ->
            Timber.e(error, "Failed posting delayed unlock ready notification for %s", targetId)
        }
    }

    companion object {
        const val KEY_TARGET_ID = "target_id"
        private const val NOTIFICATION_ID_RANGE = 500

        internal fun computeNotificationId(targetId: String): Int {
            val bucket = (targetId.hashCode() and 0x7FFFFFFF) % NOTIFICATION_ID_RANGE
            return NotificationRegistry.EVENT_DELAYED_UNLOCK_READY_BASE_ID + bucket
        }
    }
}
