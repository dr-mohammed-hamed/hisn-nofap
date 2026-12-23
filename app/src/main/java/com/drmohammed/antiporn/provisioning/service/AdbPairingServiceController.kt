package com.drmohammed.antiporn.provisioning.service

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates lifecycle starts, ownership-checked stops, mDNS refreshes, and sticky-outcome
 * reconciliation for [AdbPairingNotificationService].
 */
internal object AdbPairingServiceController {

    private const val TAG = "AntiPorn_PairingCtrl"

    @Volatile var activeInstance: WeakReference<AdbPairingNotificationService>? = null
    internal val pendingStartCount = AtomicInteger(0)
    internal val startSequence = AtomicLong(0L)
    @Volatile internal var pendingStopBeforeBind: Boolean = false
    @Volatile internal var pendingStartFlowMode: WirelessAdbFlowMode? = null

    fun isProcessForegrounded(): Boolean = try {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed checking process foreground state")
        false
    }

    fun broadcastFgsStartFailed(context: Context, error: Throwable) {
        val appCtx = context.applicationContext ?: context
        val message = runCatching { appCtx.getString(R.string.provisioning_fgs_start_failed) }
            .getOrDefault("Could not start the activation helper in the background.")
        Timber.tag(TAG).w(error, "Broadcasting FGS start failure fallback")
        runCatching {
            appCtx.sendBroadcast(Intent(AdbPairingNotificationService.ACTION_FGS_START_FAILED).apply {
                setPackage(appCtx.packageName)
                putExtra(AdbPairingNotificationService.EXTRA_FGS_ERROR_MESSAGE, message)
            })
        }
    }

    fun reportConnectDiscoveryAttempt(attempt: Int) {
        if (attempt !in 1..2) return
        val svc = activeInstance?.get() ?: return
        svc.postToMain {
            if (svc.isLive() && activeInstance?.get() === svc && svc.isServicePromoting() && DeviceOwnerPromoter.isPromotionActive) {
                try {
                    (svc.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(
                        AdbPairingNotificationService.PAIRING_PROMPT_NOTIFICATION_ID,
                        AdbPairingNotificationFactory.buildInProgressNotification(svc, attempt, svc.activeFlowMode())
                    )
                } catch (se: SecurityException) {
                    Timber.tag(TAG).w(se, "Missing permission to update connect discovery notification")
                }
            }
        }
    }

    fun refreshNotificationState(context: Context) {
        if (AdbPairingNotificationService.capturedPairingPort <= 0) return
        val svc = activeInstance?.get()
        if (svc != null && svc.isLive()) {
            svc.postToMain {
                if (svc.isLive()) {
                    svc.refreshPromptIfAvailable()
                }
            }
            return
        }
        if (!isProcessForegrounded()) {
            Timber.tag(TAG).d("Skipping ACTION_REFRESH_ACK_STATE FGS start while app is backgrounded")
            return
        }
        val appCtx = context.applicationContext ?: context
        val intent = Intent(appCtx, AdbPairingNotificationService::class.java).apply {
            action = AdbPairingNotificationService.ACTION_REFRESH_ACK_STATE
        }
        pendingStopBeforeBind = false
        pendingStartCount.incrementAndGet()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appCtx.startForegroundService(intent) else appCtx.startService(intent)
        } catch (e: Exception) {
            pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            Timber.tag(TAG).w(e, "Failed starting service for ACTION_REFRESH_ACK_STATE")
        }
    }

    fun clearStickyOutcome(context: Context, suppressReprompt: Boolean = false) {
        AdbPairingNotificationService.pendingStickyOutcome = null
        activeInstance?.get()?.takeIf { it.isLive() }?.let { svc ->
            // N20: Clear sticky state synchronously under promptState lock BEFORE posting UI/notification
            // cancellation so an immediate retryAlreadyPaired() locking promotionMutex cannot reject it.
            val snapshot = svc.clearStickyOutcomeSync(
                isExternalPromotionActive = DeviceOwnerPromoter.isPromotionActive,
                refreshPrompt = !suppressReprompt
            )
            svc.postToMain {
                if (svc.isLive()) {
                    AdbPairingOutcomeDispatcher.dispatchClearSticky(
                        svc,
                        snapshot,
                        svc.activeFlowMode(),
                        svc.activeAllowDirectEnable(),
                        isServicePromoting = svc.isServicePromoting(),
                        attemptToken = svc.currentOrRotatedAttemptToken()
                    )
                }
            }
            return
        }
        if (!DeviceOwnerPromoter.isPromotionActive) {
            AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(context)
        }
    }

    fun refreshMdns(
        context: Context,
        forConnectPort: Boolean = false,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false,
        allowServiceStart: Boolean = true
    ) {
        if (!forConnectPort && (AdbPairingNotificationService.capturedPairingPort > 0 || DeviceOwnerPromoter.isPromotionActive)) return
        if (forConnectPort && AdbPairingNotificationService.capturedConnectPort > 0) return
        val svc = activeInstance?.get()
        if (svc != null && svc.isLive()) {
            svc.postToMain {
                svc.restartMdnsIfNeeded(forConnectPort)
            }
            return
        }
        if (!allowServiceStart || !isProcessForegrounded()) {
            Timber.tag(TAG).d(
                "Skipping refreshMdns service start (allowServiceStart=%b, foreground=%b)",
                allowServiceStart,
                isProcessForegrounded()
            )
            return
        }
        start(context.applicationContext ?: context, flowMode = flowMode, allowDirectEnable = allowDirectEnable)
    }

    fun start(
        context: Context,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        allowDirectEnable: Boolean = false
    ) {
        val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
            action = AdbPairingNotificationService.ACTION_START_SERVICE
            putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
            putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
        }
        pendingStartFlowMode = flowMode
        startSequence.incrementAndGet()
        pendingStopBeforeBind = false
        pendingStartCount.incrementAndGet()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        } catch (e: Exception) {
            pendingStartCount.updateAndGet { c -> if (c > 0) c - 1 else 0 }
            Timber.tag(TAG).w(e, "Failed starting AdbPairingNotificationService")
            broadcastFgsStartFailed(context, e)
        }
    }

    fun shouldStopServiceForOwner(
        isDeviceOwner: Boolean,
        activeFlowMode: WirelessAdbFlowMode?,
        expectedMode: WirelessAdbFlowMode,
        isServicePromoting: Boolean,
        isExternalPromotionActive: Boolean
    ): Boolean =
        (expectedMode != WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING || !isDeviceOwner) &&
            activeFlowMode == expectedMode &&
            !isServicePromoting &&
            !isExternalPromotionActive

    fun isServiceActive(): Boolean = activeInstance?.get()?.isLive() == true

    fun stopIfOwnedBy(context: Context, expectedMode: WirelessAdbFlowMode): Boolean {
        val expectedSeq = startSequence.get()
        val svc = activeInstance?.get()
        if (svc == null) {
            if (pendingStartCount.get() > 0 && pendingStartFlowMode == expectedMode) {
                val shouldCancelPending = shouldStopServiceForOwner(
                    isDeviceOwner = SafeDpmGateway.isDeviceOwner(context),
                    activeFlowMode = pendingStartFlowMode,
                    expectedMode = expectedMode,
                    isServicePromoting = false,
                    isExternalPromotionActive = DeviceOwnerPromoter.isPromotionActive
                )
                if (!shouldCancelPending) return false
                pendingStopBeforeBind = true
                val racedSvc = activeInstance?.get()
                if (racedSvc != null && racedSvc.isLive()) {
                    pendingStopBeforeBind = false
                    postValidatedOwnedStop(racedSvc, expectedMode, expectedSeq)
                }
                return true
            }
            return false
        }
        if (!svc.isLive()) return false
        val shouldStop = shouldStopServiceForOwner(
            isDeviceOwner = SafeDpmGateway.isDeviceOwner(context),
            activeFlowMode = svc.activeFlowMode(),
            expectedMode = expectedMode,
            isServicePromoting = svc.isServicePromoting(),
            isExternalPromotionActive = DeviceOwnerPromoter.isPromotionActive
        )
        if (!shouldStop) return false
        postValidatedOwnedStop(svc, expectedMode, expectedSeq)
        return true
    }

    private fun postValidatedOwnedStop(
        svc: AdbPairingNotificationService,
        expectedMode: WirelessAdbFlowMode,
        expectedSeq: Long
    ) {
        svc.postToMain {
            if (svc.isLive() &&
                startSequence.get() == expectedSeq &&
                shouldStopServiceForOwner(
                    isDeviceOwner = SafeDpmGateway.isDeviceOwner(svc),
                    activeFlowMode = svc.activeFlowMode(),
                    expectedMode = expectedMode,
                    isServicePromoting = svc.isServicePromoting(),
                    isExternalPromotionActive = DeviceOwnerPromoter.isPromotionActive
                )
            ) {
                svc.stopSafelyFromController()
            }
        }
    }

    fun stop(context: Context) {
        val expectedSeq = startSequence.get()
        try {
            val svc = activeInstance?.get()
            if (svc != null && !svc.isDestroyedFlag()) {
                svc.postToMain {
                    if (!svc.isDestroyedFlag() && startSequence.get() == expectedSeq) {
                        svc.stopSafelyFromController()
                    }
                }
                return
            }
            if (pendingStartCount.get() > 0) {
                pendingStopBeforeBind = true
                val racedSvc = activeInstance?.get()
                if (racedSvc != null && !racedSvc.isDestroyedFlag()) {
                    pendingStopBeforeBind = false
                    racedSvc.postToMain {
                        if (!racedSvc.isDestroyedFlag() && startSequence.get() == expectedSeq) {
                            racedSvc.stopSafelyFromController()
                        }
                    }
                }
                return
            }
            AdbPairingOutcomeDispatcher.cancelPairingPromptNotification(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed stopping AdbPairingNotificationService")
        }
    }
}
