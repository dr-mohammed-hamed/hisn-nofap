package com.drmohammed.antiporn.banking

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * مستقبل المنبه النظامي وإشعار الوضع البنكي الآمن لاستعادة الحماية أو فتح إعدادات إمكانية الوصول.
 */
class BankingRestoreReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val targetContext = context ?: return
        val action = try {
            intent?.action
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not read intent action in BankingRestoreReceiver")
            null
        }
        when (action) {
            BankingCloakManager.ACTION_RESTORE_BANKING_CLOAK,
            BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING -> {
                Timber.tag(TAG).i("BankingRestoreReceiver triggered (action=$action); restoring protection on IO")
                val pendingResult = runCatching { goAsync() }.getOrNull()
                if (pendingResult == null) {
                    BankingCloakManager.restoreProtectionBlocking(targetContext)
                    return
                }
                try {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        try {
                            BankingCloakManager.restoreProtectionBlocking(targetContext)
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Error restoring protection in BankingRestoreReceiver")
                        } finally {
                            pendingResult.finish()
                        }
                    }
                } catch (t: Throwable) {
                    Timber.tag(TAG).e(t, "Failed launching IO coroutine in BankingRestoreReceiver")
                    pendingResult.finish()
                }
            }
            else -> {
                Timber.tag(TAG).w("Ignoring unexpected broadcast action: $action")
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_BankingCloak"
    }
}
