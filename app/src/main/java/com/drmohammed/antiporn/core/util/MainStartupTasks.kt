package com.drmohammed.antiporn.core.util

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.accountability.coordinator.GuardianSupervisionCoordinator
import com.drmohammed.antiporn.analytics.engine.DeviceUnlockTracker
import com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator
import com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.fcm.FcmTopicSubscriptionManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.curfew.ZeroTrustForegroundWatcher
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.ota.channel.OtaChannelManager
import com.drmohammed.antiporn.ota.installer.OtaInstallCompletionTracker
import com.drmohammed.antiporn.ota.installer.PreOtaVpnSafeShutdownCoordinator
import com.drmohammed.antiporn.ota.repository.OtaRepository
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.SetupStateRecoveryGuard
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.telemetry.TelemetryExportHandler
import com.drmohammed.antiporn.work.BetaTelemetryUploadWorker
import com.drmohammed.antiporn.work.CloudSyncWorker
import com.drmohammed.antiporn.work.OtaUpdateWorker
import com.drmohammed.antiporn.work.PlusEntitlementSyncWorker
import com.drmohammed.antiporn.work.WatchdogHealthWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Orchestrates deferred disk, IPC, and WorkManager startup work off the Main Thread.
 */
object MainStartupTasks {

    private const val RETENTION_WINDOW_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_DIAGNOSTIC_EVENTS = 5000
    private const val MAX_KEEP_IN_APP_NOTIFS = 200

    /**
     * Installs the in-memory trusted-time drift callback without touching SharedPreferences or IPC.
     */
    fun configureTrustedTimeDriftHandler(application: Application) {
        val appContext = application.applicationContext ?: application
        TrustedTimeProvider.onTimeDriftCorrected = { driftMs ->
            Timber.i(
                "Trusted time drift of %dms corrected; rescheduling alarms and verifying curfew/block state",
                driftMs
            )
            CurfewScheduler.scheduleNextAlarms(appContext)
            FortressSessionController.migrateLegacyNapSessionIfNeeded(appContext)
            if (FortressSessionController.isFortressActive(appContext) &&
                FortressSessionController.remainingMs(appContext) > 0L
            ) {
                CurfewScheduler.scheduleFortressEndAlarm(
                    appContext,
                    FortressSessionController.getEndWall(appContext)
                )
            } else {
                CurfewScheduler.cancelFortressEndAlarm(appContext)
            }
            com.drmohammed.antiporn.fortress.engine.FortressKioskReconciler.reconcile(
                appContext,
                relaunchHost = false
            )
            if (CurfewEnforcer.isSnoozeActive(appContext)) {
                CurfewScheduler.scheduleCurfewSnoozeAlarm(
                    appContext,
                    CurfewEnforcer.getSnoozeEndWall(appContext)
                )
            } else {
                CurfewScheduler.cancelCurfewSnoozeAlarm(appContext)
            }
            CurfewEnforcer.syncBlockStateAsync(appContext)
            AppTimerCoordinator.getInstance(appContext).onBootOrTimeChanged()
            AppScheduleCoordinator.resolve(appContext).onBootOrTimeChanged()
            runCatching {
                GlobalContext.getOrNull()
                    ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                    ?.reconcileAllScheduledNotifications(appContext)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Timber.w(e, "Failed reconciling lock notifications after time drift correction")
            }
        }
    }

    /**
     * Executes heavy startup tasks (channels, WorkManager, cloud sync, trusted time init,
     * zero-trust watcher sync, setup watchdog, and DB/OTA cleanup) asynchronously on [applicationScope].
     */
    fun runDeferredStartup(application: Application, applicationScope: CoroutineScope) {
        applicationScope.launch(Dispatchers.IO) {
            runStartupStep("TrustedTimeProvider") {
                TrustedTimeProvider.initialize(application)
                TrustedTimeProvider.syncNowAsync(application)
            }
            runStartupStep("AppNotificationManager.createNotificationChannels") {
                AppNotificationManager.getInstance(application).createNotificationChannels()
            }
            runStartupStep("OtaInstallCompletionTracker.reconcilePreOtaVpn") {
                if (OtaInstallCompletionTracker.getPreOtaVpnState(application).pendingRestore) {
                    reconcileOtaCompletionAndVpnOnStartup(application)
                }
            }
            runStartupStep("CloudSyncManager.performSafeMigrationCheck") {
                CloudSyncManager.performSafeMigrationCheck(application, applicationScope)
            }
            runStartupStep("GuardianSupervisionCoordinator") {
                if (CloudSyncManager.isCloudSyncEnabled(application)) {
                    GuardianSupervisionCoordinator.getInstance(application).startSupervising()
                }
            }
            runStartupStep("FcmTopicSubscriptionManager") {
                FcmTopicSubscriptionManager.syncTopicsAsync(application)
            }
            runStartupStep("DeviceUnlockTracker.register") {
                GlobalContext.getOrNull()?.getOrNull<DeviceUnlockTracker>()?.register()
            }
            runStartupStep("PlusInstallIdProvider.recordDO") {
                GlobalContext.getOrNull()
                    ?.getOrNull<com.drmohammed.antiporn.plus.data.PlusInstallIdProvider>()
                    ?.recordDeviceOwnerActivatedIfNeeded()
            }
            runStartupStep("ZeroTrustForegroundWatcher.syncWatcherState") {
                ZeroTrustForegroundWatcher.syncWatcherState(application)
            }
            runStartupStep("PageShieldRuleStore.initialize") {
                com.drmohammed.antiporn.pageshield.rules.PageShieldRuleStore.initialize(application)
            }
            runStartupStep("FreezeCatalogStore.initialize") {
                com.drmohammed.antiporn.core.policy.FreezeCatalogStore.initialize(application)
            }
            repairStuckSetupState(application)
            runStartupStep("SelfPackageHealingGuard") {
                com.drmohammed.antiporn.core.engine.SelfPackageHealingGuard.healSelfBlocking(
                    context = application,
                    trigger = "app_startup"
                )
            }
            runStartupStep("schedulePeriodicWorkers") {
                schedulePeriodicWorkers(application)
            }
            runStartupStep("reconcileLockNotifications") {
                GlobalContext.getOrNull()
                    ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                    ?.reconcileAllScheduledNotifications(application)
            }

            runDatabaseAndOtaCleanup(application)
            checkPendingFreezeRecovery(application)
        }
    }

    private inline fun runStartupStep(stepName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Deferred startup step [%s] failed", stepName)
        }
    }

    private fun repairStuckSetupState(application: Application) {
        try {
            if (DeviceOwnerPromoter.isPromotionActive) {
                Timber.i("Promotion active; deferring setup state watchdog check")
                return
            }
            SetupStateRecoveryGuard.repairIfStuck(application)
        } catch (e: Exception) {
            Timber.w(e, "Setup state watchdog check failed")
        }
    }

    private fun schedulePeriodicWorkers(application: Application) {
        OtaUpdateWorker.schedule(application)
        CloudSyncWorker.schedule(application)
        WatchdogHealthWorker.schedule(application)
        PlusEntitlementSyncWorker.schedule(application)
        com.drmohammed.antiporn.work.PageShieldRulesSyncWorker.schedule(application)
        com.drmohammed.antiporn.work.FreezeCatalogSyncWorker.schedule(application)
        val plusManager = GlobalContext.getOrNull()
            ?.getOrNull<com.drmohammed.antiporn.plus.domain.PlusEntitlementManager>()
        if (plusManager != null && !plusManager.snapshot.value.isPlusActive && plusManager.hasPendingPaymentRequest()) {
            val submittedAtMs = plusManager.getMeterBaseline().submittedAtMs
            val nowMs = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(application)
            if (!PlusEntitlementSyncWorker.isPendingPollExpired(submittedAtMs, nowMs)) {
                PlusEntitlementSyncWorker.schedulePendingFastPoll(application)
            }
        }
        if (OtaChannelManager.isBetaEnabled(application)) {
            BetaTelemetryUploadWorker.schedule(application)
        }
    }

    private suspend fun runDatabaseAndOtaCleanup(application: Application) {
        try {
            runCatching {
                TelemetryExportHandler.clearStaleCrashDumpIfVersionUpgraded(application)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Timber.w(e, "Failed checking stale crash dump on application launch")
            }

            reconcileOtaCompletionAndVpnOnStartup(application)

            try {
                val purgedCount = OtaRepository.getInstance(application).purgeOtaCache(application)
                if (purgedCount > 0) {
                    Timber.i("Cleaned up %d obsolete OTA package(s) on application launch", purgedCount)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "Failed to purge OTA cache on application launch")
            }

            val db = HisnRoomDatabase.getInstance(application)
            val cutoff = TrustedTimeProvider.currentTimeMillis(application) - RETENTION_WINDOW_MS
            val pruned = db.diagnosticEventDao().pruneEventsOlderThan(cutoff)
            val capped = db.diagnosticEventDao().enforceMaxEventsCap(MAX_DIAGNOSTIC_EVENTS)
            val prunedNotifs = try {
                db.inAppNotificationDao().pruneOldNotifications(
                    maxKeep = MAX_KEEP_IN_APP_NOTIFS,
                    olderThanMs = cutoff
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "Failed to prune old in-app notifications")
                0
            }
            if (pruned > 0 || capped > 0 || prunedNotifs > 0) {
                Timber.i(
                    "Cleaned up database: diagPruned=%d, diagCapped=%d, notifsPruned=%d",
                    pruned,
                    capped,
                    prunedNotifs
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.w(e, "Failed to prune diagnostic events / notifications")
        }
    }

    private suspend fun reconcileOtaCompletionAndVpnOnStartup(application: Application) {
        runCatching {
            OtaInstallCompletionTracker.markInstallCompletedIfNeeded(
                context = application,
                source = OtaInstallCompletionTracker.SOURCE_APP_STARTUP
            )
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Timber.w(e, "Failed reconciling pending OTA completion on application launch")
        }

        runCatching {
            reconcilePostOtaVpnOnStartup(application)
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Timber.w(e, "Failed reconciling post-OTA VPN state on application launch")
        }
    }

    /**
     * Restores a paused pre-OTA VPN immediately on app startup when no OTA install is pending
     * (covering cases where `INSTALL_SUCCESS` was reconciled earlier or `MY_PACKAGE_REPLACED`
     * was delayed/dropped by the OEM), or delegates to stale-timeout protection while an install
     * is still recorded as pending.
     */
    internal fun reconcilePostOtaVpnOnStartup(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return if (!OtaInstallCompletionTracker.hasPendingInstall(appContext)) {
            PreOtaVpnSafeShutdownCoordinator.restoreVpnAfterOtaIfNeeded(
                appContext,
                "APP_STARTUP_RECONCILE"
            )
        } else {
            PreOtaVpnSafeShutdownCoordinator.restoreIfStaleTimeoutElapsed(appContext)
        }
    }

    private fun checkPendingFreezeRecovery(application: Application) {
        try {
            if (DeviceOwnerPromoter.isPromotionActive) return
            val stranded = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(application)
            val nm = application.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (stranded.isEmpty()) {
                nm?.cancel(NotificationRegistry.EVENT_FREEZE_RECOVERY_ID)
                return
            }
            val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    application,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            if (!canNotify) return

            val wizardIntent = Intent(application, ProvisioningWizardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ProvisioningWizardActivity.EXTRA_SHOW_RECOVERY_DIALOG, true)
            }
            val notification = AdbPairingNotificationFactory.buildFreezeRecoveryNotification(
                context = application,
                affectedCount = stranded.size,
                wizardIntent = wizardIntent
            )
            nm?.notify(NotificationRegistry.EVENT_FREEZE_RECOVERY_ID, notification)
        } catch (e: Exception) {
            Timber.w(e, "Failed checking freeze recovery state on application launch")
        }
    }
}
