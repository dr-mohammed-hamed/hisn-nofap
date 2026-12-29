package com.drmohammed.antiporn.pageshield.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * مستقبل منبه انتهاء مدة التجميد المؤقت لدرع الصفحات.
 * يتحقق بدقة من عدم تضارب فك التجميد مع حظر التجوال أو وقفة أو القائمة السوداء قبل رفع التعليق.
 */
class PageShieldAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        if (intent.action != ACTION_UNFREEZE) return

        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() } ?: return
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: packageName

        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()

        val appScope = (appContext as? com.drmohammed.antiporn.AntiPornApplication)?.applicationScope
        if (appScope == null) {
            Timber.tag(TAG).w("ApplicationScope unavailable in PageShieldAlarmReceiver; skipping %s", packageName)
            pendingResult.finish()
            return
        }
        appScope.launch(Dispatchers.IO) {
            try {
                Timber.tag(TAG).i("Legacy alarm fired: lifting PageShield freeze for %s", packageName)
                liftFreezeChecked(appContext, packageName, appName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error lifting PageShield freeze in receiver for %s", packageName)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PageShieldAlarm"
        const val ACTION_UNFREEZE = "com.drmohammed.antiporn.ACTION_PAGE_SHIELD_UNFREEZE"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_APP_NAME = "extra_app_name"
        private const val LEGACY_PREFS_NAME = "pageshield_freeze_prefs"
        private const val LEGACY_KEY_PREFIX = "frozen_"

        suspend fun liftFreezeChecked(context: Context, packageName: String, appName: String) {
            val lease = com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.getLease(
                context,
                com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName
            )
            val nowTrusted = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(context)
            if (lease != null && !lease.isExpired(nowTrusted)) {
                Timber.tag(TAG).w(
                    "Premature PageShield unfreeze alarm for $packageName (trustedNow=$nowTrusted < end=${lease.freezeEndEpochMs}); rescheduling"
                )
                com.drmohammed.antiporn.core.freeze.FreezeLeaseAlarmScheduler.scheduleAlarm(
                    context,
                    packageName,
                    lease.freezeEndEpochMs
                )
                return
            }

            val appCtx = context.applicationContext ?: context
            appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE).edit {
                remove(LEGACY_KEY_PREFIX + packageName)
            }
            val unsuspended = com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.releaseFreezeLease(
                context = appCtx,
                ownerShieldId = com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = packageName
            ) {
                PageShieldNotificationHelper.postUnfreezeNotification(appCtx, appName)
            }

            if (unsuspended && lease != null) {
                Timber.tag(TAG).i("Successfully unsuspended %s via AppFreezeLeaseManager", packageName)
                BlackBoxRecorder.recordPageShield(
                    context = appCtx,
                    action = "APP_UNFROZEN",
                    isSuccess = true,
                    details = "pkg=$packageName, app=$appName"
                )
            } else if (!unsuspended) {
                Timber.tag(TAG).w("Package %s remains suspended due to active lease/constraint", packageName)
                BlackBoxRecorder.recordPageShield(
                    context = appCtx,
                    action = "UNFREEZE_SKIPPED_DUE_TO_OTHER_SHIELD",
                    isSuccess = true,
                    details = "pkg=$packageName, app=$appName"
                )
            }
        }

        /**
         * فحص ما إذا كان التطبيق يخضع لقيود تجميد من أنظمة الحصن الأخرى.
         */
        fun isAppFrozenByOtherShields(context: Context, packageName: String): Boolean {
            return com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isFrozenByShield(
                context,
                com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_WAQFA,
                packageName
            ) || com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isFrozenByShield(
                context,
                com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_WORD_SHIELD,
                packageName
            ) || com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isFrozenByShield(
                context,
                com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_HIDDEN_BROWSER,
                packageName
            ) || com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.hasActiveExternalConstraint(context, packageName)
        }
    }
}
