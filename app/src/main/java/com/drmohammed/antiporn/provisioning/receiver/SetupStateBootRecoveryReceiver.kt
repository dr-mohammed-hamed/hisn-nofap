package com.drmohammed.antiporn.provisioning.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.SetupStateRecoveryGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Direct-boot aware receiver that repairs a stuck {@code user_setup_complete=0} flag
 * on {@link Intent#ACTION_LOCKED_BOOT_COMPLETED} and confirms/clears recovery state
 * on {@link Intent#ACTION_USER_UNLOCKED}.
 */
class SetupStateBootRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED && action != Intent.ACTION_USER_UNLOCKED) {
            return
        }
        val appContext = context.applicationContext ?: context
        if (DeviceOwnerPromoter.isPromotionActive) {
            Timber.tag(TAG).d("Deferring setup-state boot recovery while promotion is active (action=%s)", action)
            return
        }

        val pendingResult = goAsync()
        val scope = (appContext as? AntiPornApplication)?.applicationScope ?: CoroutineScope(Dispatchers.IO)
        scope.launch {
            try {
                if (DeviceOwnerPromoter.isPromotionActive) {
                    Timber.tag(TAG).d("Deferring setup-state boot recovery on worker while promotion is active")
                    return@launch
                }
                when (action) {
                    Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                        SetupStateRecoveryGuard.repairOnLockedBootIfPending(appContext)
                    }
                    Intent.ACTION_USER_UNLOCKED -> {
                        SetupStateRecoveryGuard.repairIfStuck(appContext)
                    }
                }
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Setup-state boot recovery failed for action=%s", action)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SetupBootRx"
    }
}
