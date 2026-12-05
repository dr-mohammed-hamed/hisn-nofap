package com.drmohammed.antiporn.curfew

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import com.drmohammed.antiporn.DnsWatchdogService
import com.drmohammed.antiporn.HisnDeviceAdminService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.curfew.notification.ProtectionNotificationCoordinator
import timber.log.Timber

/**
 * Handles foreground promotion, silent bound-mode demotion, and OS FGS failure recovery
 * for [CurfewBlackholeVpnService], keeping the VPN service below the 1,000-line ceiling.
 */
internal object CurfewVpnForegroundHandler {

    private const val TAG = "CurfewBlackholeVpn"

    fun safeStartForegroundNotification(
        service: CurfewBlackholeVpnService,
        foregroundLock: Any,
        currentMode: CurfewBlackholeVpnService.VpnMode,
        onForegroundStateChanged: (Boolean) -> Unit
    ) {
        synchronized(foregroundLock) {
            try {
                val notification = ProtectionNotificationCoordinator.buildProtectionNotification(service)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    try {
                        service.startForeground(
                            CurfewBlackholeVpnService.NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                        )
                    } catch (se: SecurityException) {
                        Timber.tag(TAG).w(se, "systemExempted FGS denied; falling back to specialUse")
                        service.startForeground(
                            CurfewBlackholeVpnService.NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    }
                } else {
                    service.startForeground(CurfewBlackholeVpnService.NOTIFICATION_ID, notification)
                }
                onForegroundStateChanged(true)
            } catch (e: Exception) {
                val appCtx = service.applicationContext ?: service
                onForegroundStateChanged(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is android.app.ForegroundServiceStartNotAllowedException
                ) {
                    Timber.tag(TAG).w(e, "FGS promotion rejected by OS background restrictions")
                    if (currentMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY &&
                        CurfewVpnStateCoordinator.canRunDnsVpnSilently(appCtx)
                    ) {
                        SilentVpnBindingController.bindIfNeeded(appCtx)
                    }
                } else {
                    Timber.tag(TAG).e(e, "Failed promoting CurfewBlackholeVpnService to foreground")
                }
                runCatching {
                    BlackBoxRecorder.record(
                        context = appCtx,
                        tag = BlackBoxRecorder.TAG_NETWORK,
                        actionName = "VPN_FGS_PROMOTE_FAILED",
                        isSuccess = false,
                        errorDetails = "${e.javaClass.simpleName}: ${e.message}"
                    )
                }.onFailure { Timber.tag(TAG).d(it, "BlackBox VPN_FGS_PROMOTE_FAILED record skipped") }
            }
        }
    }

    fun syncForegroundPresentation(
        service: CurfewBlackholeVpnService,
        foregroundLock: Any,
        isServiceDestroyed: Boolean,
        isServiceRevoked: Boolean,
        currentMode: CurfewBlackholeVpnService.VpnMode,
        isForegroundActive: () -> Boolean,
        onForegroundStateChanged: (Boolean) -> Unit
    ) {
        val appContext = service.applicationContext ?: service
        if (isServiceDestroyed || isServiceRevoked || ProtectionTransitionGuard.isTeardownInProgress) return
        if (currentMode == CurfewBlackholeVpnService.VpnMode.IDLE) return
        if (currentMode == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY &&
            CurfewVpnStateCoordinator.canRunDnsVpnSilently(appContext)
        ) {
            demoteFromForegroundSilently(
                service = service,
                appContext = appContext,
                foregroundLock = foregroundLock,
                isForegroundActive = isForegroundActive,
                onForegroundStateChanged = onForegroundStateChanged
            )
        } else {
            safeStartForegroundNotification(
                service = service,
                foregroundLock = foregroundLock,
                currentMode = currentMode,
                onForegroundStateChanged = onForegroundStateChanged
            )
            if (DnsWatchdogService.isRunning &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                HisnDeviceAdminService.isBound
            ) {
                runCatching {
                    appContext.stopService(Intent(appContext, DnsWatchdogService::class.java))
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Failed stopping DnsWatchdogService after VPN foreground promotion")
                }
            }
        }
    }

    fun demoteFromForegroundSilently(
        service: CurfewBlackholeVpnService,
        appContext: Context,
        foregroundLock: Any,
        isForegroundActive: () -> Boolean,
        onForegroundStateChanged: (Boolean) -> Unit
    ) {
        synchronized(foregroundLock) {
            if (!SilentVpnBindingController.bindIfNeeded(appContext)) {
                Timber.tag(TAG).w("Cannot demote VPN service to silent mode: silent binding failed; keeping foreground")
                return
            }
            try {
                if (isForegroundActive()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    } else {
                        @Suppress("DEPRECATION")
                        service.stopForeground(true)
                    }
                    onForegroundStateChanged(false)
                }
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(CurfewBlackholeVpnService.NOTIFICATION_ID)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed demoting VPN service to silent bound mode")
            }
        }
    }
}
