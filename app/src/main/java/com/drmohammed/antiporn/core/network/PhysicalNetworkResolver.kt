package com.drmohammed.antiporn.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.network.dns.LinkIpFamilies
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import timber.log.Timber
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared physical (non-VPN) network inspection helper used across DNS resilience,
 * DoH/DoT forwarding, watchdog drift evaluation, and Black Box telemetry.
 */
internal object PhysicalNetworkResolver {

    private const val TAG = "AntiPorn_PhysNet"
    internal const val UNVALIDATED_PROTECT_FAILURE_GRACE_MS = 10_000L
    internal const val SUPPRESSED_PROTECT_WARN_INTERVAL_MS = 30_000L

    private val protectFailureGraceTracker = UnvalidatedNetworkGraceTracker()

    data class PhysicalNetworkState(
        val network: Network?,
        val transport: String?,
        val isValidated: Boolean
    )

    internal class UnvalidatedNetworkGraceTracker(
        private val defaultGraceMs: Long = UNVALIDATED_PROTECT_FAILURE_GRACE_MS
    ) {
        private val lock = Any()
        private var lastUnvalidatedNetworkKey: Any? = null
        private var lastUnvalidatedSeenElapsedMs: Long = Long.MIN_VALUE

        fun isReadyForProtectFailure(
            networkKey: Any?,
            isValidated: Boolean,
            nowElapsedMs: Long,
            handoffGraceMs: Long = defaultGraceMs
        ): Boolean = synchronized(lock) {
            if (networkKey == null) {
                lastUnvalidatedNetworkKey = null
                lastUnvalidatedSeenElapsedMs = Long.MIN_VALUE
                return false
            }
            if (isValidated) {
                lastUnvalidatedNetworkKey = null
                lastUnvalidatedSeenElapsedMs = Long.MIN_VALUE
                return true
            }
            if (lastUnvalidatedNetworkKey != networkKey ||
                lastUnvalidatedSeenElapsedMs == Long.MIN_VALUE ||
                nowElapsedMs < lastUnvalidatedSeenElapsedMs
            ) {
                lastUnvalidatedNetworkKey = networkKey
                lastUnvalidatedSeenElapsedMs = nowElapsedMs
                return handoffGraceMs <= 0L
            }
            (nowElapsedMs - lastUnvalidatedSeenElapsedMs) >= handoffGraceMs
        }

        fun reset() = synchronized(lock) {
            lastUnvalidatedNetworkKey = null
            lastUnvalidatedSeenElapsedMs = Long.MIN_VALUE
        }
    }

    private fun monotonicNowMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    private fun resolveNetworkKey(network: Network?): Any? {
        if (network == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            network.networkHandle
        } else {
            network.toString()
        }
    }

    internal fun shouldBypassNetworkReadinessForReason(reason: String): Boolean =
        reason == "socket_eacces" || reason.startsWith("bind_failed:SecurityException")

    internal fun shouldLogSuppressedProtectWarn(lastWarnMs: AtomicLong, nowMs: Long): Boolean {
        val prev = lastWarnMs.get()
        return (prev == Long.MIN_VALUE || nowMs - prev >= SUPPRESSED_PROTECT_WARN_INTERVAL_MS) &&
            lastWarnMs.compareAndSet(prev, nowMs)
    }

    @VisibleForTesting
    internal fun resetProtectFailureGraceForTesting() {
        protectFailureGraceTracker.reset()
    }

    fun resolveTransportLabel(caps: NetworkCapabilities?): String? {
        if (caps == null) return null
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    fun getAllPhysicalInternetNetworks(cm: ConnectivityManager): List<Network> {
        return try {
            cm.allNetworks.filter { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed enumerating physical internet networks")
            emptyList()
        }
    }

    fun resolveActivePhysicalNetwork(context: Context): Network? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            resolveActivePhysicalNetwork(cm)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving active physical network")
            null
        }
    }

    fun resolveActivePhysicalNetwork(cm: ConnectivityManager): Network? {
        val activeNet = cm.activeNetwork
        if (activeNet != null) {
            val caps = cm.getNetworkCapabilities(activeNet)
            if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return activeNet
                }
                val validatedAlt = getAllPhysicalInternetNetworks(cm).firstOrNull { net ->
                    cm.getNetworkCapabilities(net)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                }
                return validatedAlt ?: activeNet
            }
        }
        val physicalNets = getAllPhysicalInternetNetworks(cm)
        return physicalNets.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } ?: physicalNets.firstOrNull()
    }

    fun detectLinkFamilies(cm: ConnectivityManager?, network: Network?): LinkIpFamilies {
        if (cm == null || network == null) return LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
        return try {
            val lp = cm.getLinkProperties(network)
                ?: return LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
            val hasV4 = lp.linkAddresses.any { linkAddr ->
                val addr = linkAddr.address
                addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
            }
            val hasV6 = lp.linkAddresses.any { linkAddr ->
                val addr = linkAddr.address
                addr is Inet6Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
            }
            if (!hasV4 && !hasV6) LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
            else LinkIpFamilies(hasIpv4 = hasV4, hasIpv6 = hasV6)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed detecting link IP families")
            LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
        }
    }

    fun detectActivePhysicalLinkFamilies(context: Context): LinkIpFamilies {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
            val candidate = resolveActivePhysicalNetwork(cm)
                ?: return LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
            detectLinkFamilies(cm, candidate)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed detecting active physical link IP families")
            LinkIpFamilies(hasIpv4 = true, hasIpv6 = false)
        }
    }

    fun resolveActivePhysicalNetworkState(cm: ConnectivityManager): PhysicalNetworkState {
        return try {
            val candidate = resolveActivePhysicalNetwork(cm)
                ?: return PhysicalNetworkState(null, null, false)
            val caps = cm.getNetworkCapabilities(candidate)
                ?: return PhysicalNetworkState(candidate, null, false)
            val transport = resolveTransportLabel(caps) ?: "OTHER"
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            PhysicalNetworkState(candidate, transport, isValidated)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving active physical network state")
            PhysicalNetworkState(null, null, false)
        }
    }

    fun resolveActivePhysicalNetworkState(context: Context): PhysicalNetworkState {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return PhysicalNetworkState(null, null, false)
            resolveActivePhysicalNetworkState(cm)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving active physical network state")
            PhysicalNetworkState(null, null, false)
        }
    }

    /**
     * Returns `true` when `VpnService.protect()` / `bindSocket()` failures should escalate.
     *
     * - If [ConnectivityManager] is unavailable, returns `true` so recovery is never silenced.
     * - If physically offline (`state.network == null`), returns `false` to avoid offline storms.
     * - If validated, returns `true` immediately.
     * - If attached but unvalidated (captive portal, blocked probe host, or OEM validation bug),
     *   suppresses only for [handoffGraceMs] on that network, then escalates so stuck tunnels recover.
     */
    fun isPhysicalNetworkReadyForProtectFailure(
        context: Context,
        handoffGraceMs: Long = UNVALIDATED_PROTECT_FAILURE_GRACE_MS,
        clockMs: () -> Long = ::monotonicNowMs
    ): Boolean {
        val cm = try {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: Exception) {
            null
        } ?: return true
        val state = resolveActivePhysicalNetworkState(cm)
        return protectFailureGraceTracker.isReadyForProtectFailure(
            networkKey = resolveNetworkKey(state.network),
            isValidated = state.isValidated,
            nowElapsedMs = clockMs(),
            handoffGraceMs = handoffGraceMs
        )
    }

    fun isDevicePhysicallyOffline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork
            if (activeNet != null) {
                val activeCaps = cm.getNetworkCapabilities(activeNet)
                if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return false
                }
            }
            getAllPhysicalInternetNetworks(cm).isEmpty()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking physical offline state")
            false
        }
    }

    @Suppress("DEPRECATION")
    fun hasActiveExternalVpn(context: Context): Boolean {
        return try {
            if (CurfewBlackholeVpnService.isServiceOrTunnelActive()) return false
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                return true
            }
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking active external VPN")
            false
        }
    }

    fun describeActivePhysicalNetwork(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "UNAVAILABLE"
            val target = resolveActivePhysicalNetwork(cm)
                ?: return "OFFLINE (no active physical internet network)"
            val caps = cm.getNetworkCapabilities(target) ?: return "net=$target, caps=null"
            val transport = com.drmohammed.antiporn.services.NetworkWatchdog.resolveTransportLabel(caps)
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val blocked = AppNetworkHealthMonitor.state.value.isBlockedByOs
            val externalVpn = hasActiveExternalVpn(context)
            "transport=$transport, validated=$validated, captive=$captive, metered=$metered, blocked=$blocked, externalVpn=$externalVpn, net=$target"
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed collecting active physical network summary")
            "READ_ERROR (${e.javaClass.simpleName})"
        }
    }
}
