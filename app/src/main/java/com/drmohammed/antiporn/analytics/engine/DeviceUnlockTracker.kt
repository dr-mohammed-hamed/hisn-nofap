package com.drmohammed.antiporn.analytics.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsDao
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-polling phone unlock tracker driven exclusively by [Intent.ACTION_USER_PRESENT].
 */
class DeviceUnlockTracker(
    private val context: Context,
    private val deviceDailyMetricsDao: DeviceDailyMetricsDao,
    private val applicationScope: CoroutineScope
) {
    private val appContext = context.applicationContext ?: context
    private val isRegistered = AtomicBoolean(false)

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_USER_PRESENT) return
            val pendingResult = goAsync() ?: return
            try {
                applicationScope.launch(Dispatchers.IO) {
                    try {
                        val nowEpoch = AppTimerDateBoundaryHelper.currentEpochMs(appContext)
                        val dateKey = AppTimerDateBoundaryHelper.currentDateKey(appContext, nowEpoch)
                        deviceDailyMetricsDao.incrementUnlockBlocking(dateKey, nowEpoch)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed recording device unlock event")
                    } finally {
                        pendingResult.finish()
                    }
                }
            } catch (t: Throwable) {
                pendingResult.finish()
            }
        }
    }

    fun register() {
        if (!isRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            ContextCompat.registerReceiver(
                appContext,
                unlockReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            isRegistered.set(false)
            Timber.tag(TAG).w(e, "Failed registering ACTION_USER_PRESENT receiver")
        }
    }

    companion object {
        private const val TAG = "Hisn_UnlockTracker"
    }
}
