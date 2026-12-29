package com.drmohammed.antiporn.ota.installer

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.StandaloneDotEnforcer
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Coordinates safe VPN & Always-On teardown immediately before a self-update PackageInstaller
 * session commits, preventing Android 16/17 VPN Package-Update UID Lockout (#441315112),
 * and restores protection idempotently once the update completes, fails, or times out.
 *
 * Anti-Bypass Invariant: Private DNS via DevicePolicyManager remains locked before, during,
 * and after the brief VPN pause.
 */
object PreOtaVpnSafeShutdownCoordinator {

    private const val TAG = "AntiPorn_PreOtaVpn"
    internal const val NETD_SETTLE_DELAY_MS = 350L
    internal const val DEFAULT_MAX_PENDING_MS = 2 * 60_000L
    internal const val ACTIVE_INSTALL_PAUSE_MAX_MS = 3 * 60_000L
    internal const val ABANDONED_INSTALL_MAX_PENDING_MS = 10 * 60_000L

    private val lock = Any()
    private val isRestoringOnCurrentThread = ThreadLocal<Boolean>()

    @VisibleForTesting
    @Volatile
    internal var isVpnActiveProvider: (Context) -> Boolean = {
        CurfewBlackholeVpnService.isServiceOrTunnelActive()
    }

    @VisibleForTesting
    @Volatile
    internal var getAlwaysOnVpnPackageProvider: (Context) -> String? = { ctx ->
        SafeDpmGateway.getAlwaysOnVpnPackageBlocking(ctx, recordSuccess = false).getOrNull()
    }

    @VisibleForTesting
    @Volatile
    internal var clearAlwaysOnVpnPackageProvider: (Context) -> Boolean = { ctx ->
        SafeDpmGateway.setAlwaysOnVpnPackageBlocking(ctx, null, false).isSuccess
    }

    @VisibleForTesting
    @Volatile
    internal var ensurePrivateDnsInvariantProvider: (Context) -> Unit = { ctx ->
        ensurePrivateDnsPolicyLocked(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var stopVpnServiceProvider: (Context) -> Boolean = { ctx ->
        CurfewBlackholeVpnService.forceReleaseVpnAndAwait(ctx, 1500L)
    }

    @VisibleForTesting
    @Volatile
    internal var sleepMsProvider: (Long) -> Unit = { ms ->
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    @VisibleForTesting
    @Volatile
    internal var restoreVpnAndPolicyProvider: (Context) -> Unit = { ctx ->
        CurfewBlackholeVpnService.syncPolicy(ctx)
        ProtectionEngine.applyAllAsync(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var hasPendingInstallProvider: (Context) -> Boolean = { ctx ->
        OtaInstallCompletionTracker.hasPendingInstall(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var saveStateProvider: (Context, Boolean, Boolean, Long) -> Unit = { ctx, pending, hadAlwaysOn, pausedAtMs ->
        OtaInstallCompletionTracker.savePreOtaVpnState(ctx, pending, hadAlwaysOn, pausedAtMs)
    }

    @VisibleForTesting
    @Volatile
    internal var readStateProvider: (Context) -> OtaInstallCompletionTracker.PreOtaVpnState = { ctx ->
        OtaInstallCompletionTracker.getPreOtaVpnState(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var clearStateProvider: (Context) -> Unit = { ctx ->
        OtaInstallCompletionTracker.clearPreOtaVpnState(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var recordBootMarkerProvider: (Context) -> Unit = { ctx ->
        AppNetworkHealthMonitor.recordOtaInstallBootMarker(ctx)
    }

    @VisibleForTesting
    @Volatile
    internal var recordNetworkEventProvider: (Context, String, Boolean, String?, String?) -> Unit = { ctx, action, ok, details, err ->
        BlackBoxRecorder.recordNetwork(ctx, action, isSuccess = ok, details = details, error = err)
    }

    @VisibleForTesting
    @Volatile
    internal var wallClockMsProvider: () -> Long = { System.currentTimeMillis() }

    /**
     * Prepares the device for an imminent OTA self-update commit.
     *
     * Stamps the OTA boot marker and, if Hisn's VPN or Always-On VPN package is active,
     * ensures Private DNS stays locked, clears Always-On, stops the VPN service, and
     * briefly waits for `netd` to settle before PackageInstaller replaces the UID.
     *
     * @return `true` if the VPN / Always-On was paused, `false` if neither was active.
     */
    fun prepareForOtaInstall(context: Context): Boolean = synchronized(lock) {
        val appContext = context.applicationContext ?: context
        runCatching { recordBootMarkerProvider(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Failed recording OTA boot marker") }

        val vpnActive = runCatching { isVpnActiveProvider(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Failed checking VPN active state before OTA") }
            .getOrDefault(false)
        val alwaysOnPkg = runCatching { getAlwaysOnVpnPackageProvider(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Failed reading Always-On VPN package before OTA") }
            .getOrNull()
        val hadAlwaysOn = alwaysOnPkg == appContext.packageName

        if (!vpnActive && !hadAlwaysOn) {
            return@synchronized false
        }

        val nowMs = wallClockMsProvider()
        saveStateProvider(appContext, true, hadAlwaysOn, nowMs)

        runCatching { ensurePrivateDnsInvariantProvider(appContext) }
            .onFailure { Timber.tag(TAG).w(it, "Failed ensuring Private DNS invariant before OTA") }

        val alwaysOnCleared = if (hadAlwaysOn) {
            runCatching { clearAlwaysOnVpnPackageProvider(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Failed clearing Always-On VPN package before OTA") }
                .getOrDefault(false)
        } else {
            true
        }

        val vpnStopped = if (vpnActive) {
            runCatching { stopVpnServiceProvider(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Failed stopping VPN service before OTA") }
                .getOrDefault(false)
        } else {
            true
        }

        sleepMsProvider(NETD_SETTLE_DELAY_MS)

        runCatching {
            recordNetworkEventProvider(
                appContext,
                "PRE_OTA_VPN_PAUSED",
                true,
                "vpnActive=$vpnActive, hadAlwaysOn=$hadAlwaysOn, alwaysOnCleared=$alwaysOnCleared, vpnStopped=$vpnStopped",
                null
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording PRE_OTA_VPN_PAUSED") }

        Timber.tag(TAG).i(
            "Pre-OTA VPN safe shutdown complete (vpnActive=%s, hadAlwaysOn=%s, alwaysOnCleared=%s, vpnStopped=%s)",
            vpnActive,
            hadAlwaysOn,
            alwaysOnCleared,
            vpnStopped
        )
        true
    }

    /**
     * Idempotently restores VPN & Always-On policy after OTA completion, failure, or cancellation.
     * Clears `pending_vpn_restore_after_ota` BEFORE triggering restoration so re-entrant policy
     * evaluations (e.g. `CurfewBlackholeVpnService.syncPolicy` -> `evaluateRequiredMode` ->
     * `isPreOtaPauseActive`) cannot recurse infinitely or observe a stale pause flag.
     *
     * @return `true` if a pending restoration was triggered, `false` if none was pending.
     */
    fun restoreVpnAfterOtaIfNeeded(context: Context, source: String): Boolean {
        if (isRestoringOnCurrentThread.get() == true) {
            return false
        }
        val appContext = context.applicationContext ?: context
        val state = synchronized(lock) {
            val current = readStateProvider(appContext)
            if (!current.pendingRestore) {
                return false
            }
            val cleared = runCatching { clearStateProvider(appContext) }
                .onFailure { Timber.tag(TAG).w(it, "Failed clearing pre-OTA VPN state before restore (source=%s)", source) }
                .isSuccess
            if (!cleared) {
                return false
            }
            current
        }

        Timber.tag(TAG).i("Restoring VPN & Always-On policy after OTA (source=%s, hadAlwaysOn=%s)", source, state.hadAlwaysOn)
        isRestoringOnCurrentThread.set(true)
        try {
            runCatching { restoreVpnAndPolicyProvider(appContext) }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    Timber.tag(TAG).w(err, "Failed restoring VPN & Always-On policy after OTA (source=%s)", source)
                }
        } finally {
            isRestoringOnCurrentThread.remove()
        }

        runCatching {
            recordNetworkEventProvider(
                appContext,
                "POST_OTA_VPN_RESTORED",
                true,
                "source=$source, hadAlwaysOn=${state.hadAlwaysOn}",
                null
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording POST_OTA_VPN_RESTORED") }

        return true
    }

    /**
     * Watchdog safety hook: if `pending_vpn_restore_after_ota` has remained `true` for longer
     * than [maxPendingMs] without an active install session, automatically restores VPN.
     *
     * @return `true` if stale state was detected and restoration was triggered.
     */
    fun restoreIfStaleTimeoutElapsed(
        context: Context,
        maxPendingMs: Long = DEFAULT_MAX_PENDING_MS
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val shouldRestore = synchronized(lock) {
            val state = readStateProvider(appContext)
            if (!state.pendingRestore) {
                return false
            }
            val elapsedMs = wallClockMsProvider() - state.pausedAtMs
            if (hasPendingInstallProvider(appContext) && (elapsedMs < 0L || elapsedMs < ABANDONED_INSTALL_MAX_PENDING_MS)) {
                return false
            }
            if (state.pausedAtMs > 0L && elapsedMs in 0L until maxPendingMs) {
                return false
            }
            true
        }
        return if (shouldRestore) {
            restoreVpnAfterOtaIfNeeded(appContext, "STALE_TIMEOUT")
        } else {
            false
        }
    }

    /**
     * Returns `true` while a pre-OTA VPN pause is actively within its strictly bounded
     * installation window, preventing policy syncs from re-arming the VPN mid-install.
     * Triggers restoration if the pause state is stale, expired, or clock-skewed.
     */
    fun isPreOtaPauseActive(context: Context): Boolean {
        if (isRestoringOnCurrentThread.get() == true) {
            return false
        }
        val appContext = context.applicationContext ?: context
        val shouldRestoreExpired = synchronized(lock) {
            val state = readStateProvider(appContext)
            if (!state.pendingRestore) {
                return false
            }
            val elapsedMs = wallClockMsProvider() - state.pausedAtMs
            val maxPauseMs = if (hasPendingInstallProvider(appContext)) {
                ACTIVE_INSTALL_PAUSE_MAX_MS
            } else {
                DEFAULT_MAX_PENDING_MS
            }
            if (state.pausedAtMs > 0L && elapsedMs in 0L until maxPauseMs) {
                return true
            }
            true
        }
        if (shouldRestoreExpired) {
            restoreVpnAfterOtaIfNeeded(appContext, "PAUSE_GUARD_EXPIRED")
        }
        return false
    }

    private fun ensurePrivateDnsPolicyLocked(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!SafeDpmGateway.isDeviceOwner(context)) return
        val restored = AlwaysOnVpnPolicyBridge.restoreDnsShieldOnCurfewRelease(context)
        if (!restored) {
            StandaloneDotEnforcer.preArmStandaloneDotFailClosed(context)
        }
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(lock) {
            isVpnActiveProvider = { CurfewBlackholeVpnService.isServiceOrTunnelActive() }
            getAlwaysOnVpnPackageProvider = { ctx ->
                SafeDpmGateway.getAlwaysOnVpnPackageBlocking(ctx, recordSuccess = false).getOrNull()
            }
            clearAlwaysOnVpnPackageProvider = { ctx ->
                SafeDpmGateway.setAlwaysOnVpnPackageBlocking(ctx, null, false).isSuccess
            }
            ensurePrivateDnsInvariantProvider = { ctx -> ensurePrivateDnsPolicyLocked(ctx) }
            stopVpnServiceProvider = { ctx -> CurfewBlackholeVpnService.forceReleaseVpnAndAwait(ctx, 1500L) }
            sleepMsProvider = { ms ->
                try {
                    Thread.sleep(ms)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            restoreVpnAndPolicyProvider = { ctx ->
                CurfewBlackholeVpnService.syncPolicy(ctx)
                ProtectionEngine.applyAllAsync(ctx)
            }
            hasPendingInstallProvider = { ctx -> OtaInstallCompletionTracker.hasPendingInstall(ctx) }
            saveStateProvider = { ctx, pending, hadAlwaysOn, pausedAtMs ->
                OtaInstallCompletionTracker.savePreOtaVpnState(ctx, pending, hadAlwaysOn, pausedAtMs)
            }
            readStateProvider = { ctx -> OtaInstallCompletionTracker.getPreOtaVpnState(ctx) }
            clearStateProvider = { ctx -> OtaInstallCompletionTracker.clearPreOtaVpnState(ctx) }
            recordBootMarkerProvider = { ctx -> AppNetworkHealthMonitor.recordOtaInstallBootMarker(ctx) }
            recordNetworkEventProvider = { ctx, action, ok, details, err ->
                BlackBoxRecorder.recordNetwork(ctx, action, isSuccess = ok, details = details, error = err)
            }
            wallClockMsProvider = { System.currentTimeMillis() }
            isRestoringOnCurrentThread.remove()
        }
    }
}
