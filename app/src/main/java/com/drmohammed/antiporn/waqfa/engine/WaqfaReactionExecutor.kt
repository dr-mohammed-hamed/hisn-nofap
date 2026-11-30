package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import android.content.Intent
import timber.log.Timber
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType

/**
 * منفذ استراتيجيات رد الفعل عند انتهاء وقت جلسة «وَقْفَة».
 */
object WaqfaReactionExecutor {

    private const val TAG = "AntiPorn_WaqfaReaction"

    fun kickToHomeScreen(context: Context) {
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            context.startActivity(homeIntent)
            Timber.tag(TAG).i("Sent user to Home Screen")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed redirecting to home screen")
        }
    }

    suspend fun executeTimeout(
        context: Context,
        session: WaqfaSession,
        reactionType: WaqfaTimeoutReactionType,
        cooldownMinutes: Int,
        isTargetInForeground: Boolean = true
    ) {
        Timber.tag(TAG).i(
            "Executing timeout reaction %s for %s (inForeground=%b)",
            reactionType.name,
            session.packageName,
            isTargetInForeground
        )
        val appContext = context.applicationContext

        when (reactionType) {
            WaqfaTimeoutReactionType.EXIT_ONLY -> {
                if (isTargetInForeground) {
                    kickToHomeScreen(appContext)
                } else {
                    Timber.tag(TAG).i("Skipping kickToHomeScreen for %s: app is not in foreground", session.packageName)
                }
            }

            WaqfaTimeoutReactionType.EXIT_AND_FREEZE -> {
                if (isTargetInForeground) {
                    kickToHomeScreen(appContext)
                } else {
                    Timber.tag(TAG).i("Skipping kickToHomeScreen for %s: app is not in foreground (still applying freeze lease)", session.packageName)
                }

                val lease = AppFreezeLeaseManager.acquireFreezeLease(
                    context = appContext,
                    ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
                    packageName = session.packageName,
                    appName = session.appName,
                    durationMinutes = cooldownMinutes
                )
                if (lease != null) {
                    WaqfaNotificationHelper.postCooldownStartedNotification(
                        context = appContext,
                        appName = session.appName,
                        cooldownMinutes = cooldownMinutes,
                        packageName = session.packageName
                    )
                }
            }

            WaqfaTimeoutReactionType.NOTIFY_ONLY -> {
                WaqfaNotificationHelper.postSessionTimeoutNotification(
                    context = appContext,
                    appName = session.appName,
                    durationMinutes = session.durationMinutes
                )
            }
        }
    }

    suspend fun liftCooldown(context: Context, packageName: String, appName: String) {
        val appContext = context.applicationContext
        Timber.tag(TAG).i("Lifting cooldown for %s", packageName)

        WaqfaCooldownStore.clearCooldown(appContext, packageName)
        WaqfaAlarmScheduler.cancelCooldownEndAlarm(appContext, packageName)

        AppFreezeLeaseManager.releaseFreezeLease(
            context = appContext,
            ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
            packageName = packageName
        ) {
            WaqfaNotificationHelper.postCooldownEndedNotification(appContext, appName, packageName = packageName)
        }
    }
}
