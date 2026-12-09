package com.drmohammed.antiporn.appschedule.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Receives exact App Schedule transition alarms (window start/end) via `goAsync()`.
 */
class AppScheduleAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val app = appContext as? AntiPornApplication ?: return
        val action = intent?.action ?: return
        if (action != AppScheduleAlarmScheduler.ACTION_APP_SCHEDULE_TRANSITION) return
        if (ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Ignoring AppSchedule alarm during DO teardown")
            return
        }

        val pendingResult = goAsync()
        app.applicationScope.launch {
            try {
                if (ProtectionTransitionGuard.isTeardownInProgress) return@launch
                AppScheduleCoordinator.resolve(appContext).onTransitionAlarmFired()
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error handling AppSchedule transition alarm")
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
        private const val TAG = "AntiPorn_AppSchedAlarmRx"
    }
}
