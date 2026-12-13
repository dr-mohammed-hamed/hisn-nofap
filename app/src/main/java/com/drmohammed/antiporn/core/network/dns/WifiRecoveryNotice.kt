package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only retain a network handle for the lifetime of an unresolved incident. */
internal object WifiRecoveryNotice {
    enum class Issue { UNCERTAIN, DATA_SAVER, RESTRICTED }

    private val current = MutableStateFlow<Issue?>(null)
    val state = current.asStateFlow()
    class Incident(val network: Network, val issue: Issue, val transport: String)
    private val target = MutableStateFlow<Incident?>(null)
    val incident = target.asStateFlow()

    @Synchronized
    fun show(network: Network, issue: Issue, transport: String = "WIFI") {
        if (transport != "WIFI" && transport != "CELLULAR") return
        val previous = target.value
        if (previous != null && previous.network == network &&
            previous.issue == issue && previous.transport == transport) return
        current.value = issue
        target.value = Incident(network, issue, transport)
    }

    @Synchronized
    fun clear(netId: String? = null) {
        if (netId != null && target.value?.network?.let(DnsResilienceManager::resolveNetworkId) != netId) return
        current.value = null
        target.value = null
    }

    fun retry(context: Context, displayed: Incident? = target.value) {
        if (displayed == null || displayed !== target.value) return
        val app = context.applicationContext ?: context
        val network = displayed.network
        val cm = DnsResilienceManager.getConnectivityManager(app)
        val liveTransport = DnsResilienceManager.resolvePhysicalTransportLabel(app, cm, network)
        if (liveTransport != displayed.transport ||
            !DnsResilienceManager.isTargetNetworkPrimaryOrSolePhysical(app, network)) {
            synchronized(this) { if (displayed === target.value) clear() }
            return
        }
        if (displayed !== target.value) return
        val event = if (liveTransport == "CELLULAR") "cellular_manual_retry" else "wifi_manual_retry"
        DnsResilienceManager.onNetworkChanged(app, event, network, liveTransport)
    }
}
