package com.drmohammed.antiporn.appschedule.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber

/**
 * Zero-polling AlarmManager scheduler for single next-transition App Schedule wakeups.
 */
object AppScheduleAlarmScheduler {

    private const val TAG = "AntiPorn_AppSchedAlarm"
    const val ACTION_APP_SCHEDULE_TRANSITION = "com.drmohammed.antiporn.ACTION_APP_SCHEDULE_TRANSITION"
    private const val REQ_CODE_TRANSITION = 9610

    @VisibleForTesting
    @Volatile
    internal var scheduleOverride: ((Long) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var cancelOverride: (() -> Unit)? = null

    fun scheduleTransitionAlarm(context: Context, triggerEpochMs: Long) {
        scheduleOverride?.let {
            it(triggerEpochMs)
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, AppScheduleAlarmReceiver::class.java).apply {
            action = ACTION_APP_SCHEDULE_TRANSITION
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_TRANSITION,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val elapsedTrigger = TrustedTimeProvider.computeElapsedTrigger(triggerEpochMs, appContext)
        scheduleElapsedExactCompat(alarmManager, elapsedTrigger, pi, triggerEpochMs)
    }

    fun cancelTransitionAlarm(context: Context) {
        cancelOverride?.let {
            it()
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, AppScheduleAlarmReceiver::class.java).apply {
            action = ACTION_APP_SCHEDULE_TRANSITION
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_TRANSITION,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        alarmManager.cancel(pi)
        pi.cancel()
    }

    private fun scheduleElapsedExactCompat(
        alarmManager: AlarmManager,
        elapsedTrigger: Long,
        pendingIntent: PendingIntent,
        triggerEpochMs: Long
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
            }
            Timber.tag(TAG).d("Scheduled AppSchedule transition alarm epoch=%d elapsed=%d", triggerEpochMs, elapsedTrigger)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "Exact alarm denied for AppSchedule; falling back to inexact")
            try {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Fallback inexact AppSchedule alarm failed")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed scheduling AppSchedule transition alarm")
        }
    }
}
