package com.drmohammed.antiporn.core.freeze

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber

/**
 * Schedules exact wake-up alarms for the earliest expiring temporary freeze lease
 * per package via [FreezeLeaseAlarmReceiver].
 */
object FreezeLeaseAlarmScheduler {

    private const val TAG = "AntiPorn_FreezeAlarm"
    const val ACTION_LEASE_EXPIRED = "com.drmohammed.antiporn.ACTION_FREEZE_LEASE_EXPIRED"
    const val EXTRA_PACKAGE_NAME = "extra_package_name"

    private fun requestCodeFor(packageName: String): Int =
        ("freeze_lease_$packageName").hashCode()

    fun scheduleAlarm(
        context: Context,
        packageName: String,
        triggerEpochMs: Long
    ) {
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val intent = Intent(appContext, FreezeLeaseAlarmReceiver::class.java).apply {
            action = ACTION_LEASE_EXPIRED
            putExtra(EXTRA_PACKAGE_NAME, packageName)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor(packageName),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val elapsedTrigger = TrustedTimeProvider.computeElapsedTrigger(triggerEpochMs, appContext)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        elapsedTrigger,
                        pendingIntent
                    )
                    Timber.tag(TAG).i("Scheduled exact freeze lease alarm for %s at epoch=%d", packageName, triggerEpochMs)
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        elapsedTrigger,
                        pendingIntent
                    )
                    Timber.tag(TAG).w("Scheduled inexact freeze lease alarm fallback for %s at epoch=%d", packageName, triggerEpochMs)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    elapsedTrigger,
                    pendingIntent
                )
                Timber.tag(TAG).i("Scheduled exact freeze lease alarm for %s at epoch=%d", packageName, triggerEpochMs)
            } else {
                alarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
                Timber.tag(TAG).i("Scheduled exact freeze lease alarm (pre-M) for %s at epoch=%d", packageName, triggerEpochMs)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed scheduling freeze lease alarm for %s", packageName)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        elapsedTrigger,
                        pendingIntent
                    )
                }
            } catch (ex: Exception) {
                Timber.tag(TAG).e(ex, "Fatal error scheduling fallback freeze lease alarm for %s", packageName)
            }
        }
    }

    fun cancelAlarm(context: Context, packageName: String) {
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val intent = Intent(appContext, FreezeLeaseAlarmReceiver::class.java).apply {
            action = ACTION_LEASE_EXPIRED
            putExtra(EXTRA_PACKAGE_NAME, packageName)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor(packageName),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        if (pendingIntent != null) {
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
            Timber.tag(TAG).d("Cancelled freeze lease alarm for %s", packageName)
        }
    }
}
