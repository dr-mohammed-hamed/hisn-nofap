package com.drmohammed.antiporn.banking

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.AntiPornApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
            BankingCloakManager.ACTION_RESTORE_BANKING_CLOAK -> {
                Timber.tag(TAG).i("BankingRestoreReceiver triggered (action=$action); restoring protection")
                restoreProtectionAsync(targetContext)
            }
            BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING -> {
                Timber.tag(TAG).i("BankingRestoreReceiver triggered (action=$action); delegating to restoreProtection without Activity trampoline")
                restoreProtectionAsync(targetContext)
            }
            else -> {
                Timber.tag(TAG).w("Ignoring unexpected broadcast action: $action")
            }
        }
    }

    private fun restoreProtectionAsync(targetContext: Context) {
        val appContext = targetContext.applicationContext ?: targetContext
        val pendingResult = try {
            goAsync()
        } catch (e: RuntimeException) {
            Timber.tag(TAG).d(e, "goAsync() unavailable; restoring banking cloak protection inline")
            null
        }
        if (pendingResult == null) {
            try {
                BankingCloakManager.restoreProtection(appContext)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed restoring banking cloak protection")
            }
            return
        }
        val appScope = (appContext as? AntiPornApplication)?.applicationScope
        if (appScope == null) {
            try {
                BankingCloakManager.restoreProtection(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed restoring banking cloak protection")
            } finally {
                try {
                    pendingResult.finish()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Error finishing goAsync PendingResult")
                }
            }
            return
        }
        appScope.launch(Dispatchers.IO) {
            try {
                BankingCloakManager.restoreProtection(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed restoring banking cloak protection")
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
        private const val TAG = "AntiPorn_BankingCloak"
    }
}
