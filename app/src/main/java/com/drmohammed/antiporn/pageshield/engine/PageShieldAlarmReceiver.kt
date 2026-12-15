package com.drmohammed.antiporn.pageshield.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.waqfa.engine.WaqfaCooldownStore
import kotlinx.coroutines.CoroutineScope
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
        if (intent.action != PageShieldAlarmScheduler.ACTION_UNFREEZE) return

        val packageName = intent.getStringExtra(PageShieldAlarmScheduler.EXTRA_PACKAGE_NAME) ?: return
        val appName = intent.getStringExtra(PageShieldAlarmScheduler.EXTRA_APP_NAME) ?: packageName

        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                Timber.tag(TAG).i("Alarm fired: lifting PageShield freeze for $packageName")
                liftFreezeChecked(appContext, packageName, appName)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error lifting PageShield freeze in receiver for $packageName")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PageShieldAlarm"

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

            PageShieldFreezeStore.clearFreeze(context, packageName)
            val unsuspended = com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.releaseFreezeLease(
                context = context,
                ownerShieldId = com.drmohammed.antiporn.core.freeze.FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = packageName
            ) {
                PageShieldNotificationHelper.postUnfreezeNotification(context, appName)
            }

            if (unsuspended) {
                Timber.tag(TAG).i("Successfully unsuspended $packageName via AppFreezeLeaseManager")
                BlackBoxRecorder.recordPageShield(
                    context = context,
                    action = "APP_UNFROZEN",
                    isSuccess = true,
                    details = "pkg=$packageName, app=$appName"
                )
            } else {
                Timber.tag(TAG).w("Package $packageName remains suspended due to active lease/constraint")
                BlackBoxRecorder.recordPageShield(
                    context = context,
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
