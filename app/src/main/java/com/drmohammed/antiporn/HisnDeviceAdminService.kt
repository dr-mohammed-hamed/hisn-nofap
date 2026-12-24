package com.drmohammed.antiporn

import android.app.NotificationManager
import android.app.admin.DeviceAdminService
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime
import com.drmohammed.antiporn.watchdog.WatchdogOrchestrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Official Google Android Enterprise [DeviceAdminService] implementation (API 26+).
 *
 * Automatically bound by Android's DevicePolicyManagerService (DPMS) with
 * BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE flags. This maintains constant foreground priority
 * for the AntiPorn process, exempts it from App Hibernation and Background Execution limits,
 * and hosts all real-time system observers with ZERO startForeground() calls and ZERO ongoing notifications.
 */
@RequiresApi(Build.VERSION_CODES.O)
class HisnDeviceAdminService : DeviceAdminService() {

    companion object {
        private const val TAG = "AntiPorn_DeviceAdminService"

        @Volatile
        var isBound: Boolean = false
            private set

        private val legacyChannelCleaned = AtomicBoolean(false)
    }

    override fun onCreate() {
        super.onCreate()
        Timber.tag(TAG).i("HisnDeviceAdminService created / bound by DPMS")

        val appContext = applicationContext ?: this
        if (!SafeDpmGateway.isDeviceOwner(appContext) || ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).w("System not in Device Owner state or teardown in progress. Bypassing watchdog attach.")
            isBound = false
            return
        }

        isBound = true

        // 0. Run self-package healing & Device Owner branding refresh immediately off Main Thread
        val healingScope = (appContext as? AntiPornApplication)?.applicationScope
        if (healingScope != null) {
            com.drmohammed.antiporn.core.engine.SelfPackageHealingGuard.healSelfAsync(
                context = appContext,
                scope = healingScope,
                trigger = "device_admin_service_create"
            )
        } else {
            Timber.tag(TAG).w("Application scope unavailable; skipping async self-healing")
        }

        // 1. Attach primary watchdog runtime
        ProtectionWatchdogRuntime.attach(
            context = appContext,
            host = ProtectionWatchdogRuntime.WatchdogHost.DEVICE_ADMIN_SERVICE
        )
        com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.syncForegroundPresentation()
        val requiredVpnMode = com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.evaluateRequiredMode(appContext)
        if (requiredVpnMode == com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY) {
            if (com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.canRunDnsVpnSilently(
                    context = appContext,
                    isDeviceOwnerProvider = { true }
                )
            ) {
                com.drmohammed.antiporn.curfew.SilentVpnBindingController.bindIfNeeded(appContext)
            } else {
                com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.start(appContext)
            }
        }

        // 2. Seamless OTA Migration / Fallback cleanup:
        // If legacy DnsWatchdogService is running with an active notification, stop it immediately
        // unless Background Keep-Alive FGS is required for idle VPN mode.
        if (WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(
                context = appContext,
                isDeviceOwnerProvider = { true },
                requiredVpnModeProvider = { requiredVpnMode }
            )
        ) {
            if (!DnsWatchdogService.isRunning) {
                WatchdogOrchestrator.startKeepAliveFgs(appContext)
            }
        } else if (DnsWatchdogService.isRunning) {
            try {
                Timber.tag(TAG).i("Stopping legacy DnsWatchdogService after successful DeviceAdminService binding.")
                stopService(Intent(appContext, DnsWatchdogService::class.java))
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error stopping legacy DnsWatchdogService")
            }
        }

        // 3. Post-OTA cleanup: delete legacy watchdog notification channel if it exists (once per process)
        val appScope = (appContext as? AntiPornApplication)?.applicationScope
        if (appScope != null && legacyChannelCleaned.compareAndSet(false, true)) {
            appScope.launch(Dispatchers.IO) {
                try {
                    val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.deleteNotificationChannel(NotificationRegistry.CHANNEL_ID_WATCHDOG)
                } catch (e: CancellationException) {
                    legacyChannelCleaned.set(false)
                    throw e
                } catch (e: Exception) {
                    legacyChannelCleaned.set(false)
                    Timber.tag(TAG).w(e, "Error deleting legacy watchdog notification channel")
                }
            }
        }

        // 4. Record successful binding in Black Box Flight Recorder
        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_SHIELD,
            actionName = "WATCHDOG_DEVICE_ADMIN_BOUND",
            isSuccess = true,
            metadata = "sdkInt=${Build.VERSION.SDK_INT}"
        )
    }

    override fun onDestroy() {
        Timber.tag(TAG).w("HisnDeviceAdminService destroyed / unbound by DPMS")
        isBound = false
        val appContext = applicationContext ?: this
        val requiredMode = com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.evaluateRequiredMode(appContext)
        if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress &&
            requiredMode != com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.VpnMode.IDLE
        ) {
            // Promote synchronously to started FGS before releasing the silent keep-alive binding.
            com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService.start(appContext)
        } else {
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.syncForegroundPresentation()
        }

        ProtectionWatchdogRuntime.detach(ProtectionWatchdogRuntime.WatchdogHost.DEVICE_ADMIN_SERVICE)
        if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress &&
            com.drmohammed.antiporn.telemetry.SafeDpmGateway.isDeviceOwner(appContext)
        ) {
            if (DnsWatchdogService.isRunning &&
                com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(appContext)
            ) {
                ProtectionWatchdogRuntime.attach(
                    context = appContext,
                    host = ProtectionWatchdogRuntime.WatchdogHost.FGS_FALLBACK
                )
            } else {
                com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.ensureActive(appContext)
            }
        }

        BlackBoxRecorder.record(
            context = appContext,
            tag = BlackBoxRecorder.TAG_SHIELD,
            actionName = "WATCHDOG_DEVICE_ADMIN_UNBOUND",
            isSuccess = true
        )

        com.drmohammed.antiporn.curfew.SilentVpnBindingController.unbind(appContext)
        super.onDestroy()
    }
}
