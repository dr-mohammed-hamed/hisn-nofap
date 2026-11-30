package com.drmohammed.antiporn.apptimer.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import timber.log.Timber

/**
 * Zero-polling AlarmManager scheduler for single-milestone active session cutoffs
 * and daily midnight quota resets.
 */
object AppTimerAlarmScheduler {

    private const val TAG = "AntiPorn_AppTimerAlarm"
    const val ACTION_APP_TIMER_MILESTONE = "com.drmohammed.antiporn.ACTION_APP_TIMER_MILESTONE"
    const val ACTION_APP_TIMER_MIDNIGHT_RESET = "com.drmohammed.antiporn.ACTION_APP_TIMER_MIDNIGHT_RESET"
    const val EXTRA_PACKAGE_NAME = "extra_package_name"
    const val EXTRA_DAY_KEY = "extra_day_key"
    const val EXTRA_MILESTONE = "extra_milestone"

    const val MILESTONE_WARN_5M = "warn_5m"
    const val MILESTONE_WARN_1M = "warn_1m"
    const val MILESTONE_EXHAUSTED = "exhausted"

    private const val REQ_CODE_MILESTONE = 9601
    private const val REQ_CODE_MIDNIGHT = 9602

    @VisibleForTesting
    @Volatile
    internal var scheduleMilestoneOverride: ((String, String, String, Long) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var cancelMilestoneOverride: (() -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var scheduleMidnightOverride: ((Long) -> Unit)? = null

    @VisibleForTesting
    @Volatile
    internal var cancelMidnightOverride: (() -> Unit)? = null

    fun scheduleMilestoneAfterDelay(
        context: Context,
        packageName: String,
        dayKey: String,
        milestone: String,
        delayMs: Long
    ) {
        val safeDelayMs = maxOf(500L, delayMs)
        scheduleMilestoneOverride?.let {
            it(packageName, dayKey, milestone, safeDelayMs)
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = milestonePendingIntent(appContext, packageName, dayKey, milestone)
        val triggerElapsed = SystemClock.elapsedRealtime() + safeDelayMs
        scheduleElapsedExactCompat(alarmManager, triggerElapsed, pi, "milestone($milestone:$packageName)")
    }

    fun cancelMilestoneAlarm(context: Context) {
        cancelMilestoneOverride?.let {
            it()
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, AppTimerAlarmReceiver::class.java).apply {
            action = ACTION_APP_TIMER_MILESTONE
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_MILESTONE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        alarmManager.cancel(pi)
        pi.cancel()
    }

    fun scheduleMidnightResetAlarm(context: Context, nextMidnightEpochMs: Long) {
        scheduleMidnightOverride?.let {
            it(nextMidnightEpochMs)
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, AppTimerAlarmReceiver::class.java).apply {
            action = ACTION_APP_TIMER_MIDNIGHT_RESET
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_MIDNIGHT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val elapsedTrigger = TrustedTimeProvider.computeElapsedTrigger(nextMidnightEpochMs, appContext)
        scheduleElapsedExactCompat(alarmManager, elapsedTrigger, pi, "midnight($nextMidnightEpochMs)")
    }

    fun cancelMidnightResetAlarm(context: Context) {
        cancelMidnightOverride?.let {
            it()
            return
        }
        val appContext = context.applicationContext ?: context
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, AppTimerAlarmReceiver::class.java).apply {
            action = ACTION_APP_TIMER_MIDNIGHT_RESET
        }
        val pi = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_MIDNIGHT,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        alarmManager.cancel(pi)
        pi.cancel()
    }

    private fun milestonePendingIntent(
        context: Context,
        packageName: String,
        dayKey: String,
        milestone: String
    ): PendingIntent {
        val intent = Intent(context, AppTimerAlarmReceiver::class.java).apply {
            action = ACTION_APP_TIMER_MILESTONE
            putExtra(EXTRA_PACKAGE_NAME, packageName)
            putExtra(EXTRA_DAY_KEY, dayKey)
            putExtra(EXTRA_MILESTONE, milestone)
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_CODE_MILESTONE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleElapsedExactCompat(
        alarmManager: AlarmManager,
        elapsedTrigger: Long,
        pendingIntent: PendingIntent,
        label: String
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
            Timber.tag(TAG).d("Scheduled AppTimer alarm %s -> elapsed=%d", label, elapsedTrigger)
        } catch (se: SecurityException) {
            Timber.tag(TAG).w(se, "Exact alarm denied for %s; falling back to inexact", label)
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedTrigger, pendingIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed scheduling AppTimer alarm %s", label)
        }
    }
}
