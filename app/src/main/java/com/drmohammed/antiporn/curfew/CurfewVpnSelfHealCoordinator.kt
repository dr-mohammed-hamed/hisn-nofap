package com.drmohammed.antiporn.curfew

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.network.DataSaverGuard
import com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
import com.drmohammed.antiporn.core.network.dns.DnsResilienceManager
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates atomic tunnel self-heal retries and anti-bypass-verified fallback to
 * Standalone Private DNS when [CurfewBlackholeVpnService] encounters repeated
 * `VpnService.protect()` or Data Saver `EACCES` socket blocks.
 */
internal class CurfewVpnSelfHealCoordinator(
    private val clockMs: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    },
    private val physicalNetworkReadyProvider: (Context) -> Boolean = { ctx ->
        PhysicalNetworkResolver.isPhysicalNetworkReadyForProtectFailure(ctx, clockMs = clockMs)
    }
) {
    companion object {
        private const val TAG = "AntiPorn_VpnSelfHeal"
        private const val SELF_HEAL_COOLDOWN_MS = 15_000L
        private const val MAX_REBUILD_ATTEMPTS_BEFORE_FALLBACK = 1
    }

    private val consecutiveSelfHealRebuilds = AtomicInteger(0)
    private val lastSelfHealElapsedMs = AtomicLong(Long.MIN_VALUE)

    fun onUpstreamQuerySucceeded() {
        consecutiveSelfHealRebuilds.set(0)
    }

    fun resetOnModeExit() {
        consecutiveSelfHealRebuilds.set(0)
    }

    fun handleTunnelSelfHealRequest(
        appContext: Context,
        reason: String,
        serviceScope: CoroutineScope,
        onScheduleForceRebuild: () -> Unit,
        onStopAfterPrivateDnsFallback: () -> Unit
    ) {
        if (!PhysicalNetworkResolver.shouldBypassNetworkReadinessForReason(reason) &&
            !physicalNetworkReadyProvider(appContext)
        ) {
            Timber.tag(TAG).d(
                "Suppressing premature tunnel self-heal (%s): physical network not ready/validated",
                reason
            )
            return
        }
        if (!tryAcquireCooldownSlot()) return

        val isDataSaverBlocked = DataSaverGuard.isAppBlockedByDataSaver(appContext)
        if (reason == "socket_eacces" && isDataSaverBlocked) {
            attemptAntiBypassSafeFallback(
                appContext = appContext,
                reason = "data_saver_eacces",
                serviceScope = serviceScope,
                onStopAfterPrivateDnsFallback = onStopAfterPrivateDnsFallback
            )
            return
        }

        val attempt = consecutiveSelfHealRebuilds.incrementAndGet()
        if (attempt <= MAX_REBUILD_ATTEMPTS_BEFORE_FALLBACK) {
            Timber.tag(TAG).w("Tunnel self-heal requested ($reason); scheduling forceRebuild (attempt=$attempt)")
            BlackBoxRecorder.recordNetwork(
                appContext,
                "VPN_SELF_HEAL_REBUILD",
                true,
                "reason=$reason, attempt=$attempt"
            )
            onScheduleForceRebuild()
        } else {
            attemptAntiBypassSafeFallback(
                appContext = appContext,
                reason = "repeated_$reason",
                serviceScope = serviceScope,
                onStopAfterPrivateDnsFallback = onStopAfterPrivateDnsFallback
            )
        }
    }

    private fun tryAcquireCooldownSlot(): Boolean {
        val now = clockMs()
        while (true) {
            val prev = lastSelfHealElapsedMs.get()
            if (prev != Long.MIN_VALUE && now - prev < SELF_HEAL_COOLDOWN_MS) {
                return false
            }
            if (lastSelfHealElapsedMs.compareAndSet(prev, now)) {
                return true
            }
        }
    }

    private fun attemptAntiBypassSafeFallback(
        appContext: Context,
        reason: String,
        serviceScope: CoroutineScope,
        onStopAfterPrivateDnsFallback: () -> Unit
    ) {
        val decision = DataSaverGuard.evaluateAutoFallbackPermission(appContext)
        if (decision != DataSaverGuard.AutoFallbackDecision.ALLOW_STANDALONE_PRIVATE_DNS) {
            Timber.tag(TAG).w("Auto-fallback FORBIDDEN by Anti-Bypass policy ($decision) for reason=$reason; keeping tunnel active")
            BlackBoxRecorder.recordNetwork(
                appContext,
                "VPN_AUTO_FALLBACK_BLOCKED_BY_LOCK",
                false,
                "reason=$reason, decision=${decision.name}"
            )
            DataSaverGuard.notifyDataSaverBlocking(appContext, fellBackToPrivateDns = false)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            DnsResilienceManager.isExhaustedDotOnNetwork(appContext)
        ) {
            Timber.tag(TAG).w(
                "Auto-fallback blocked (sdk=${Build.VERSION.SDK_INT}, dotExhausted=${DnsResilienceManager.isExhaustedDotOnNetwork(appContext)}); keeping tunnel active"
            )
            BlackBoxRecorder.recordNetwork(
                appContext,
                "VPN_AUTO_FALLBACK_UNAVAILABLE",
                false,
                "reason=$reason, sdk=${Build.VERSION.SDK_INT}"
            )
            DataSaverGuard.notifyDataSaverBlocking(appContext, fellBackToPrivateDns = false)
            return
        }

        Timber.tag(TAG).w("Executing Anti-Bypass-cleared Auto-Fallback to Standalone Private DNS (reason=$reason)")
        serviceScope.launch {
            try {
                val targetHost = DnsShield.getEffectiveDnsHost(appContext)
                val (dnsSetResult, usedFallback) = StandaloneDotEnforcer.applyStandaloneDot(appContext, targetHost)
                val privateDnsApplied =
                    dnsSetResult == CurfewVpnDnsBridge.COMPAT_PRIVATE_DNS_SET_NO_ERROR || usedFallback
                if (!privateDnsApplied) {
                    Timber.tag(TAG).w("Standalone Private DNS failed (result=$dnsSetResult); keeping tunnel active")
                    BlackBoxRecorder.recordNetwork(
                        appContext,
                        "VPN_AUTO_FALLBACK_DOT_FAILED",
                        false,
                        "reason=$reason, result=$dnsSetResult"
                    )
                    DataSaverGuard.notifyDataSaverBlocking(appContext, fellBackToPrivateDns = false)
                    return@launch
                }

                BlackBoxRecorder.recordNetwork(
                    appContext,
                    "VPN_AUTO_FALLBACK_TO_PRIVATE_DNS",
                    true,
                    "reason=$reason, host=$targetHost"
                )
                DataSaverGuard.markAutoFallbackActive(true)
                DataSaverGuard.notifyDataSaverBlocking(appContext, fellBackToPrivateDns = true)
                ProtectionTransitionGuard.runInternalTransition {
                    if (SafeDpmGateway.getAlwaysOnVpnPackageBlocking(appContext, recordSuccess = false)
                            .getOrNull() == appContext.packageName
                    ) {
                        SafeDpmGateway.setAlwaysOnVpnPackageBlocking(appContext, null, false)
                    }
                    onStopAfterPrivateDnsFallback()
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed executing safe auto-fallback to Standalone Private DNS")
                DataSaverGuard.notifyDataSaverBlocking(appContext, fellBackToPrivateDns = false)
            }
        }
    }
}
