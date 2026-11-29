package com.drmohammed.antiporn.core.freeze

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manifest-declared BroadcastReceiver that fires when the earliest freeze lease for a package
 * expires and delegates release/reschedule to [AppFreezeLeaseManager].
 */
class FreezeLeaseAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        if (intent.action != FreezeLeaseAlarmScheduler.ACTION_LEASE_EXPIRED) return

        val packageName = intent.getStringExtra(FreezeLeaseAlarmScheduler.EXTRA_PACKAGE_NAME) ?: return
        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                Timber.tag(TAG).i("Freeze lease alarm fired for %s", packageName)
                AppFreezeLeaseManager.onAlarmFired(appContext, packageName)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error handling freeze lease alarm for %s", packageName)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_FreezeRx"
    }
}
