package com.drmohammed.antiporn.banking

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import timber.log.Timber

/**
 * مساعد داخلي لإشعارات ومنبهات وحفظ حالة التخفي البنكي لتخفيف حجم [BankingCloakManager].
 */
internal object BankingCloakSupport {

    private const val TAG = "AntiPorn_BankingCloak"
    private const val CLOAK_PREFS_NAME = "hisn_banking_cloak_prefs"
    private const val KEY_ACTIVE_TARGET_PACKAGE = "active_target_package"
    private const val RESTORE_ALARM_REQUEST_CODE = 9401
    private const val NOTIF_CLOAK_ACTIVE_REQUEST_CODE = 9402
    private const val NOTIF_MANUAL_RESTORE_REQUEST_CODE = 9403

    fun scheduleRestoreAlarm(appContext: Context, triggerAtMillis: Long, timeoutMs: Long) {
        try {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = createRestorePendingIntent(appContext) ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
            }
            Timber.tag(TAG).d("Scheduled restore alarm for +${timeoutMs}ms")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to schedule restore alarm")
        }
    }

    fun cancelRestoreAlarm(appContext: Context) {
        try {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = createRestorePendingIntent(appContext) ?: return
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
            Timber.tag(TAG).d("Canceled restore alarm")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to cancel restore alarm")
        }
    }

    fun showCloakActiveNotification(appContext: Context) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val canAutoRestore = AccessibilitySelfActivator.canWriteSecureSettings(appContext)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = if (canAutoRestore) {
                val tapIntent = Intent(appContext, BankingRestoreReceiver::class.java).apply {
                    action = BankingCloakManager.ACTION_RESTORE_BANKING_CLOAK
                }
                PendingIntent.getBroadcast(
                    appContext,
                    NOTIF_CLOAK_ACTIVE_REQUEST_CODE,
                    tapIntent,
                    flags
                )
            } else {
                val tapIntent = Intent(appContext, SafeBankingLauncherActivity::class.java).apply {
                    action = BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING
                    putExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN, BankingShortcutHelper.getOrCreateLaunchToken(appContext))
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                PendingIntent.getActivity(
                    appContext,
                    NOTIF_CLOAK_ACTIVE_REQUEST_CODE,
                    tapIntent,
                    flags
                )
            }

            val localizedCtx = appContext.withAppLocale()
            val title = localizedCtx.getString(R.string.notif_banking_cloak_active_title)
            val message = localizedCtx.getString(
                if (canAutoRestore) R.string.notif_banking_cloak_active_auto_msg
                else R.string.notif_banking_cloak_active_manual_msg
            )

            val notification = NotificationCompat.Builder(appContext, NotificationRegistry.CHANNEL_ID_INFO_QUIET)
                .setSmallIcon(R.drawable.ic_shield_device_owner)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setOngoing(true)
                .setAutoCancel(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(NotificationRegistry.EVENT_BANKING_CLOAK_ACTIVE_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not show ongoing banking cloak notification")
        }
    }

    fun showManualRestoreNotification(appContext: Context) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                NOTIF_MANUAL_RESTORE_REQUEST_CODE,
                settingsIntent,
                flags
            )

            val localizedCtx = appContext.withAppLocale()
            val title = localizedCtx.getString(R.string.notif_banking_manual_restore_title)
            val message = localizedCtx.getString(R.string.notif_banking_manual_restore_msg)

            val notification = NotificationCompat.Builder(appContext, NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS)
                .setSmallIcon(R.drawable.ic_shield_device_owner)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(NotificationRegistry.EVENT_BANKING_MANUAL_RESTORE_ID, notification)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not show manual restore banking notification")
        }
    }

    fun cancelNotification(appContext: Context, notificationId: Int) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.cancel(notificationId)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not cancel notification $notificationId")
        }
    }

    fun readPersistedActiveTargetPackage(appContext: Context): String? {
        return try {
            appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ACTIVE_TARGET_PACKAGE, null)
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not read persisted active banking target package")
            null
        }
    }

    fun persistActiveTargetPackage(appContext: Context, targetPackage: String) {
        try {
            appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_TARGET_PACKAGE, targetPackage)
                .commit()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not persist active banking target package")
        }
    }

    fun clearPersistedActiveTargetPackage(appContext: Context) {
        try {
            appContext.getSharedPreferences(CLOAK_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACTIVE_TARGET_PACKAGE)
                .commit()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not clear persisted active banking target package")
        }
    }

    private fun createRestorePendingIntent(context: Context): PendingIntent? {
        return try {
            val intent = Intent(context, BankingRestoreReceiver::class.java).apply {
                action = BankingCloakManager.ACTION_RESTORE_BANKING_CLOAK
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            PendingIntent.getBroadcast(context, RESTORE_ALARM_REQUEST_CODE, intent, flags)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to create PendingIntent for BankingRestoreReceiver")
            null
        }
    }
}
