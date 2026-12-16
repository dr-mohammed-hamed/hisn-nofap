package com.drmohammed.antiporn.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.network.dns.LinkIpFamilies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, deduplicated TCP/443 connectivity probe for verifying outbound access
 * and updating [AppNetworkHealthMonitor] on manual rechecks.
 */
object AppConnectivityProbe {

    private const val TAG = "AntiPorn_ConnProbe"
    private const val PROBE_PORT = 443
    private const val CONNECT_TIMEOUT_MS = 2000
    private val IPV4_ENDPOINTS = listOf("1.1.1.3", "8.8.8.8")
    private val IPV6_ENDPOINTS = listOf("2606:4700:4700::1113", "2001:4860:4860::8888")

    private val inFlight = AtomicBoolean(false)

    @VisibleForTesting
    @Volatile
    internal var socketConnectOverride: ((String, Int, Int) -> Unit)? = null

    internal fun selectProbeEndpoints(families: LinkIpFamilies): List<String> {
        return when {
            families.hasIpv6 && !families.hasIpv4 -> IPV6_ENDPOINTS
            families.hasIpv4 && families.hasIpv6 -> IPV4_ENDPOINTS + IPV6_ENDPOINTS
            else -> IPV4_ENDPOINTS
        }
    }

    suspend fun probeAndUpdateHealth(context: Context): Boolean {
        if (!inFlight.compareAndSet(false, true)) {
            return false
        }
        val appCtx = context.applicationContext ?: context
        return try {
            withContext(Dispatchers.IO) {
                if (isCaptivePortalActive(appCtx)) {
                    Timber.tag(TAG).d("Skipping connectivity probe on captive portal network")
                    return@withContext false
                }

                val families = PhysicalNetworkResolver.detectActivePhysicalLinkFamilies(appCtx)
                val endpoints = selectProbeEndpoints(families)

                var lastError: Throwable? = null
                var lastElapsedMs = 0L
                var lastHost: String? = null

                for (host in endpoints) {
                    val startNs = System.nanoTime()
                    try {
                        connectTcp(host)
                        AppNetworkHealthMonitor.reportOutboundSuccess("manual_recheck", appCtx)
                        return@withContext true
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        lastElapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                        lastError = t
                        lastHost = host
                        Timber.tag(TAG).d(t, "Probe failed for %s:%d in %dms", host, PROBE_PORT, lastElapsedMs)
                    }
                }

                AppNetworkHealthMonitor.reportOutboundFailure(
                    context = appCtx,
                    source = "manual_recheck",
                    error = lastError ?: IOException("Connectivity probe failed"),
                    elapsedMs = lastElapsedMs,
                    host = lastHost
                )
                false
            }
        } finally {
            inFlight.set(false)
        }
    }

    private fun isCaptivePortalActive(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = PhysicalNetworkResolver.resolveActivePhysicalNetwork(cm) ?: return false
            val caps = cm.getNetworkCapabilities(activeNet) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        } catch (t: Throwable) {
            Timber.tag(TAG).d(t, "Failed checking captive portal capability")
            false
        }
    }

    private fun connectTcp(host: String) {
        val override = socketConnectOverride
        if (override != null) {
            override(host, PROBE_PORT, CONNECT_TIMEOUT_MS)
            return
        }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, PROBE_PORT), CONNECT_TIMEOUT_MS)
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        inFlight.set(false)
        socketConnectOverride = null
    }
}
