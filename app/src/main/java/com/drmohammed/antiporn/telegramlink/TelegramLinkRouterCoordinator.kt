package com.drmohammed.antiporn.telegramlink

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Synchronizes the enabled state and Device Owner persistent preferred activity
 * bindings for [TelegramLinkRouterActivity] with the active [DevicePolicyBundle]
 * and installed Telegram clients.
 */
object TelegramLinkRouterCoordinator {

    private const val TAG = "AntiPorn_TgLinkCoord"
    private val reconcileLock = Any()

    @Volatile
    private var lastReconciledEnabled: Boolean? = null

    fun reconcile(context: Context, policy: DevicePolicyBundle) {
        synchronized(reconcileLock) {
            if (ProtectionTransitionGuard.isTeardownInProgress) return
            val appContext = context.applicationContext ?: context
            val shouldEnable = TelegramLinkPolicyEvaluator.isTelegramLinkRedirectActive(policy) &&
                TelegramClientResolver.hasAvailableClient(appContext, policy)

            val component = ComponentName(appContext, TelegramLinkRouterActivity::class.java)
            val pm = runCatching { appContext.packageManager }.getOrNull() ?: return
            val targetState = if (shouldEnable) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }

            val currentState = runCatching { pm.getComponentEnabledSetting(component) }.getOrNull()
            if (currentState != targetState) {
                runCatching {
                    pm.setComponentEnabledSetting(component, targetState, PackageManager.DONT_KILL_APP)
                }.onFailure { t ->
                    Timber.tag(TAG).w(t, "Failed updating TelegramLinkRouterActivity enabled state")
                }
            }

            if (lastReconciledEnabled == shouldEnable && currentState == targetState) {
                return
            }

            if (SafeDpmGateway.isDeviceOwner(appContext)) {
                val clearRes = SafeDpmGateway.clearPackagePersistentPreferredActivitiesBlocking(
                    context = appContext,
                    packageName = appContext.packageName
                )
                var allBound = clearRes.isSuccess
                if (shouldEnable) {
                    for (host in TelegramDeepLinkConverter.REDIRECTABLE_HOSTS) {
                        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
                            addCategory(Intent.CATEGORY_DEFAULT)
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            addDataScheme("https")
                            addDataScheme("http")
                            addDataAuthority(host, null)
                        }
                        val addRes = SafeDpmGateway.addPersistentPreferredActivityBlocking(
                            context = appContext,
                            filter = filter,
                            activity = component
                        )
                        if (!addRes.isSuccess) {
                            allBound = false
                        }
                    }
                    if (!allBound) {
                        Timber.tag(TAG).w("One or more Telegram persistent preferred activity bindings failed")
                    }
                }
                lastReconciledEnabled = if (!shouldEnable || allBound) shouldEnable else null
            } else {
                lastReconciledEnabled = shouldEnable
            }
        }
    }

    fun teardown(
        appContext: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        isOwner: Boolean
    ) {
        synchronized(reconcileLock) {
            lastReconciledEnabled = null
            if (isOwner) {
                runCatching {
                    dpm.clearPackagePersistentPreferredActivities(admin, appContext.packageName)
                }.onFailure { t ->
                    Timber.tag(TAG).w(t, "Failed clearing persistent preferred activities during teardown")
                }
            }

            val component = ComponentName(appContext, TelegramLinkRouterActivity::class.java)
            runCatching {
                appContext.packageManager.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }.onFailure { t ->
                Timber.tag(TAG).w(t, "Failed disabling TelegramLinkRouterActivity during teardown")
            }
        }
    }
}
