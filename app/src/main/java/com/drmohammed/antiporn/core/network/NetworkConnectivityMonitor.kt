package com.drmohammed.antiporn.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Lightweight connectivity monitor for Hisn's own outbound requests.
 *
 * Inspects both `cm.activeNetwork` and the underlying physical (non-VPN) network via
 * [PhysicalNetworkResolver] so Hisn (which is excluded from its own local VPN tunnel) is
 * never falsely treated as offline while [CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE]
 * or DNS-only VPN is active.
 *
 * All platform calls are safely wrapped in [runCatching] and perform zero disk I/O so
 * Main-Thread callers and pure-JVM tests never crash or block.
 */
object NetworkConnectivityMonitor {

    private const val TAG = "Hisn_NetMonitor"

    internal data class NetworkSnapshot(
        val hasActiveInternet: Boolean,
        val isActiveValidated: Boolean,
        val isActiveCaptivePortal: Boolean,
        val hasPhysicalInternet: Boolean,
        val isPhysicalValidated: Boolean,
        val isPhysicalCaptivePortal: Boolean
    )

    @VisibleForTesting
    @Volatile
    internal var curfewBlackholeActiveProvider: () -> Boolean = {
        CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE
    }

    @VisibleForTesting
    @Volatile
    internal var snapshotProviderOverride: ((Context) -> NetworkSnapshot)? = null

    fun isOnlineNow(context: Context): Boolean = runCatching {
        val appContext = context.applicationContext ?: context
        val snapshot = snapshotProviderOverride?.invoke(appContext)
            ?: captureSnapshot(appContext)
        evaluateOnline(
            snapshot = snapshot,
            isCurfewBlackholeActive = curfewBlackholeActiveProvider()
        )
    }.onFailure {
        Timber.tag(TAG).w(it, "Failed checking current network connectivity")
    }.getOrDefault(false)

    fun observeOnlineState(context: Context): Flow<Boolean> = callbackFlow {
        val appContext = context.applicationContext ?: context
        val cm = runCatching {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()

        if (cm == null) {
            trySend(false)
            close()
            return@callbackFlow
        }

        fun emitCurrentState() {
            trySend(isOnlineNow(appContext))
        }

        val physicalCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = emitCurrentState()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = emitCurrentState()

            override fun onLost(network: Network) = emitCurrentState()
        }

        val defaultCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = emitCurrentState()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = emitCurrentState()

            override fun onLost(network: Network) = emitCurrentState()
        }

        val physicalRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val registeredPhysical = runCatching {
            cm.registerNetworkCallback(physicalRequest, physicalCallback)
            true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed registering physical network callback")
        }.getOrDefault(false)

        val registeredDefault = runCatching {
            cm.registerDefaultNetworkCallback(defaultCallback)
            true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed registering default network callback")
        }.getOrDefault(false)

        val modeWatcherJob = launch {
            CurfewVpnStateCoordinator.currentModeFlow.collect {
                emitCurrentState()
            }
        }

        emitCurrentState()

        awaitClose {
            modeWatcherJob.cancel()
            if (registeredPhysical) {
                runCatching { cm.unregisterNetworkCallback(physicalCallback) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed unregistering physical network callback") }
            }
            if (registeredDefault) {
                runCatching { cm.unregisterNetworkCallback(defaultCallback) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed unregistering default network callback") }
            }
        }
    }.distinctUntilChanged()

    private fun captureSnapshot(context: Context): NetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkSnapshot(
                hasActiveInternet = false,
                isActiveValidated = false,
                isActiveCaptivePortal = false,
                hasPhysicalInternet = false,
                isPhysicalValidated = false,
                isPhysicalCaptivePortal = false
            )

        val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps != null && isValidatedInternet(activeCaps)) {
            return NetworkSnapshot(
                hasActiveInternet = true,
                isActiveValidated = true,
                isActiveCaptivePortal = false,
                hasPhysicalInternet = false,
                isPhysicalValidated = false,
                isPhysicalCaptivePortal = false
            )
        }

        val physicalCaps = PhysicalNetworkResolver.resolveActivePhysicalNetwork(cm)
            ?.let { cm.getNetworkCapabilities(it) }

        return NetworkSnapshot(
            hasActiveInternet = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            isActiveValidated = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            isActiveCaptivePortal = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
            hasPhysicalInternet = physicalCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            isPhysicalValidated = physicalCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            isPhysicalCaptivePortal = physicalCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        )
    }

    internal fun evaluateOnline(
        snapshot: NetworkSnapshot,
        isCurfewBlackholeActive: Boolean
    ): Boolean {
        // 1. Fast path: default active network has validated non-captive internet.
        if (snapshot.hasActiveInternet && snapshot.isActiveValidated && !snapshot.isActiveCaptivePortal) {
            return true
        }

        // 2. Physical non-VPN network check (covers DNS-only VPN, external VPN, and blackhole VPN).
        if (!snapshot.hasPhysicalInternet || snapshot.isPhysicalCaptivePortal) {
            return false
        }
        if (snapshot.isPhysicalValidated) {
            return true
        }

        // 3. During CURFEW_BLACKHOLE lockdown, Android's system NetworkMonitor probes can be
        // blocked by the blackhole tunnel, dropping NET_CAPABILITY_VALIDATED on the physical
        // link even though Hisn itself is excluded from the VPN and can reach Firestore.
        // If the physical link genuinely has no upstream route, PolicyCloudSyncBridge's
        // 10s Source.SERVER read / 12s write timeouts and isOfflinePushFailure still preserve the offline draft.
        return isCurfewBlackholeActive
    }

    internal fun isValidatedInternet(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

    @VisibleForTesting
    internal fun resetForTesting() {
        curfewBlackholeActiveProvider = {
            CurfewBlackholeVpnService.currentMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE
        }
        snapshotProviderOverride = null
    }
}
