package com.drmohammed.antiporn.apptimer.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Receives exact AppTimer milestone alarms (5m / 1m / 0m quota cutoff)
 * and daily midnight reset triggers via `goAsync()`.
 */
class AppTimerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val app = appContext as? AntiPornApplication ?: return
        val action = intent?.action ?: return
        if (ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Ignoring AppTimer alarm %s during DO teardown", action)
            return
        }

        val pendingResult = goAsync()
        app.applicationScope.launch {
            try {
                if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                val coordinator = AppTimerCoordinator.getInstance(appContext)
                when (action) {
                    AppTimerAlarmScheduler.ACTION_APP_TIMER_MILESTONE -> {
                        val pkg = intent.getStringExtra(AppTimerAlarmScheduler.EXTRA_PACKAGE_NAME) ?: return@launch
                        val dayKey = intent.getStringExtra(AppTimerAlarmScheduler.EXTRA_DAY_KEY) ?: return@launch
                        val milestone = intent.getStringExtra(AppTimerAlarmScheduler.EXTRA_MILESTONE)
                            ?: AppTimerAlarmScheduler.MILESTONE_EXHAUSTED
                        coordinator.onAlarmMilestoneFired(pkg, dayKey, milestone)
                    }
                    AppTimerAlarmScheduler.ACTION_APP_TIMER_MIDNIGHT_RESET -> {
                        coordinator.onMidnightResetFired()
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error handling AppTimer alarm action=%s", action)
            } finally {
                try {
                    pendingResult.finish()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Error finishing goAsync PendingResult")
                }
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_AppTimerAlarmRx"
    }
}
