package com.drmohammed.antiporn.curfew

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.banking.BankingCloakManager
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.notification.ProtectionNotificationCoordinator
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.ota.installer.PreOtaVpnSafeShutdownCoordinator
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manifest-declared public BroadcastReceiver for OS system lifecycle events.
 * Handles device boot, package replacement, timezone/time changes, and device shutdown.
 * Strictly isolated from internal alarm triggers to prevent external bypass vectors.
 */
class CurfewBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val action = intent.action ?: return
        Timber.tag(TAG).i("CurfewBootReceiver triggered with action: $action")
        BlackBoxRecorder.recordCurfew(
            context,
            "SYSTEM_LIFECYCLE_ACTION_RECEIVED",
            isSuccess = true,
            details = "action=$action"
        )

        val appContext = context.applicationContext ?: context

        // Synchronously persist trusted time state on the main thread before OS kills process
        if (action == Intent.ACTION_SHUTDOWN) {
            Timber.tag(TAG).i("Device shutdown broadcast received. Persisting trusted time synchronously on main thread.")
            TrustedTimeProvider.persistOnShutdown(appContext)
            FortressSessionController.checkpointOnShutdown(appContext)
            runCatching {
                org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                    ?.checkpointAllOfflineTimers()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Failed checkpointing offline lock timers on shutdown")
            }
            return
        }

        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).i("Ignoring system lifecycle broadcast $action while Device Owner teardown is in progress")
            return
        }

        val pendingResult = goAsync()
        val scope = (appContext as? com.drmohammed.antiporn.AntiPornApplication)?.applicationScope
            ?: CoroutineScope(Dispatchers.IO)

        try {
            scope.launch {
            try {
                if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                    Timber.tag(TAG).i("Aborting broadcast $action in worker coroutine because teardown is in progress")
                    return@launch
                }
                Timber.tag(TAG).i("Processing system lifecycle broadcast: $action")

                CurfewEnforcer.syncBlockState(appContext)
                CurfewScheduler.scheduleNextAlarms(appContext)

                if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                        return@launch
                    }
                    PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(appContext, action)
                    if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        AppNetworkHealthMonitor.recordOtaInstallBootMarker(appContext)
                    }
                    AppNetworkHealthMonitor.evaluate(appContext)
                    if (action == Intent.ACTION_BOOT_COMPLETED) {
                        restoreBankingCloakAfterBoot(appContext)
                    }
                    if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        runCatching {
                            com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker
                                .markInstallCompletedIfNeeded(
                                    context = appContext,
                                    source = com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker.SOURCE_MY_PACKAGE_REPLACED
                                )
                        }.onFailure { e ->
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Timber.tag(TAG).w(e, "Failed reconciling pending OTA completion on MY_PACKAGE_REPLACED")
                        }
                        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                            .clearStandbyState(appContext)
                        com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
                            .reconcile(appContext)
                        runCatching {
                            BankingShortcutHelper.migrateLegacyPinnedShortcuts(appContext)
                        }.onFailure { e ->
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Timber.tag(TAG).w(e, "Failed migrating legacy pinned banking shortcuts on MY_PACKAGE_REPLACED")
                        }
                    }
                    FortressSessionController.migrateLegacyNapSessionIfNeeded(appContext)
                    rescheduleFortressIfNeeded(appContext)
                    com.drmohammed.antiporn.fortress.engine.FortressKioskReconciler.reconcile(
                        appContext,
                        relaunchHost = true
                    )
                    rescheduleSnoozeIfNeeded(appContext)
                    CurfewEnforcer.repairStuckSuspendedApps(appContext)
                    com.drmohammed.antiporn.wordshield.engine.WordShieldReactionExecutor
                        .repairPendingPulseSuspensions(appContext)
                    ZeroTrustForegroundWatcher.syncWatcherState(appContext)
                    com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.onBoot(appContext)
                    com.drmohammed.antiporn.waqfa.engine.WaqfaBootHandler.onBoot(appContext)
                    com.drmohammed.antiporn.pageshield.engine.PageShieldBootHandler.onBoot(appContext)
                    com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator.getInstance(appContext).onBootOrTimeChanged()
                    com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator.resolve(appContext).onBootOrTimeChanged()
                    runCatching {
                        val lockStore = org.koin.core.context.GlobalContext.getOrNull()
                            ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                        if (action == Intent.ACTION_BOOT_COMPLETED) {
                            lockStore?.reanchorOfflineTimersAfterBoot()
                        } else if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                            lockStore?.checkpointAllOfflineTimers()
                        }
                        lockStore?.reconcileAllScheduledNotifications(appContext)
                    }.onFailure { e ->
                        Timber.tag(TAG).w(e, "Failed syncing offline lock timers on %s", action)
                    }
                    com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.ensureActive(appContext)
                    runCatching {
                        val policy = com.drmohammed.antiporn.data.repository.PolicyRepository
                            .getInstance(appContext)
                            .getCurrentPolicy()
                        com.drmohammed.antiporn.telegramlink.TelegramLinkRouterCoordinator.reconcile(
                            appContext,
                            policy
                        )
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Timber.tag(TAG).w(e, "Failed reconciling TelegramLinkRouter after boot/update")
                    }
                }

                if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                    if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                        return@launch
                    }
                    Timber.tag(TAG).i("Time/Timezone change detected; re-synchronizing trusted time and policies immediately")
                    TrustedTimeProvider.syncNowAsync(appContext)
                    ProtectionEngine.applyAllAsync(appContext)
                    ProtectionNotificationCoordinator.syncProtectionNotification(appContext)
                    com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator.getInstance(appContext).onBootOrTimeChanged()
                    com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator.resolve(appContext).onBootOrTimeChanged()
                    runCatching {
                        val lockStore = org.koin.core.context.GlobalContext.getOrNull()
                            ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                        lockStore?.reconcileAllScheduledNotifications(appContext)
                    }.onFailure { e ->
                        Timber.tag(TAG).w(e, "Failed reconciling lock notifications on %s", action)
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error processing system lifecycle action: $action")
            } finally {
                pendingResult.finish()
            }
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed to launch coroutine for system lifecycle action: $action")
            pendingResult.finish()
        }
    }

    companion object {
        private const val TAG = "AntiPorn_BootReceiver"

        private fun restoreBankingCloakAfterBoot(appContext: Context) {
            try {
                if (AccessibilitySelfActivator.hasPendingCloakFlag(appContext) ||
                    BankingCloakManager.isCloaked(appContext)
                ) {
                    Timber.tag(TAG).i("Pending or active banking cloak detected on boot; restoring protection")
                    BankingCloakManager.restoreProtection(appContext)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error restoring banking cloak after boot")
            }
        }

        private fun rescheduleFortressIfNeeded(appContext: Context) {
            try {
                if (FortressSessionController.isFortressActive(appContext) &&
                    FortressSessionController.remainingMs(appContext) > 0L
                ) {
                    CurfewScheduler.scheduleFortressEndAlarm(appContext, FortressSessionController.getEndWall(appContext))
                } else {
                    CurfewScheduler.cancelFortressEndAlarm(appContext)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error rescheduling fortress alarm")
            }
        }

        private fun rescheduleSnoozeIfNeeded(appContext: Context) {
            try {
                if (CurfewEnforcer.isSnoozeActive(appContext)) {
                    val snoozeEnd = CurfewEnforcer.getSnoozeEndWall(appContext)
                    if (snoozeEnd > TrustedTimeProvider.currentTimeMillis(appContext)) {
                        CurfewScheduler.scheduleCurfewSnoozeAlarm(appContext, snoozeEnd)
                    } else {
                        CurfewEnforcer.clearSnooze(appContext)
                    }
                } else {
                    CurfewScheduler.cancelCurfewSnoozeAlarm(appContext)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error rescheduling snooze alarm")
            }
        }
    }
}
