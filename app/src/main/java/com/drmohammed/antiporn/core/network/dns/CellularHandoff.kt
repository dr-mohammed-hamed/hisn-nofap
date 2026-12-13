package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import android.net.Network
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import kotlinx.coroutines.delay

/** A short gap between cellular network handles must not trigger a second VPN. */
internal object CellularHandoff {
    const val WINDOW_MS = 8_000L
    enum class Action { WAIT, TRANSFER, RESTORE }

    fun decide(oldId: String, nextId: String?, elapsed: Long, eligible: Boolean, verified: Boolean): Action = when {
        !eligible || elapsed >= WINDOW_MS -> Action.RESTORE
        nextId != null && oldId != nextId && verified -> Action.TRANSFER
        else -> Action.WAIT
    }

    fun eligible(context: Context): Boolean =
        !ProtectionTransitionGuard.isTeardownInProgress &&
            DnsResilienceManager.isLocalVpnFallbackEnabled(context) &&
            CurfewVpnDnsBridge.isVpnConsentGranted(context) &&
            CurfewBlackholeVpnService.evaluateRequiredMode(context) == CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY &&
            CurfewBlackholeVpnService.isTunnelHealthy(CurfewBlackholeVpnService.VpnMode.DNS_FILTERING_ONLY)

    fun candidate(context: Context, oldId: String): Network? {
        val cm = DnsResilienceManager.getConnectivityManager(context) ?: return null
        val network = DnsResilienceManager.getAllPhysicalNetworks(context, cm)
            .filterNot { DnsResilienceManager.resolveNetworkId(it) == oldId }.singleOrNull() ?: return null
        if (DnsResilienceManager.resolvePhysicalTransportLabel(context, cm, network) != "CELLULAR" ||
            DnsResilienceManager.isNetworkCaptivePortal(cm, network) ||
            DnsResilienceNetworkRouter.isBlocked(DnsResilienceManager.resolveNetworkId(network))) return null
        return network
    }

    fun verified(network: Network): Boolean =
        CurfewVpnStateCoordinator.activeService?.get()?.hasFreshFilteredReply(network) == true

    suspend fun awaitReplacement(context: Context, oldId: String, start: Long, current: () -> Boolean): Network? {
        while (current()) {
            val network = candidate(context, oldId)
            val elapsed = DnsResilienceManager.getElapsedRealtime() - start
            when (decide(oldId, network?.let(DnsResilienceManager::resolveNetworkId), elapsed,
                eligible(context), network != null && verified(network))) {
                Action.TRANSFER -> return network
                Action.RESTORE -> return null
                Action.WAIT -> delay(400L)
            }
        }
        return null
    }
}
