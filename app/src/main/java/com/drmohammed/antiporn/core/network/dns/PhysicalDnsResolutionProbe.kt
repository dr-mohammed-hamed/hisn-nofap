package com.drmohammed.antiporn.core.network.dns

import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.network.SocketBlockClassifier
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Locale

/**
 * Probes whether the active physical network's DHCP/router DNS servers (LinkProperties.dnsServers)
 * can resolve a DoT hostname to a public IPv4 address via direct UDP/53 bound to the physical Network.
 *
 * Bypasses Android's active Strict Private DNS resolver so we can distinguish:
 * - [ResolutionStatus.RESOLVED]: Router DNS works for [host]; 2-step or Level 2 switch is viable.
 * - [ResolutionStatus.UNRESOLVED]: Every queried router DNS server failed/timed out/poisoned; DPM will fail.
 * - [ResolutionStatus.INCONCLUSIVE]: Could not reliably query router DNS (empty servers, IPv6-only,
 *   EACCES, bind/local I/O error, truncated reply); callers must preserve default behavior.
 */
internal object PhysicalDnsResolutionProbe {

    private const val TAG = "AntiPorn_PhysDnsProbe"
    private const val DNS_PORT = 53
    private const val PER_SERVER_TIMEOUT_MS = 1_200
    internal const val TOTAL_BUDGET_MS = 2_000L
    private const val MIN_QUERY_REMAINING_MS = 150
    private const val MAX_SERVERS_TO_PROBE = 2
    private const val MAX_DNS_UDP_BYTES = 1_500

    private val txRandom = SecureRandom()

    enum class ResolutionStatus {
        RESOLVED,
        UNRESOLVED,
        INCONCLUSIVE
    }

    data class ProbeResult(
        val status: ResolutionStatus,
        val resolvedIp: String? = null,
        val detail: String = ""
    )

    internal sealed class SingleOutcome {
        data class Resolved(val ip: String?) : SingleOutcome()
        data class Unresolved(val reason: String) : SingleOutcome()
        data class Inconclusive(val reason: String) : SingleOutcome()
    }

    @Volatile
    @VisibleForTesting
    internal var probeOverride: ((Network, String) -> ProbeResult)? = null

    @Volatile
    @VisibleForTesting
    internal var singleServerQueryOverride: ((Network, InetAddress, String, Int) -> SingleOutcome)? = null

    @VisibleForTesting
    internal fun resetForTest() {
        probeOverride = null
        singleServerQueryOverride = null
    }

    internal fun probeHostOnPhysicalDns(
        cm: ConnectivityManager?,
        network: Network,
        host: String,
        families: LinkIpFamilies = LinkIpFamilies(hasIpv4 = true, hasIpv6 = false),
        maxBudgetMs: Long = TOTAL_BUDGET_MS
    ): ProbeResult {
        probeOverride?.let { return it.invoke(network, host) }

        val cleanHost = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (cleanHost.isBlank()) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "blank_host")
        }
        if (families.hasIpv6 && !families.hasIpv4) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "ipv6_only_skipped")
        }
        val effectiveBudgetMs = maxBudgetMs.coerceIn(0L, TOTAL_BUDGET_MS)
        if (effectiveBudgetMs <= MIN_QUERY_REMAINING_MS) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "budget_exhausted")
        }
        val linkProps = try {
            cm?.getLinkProperties(network)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading LinkProperties for physical DNS probe")
            null
        } ?: return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "no_link_properties")

        val dnsServers = linkProps.dnsServers
            .orEmpty()
            .filterNotNull()
            .filter { !DnsIpPolicy.isDisallowedPhysicalDnsIp(it) }
            .distinctBy { it.hostAddress ?: it.address.contentHashCode().toString() }
            .take(MAX_SERVERS_TO_PROBE)

        if (dnsServers.isEmpty()) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "no_physical_dns_servers")
        }

        val deadlineMs = safeElapsedRealtimeMs() + effectiveBudgetMs
        var queriedCount = 0
        var inconclusiveCount = 0
        var skippedByBudgetOrInterrupt = false
        var lastFailureDetail = "no_answer"

        for (server in dnsServers) {
            if (Thread.currentThread().isInterrupted) {
                skippedByBudgetOrInterrupt = true
                lastFailureDetail = "interrupted"
                break
            }
            val remainingMs = (deadlineMs - safeElapsedRealtimeMs()).toInt()
            if (remainingMs <= MIN_QUERY_REMAINING_MS) {
                skippedByBudgetOrInterrupt = true
                break
            }
            val timeoutMs = remainingMs.coerceAtMost(PER_SERVER_TIMEOUT_MS)

            val single = singleServerQueryOverride?.invoke(network, server, cleanHost, timeoutMs)
                ?: querySingleServer(network, server, cleanHost, timeoutMs, families)

            when (single) {
                is SingleOutcome.Resolved -> {
                    return ProbeResult(
                        status = ResolutionStatus.RESOLVED,
                        resolvedIp = single.ip,
                        detail = "resolved_via_${server.hostAddress ?: "router"}"
                    )
                }
                is SingleOutcome.Unresolved -> {
                    queriedCount++
                    lastFailureDetail = single.reason
                }
                is SingleOutcome.Inconclusive -> {
                    inconclusiveCount++
                    if (queriedCount == 0) {
                        lastFailureDetail = single.reason
                    }
                }
            }
        }

        return if (queriedCount > 0 && inconclusiveCount == 0 && !skippedByBudgetOrInterrupt) {
            ProbeResult(ResolutionStatus.UNRESOLVED, detail = lastFailureDetail)
        } else {
            ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = lastFailureDetail)
        }
    }

    @VisibleForTesting
    internal fun evaluateDnsReplyBytes(
        reply: ByteArray,
        length: Int,
        requestPayload: ByteArray,
        allowIpv6Fallback: Boolean = false
    ): ProbeResult {
        if (!DnsWireValidator.isValidDnsResponse(reply, length, requestPayload)) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "invalid_wire_reply")
        }
        val trimmed = if (reply.size == length) reply else reply.copyOf(length)
        if ((trimmed[2].toInt() and 0x02) != 0) {
            return ProbeResult(ResolutionStatus.INCONCLUSIVE, detail = "dns_truncated")
        }
        val rcode = trimmed[3].toInt() and 0x0F
        if (rcode != 0) {
            return ProbeResult(ResolutionStatus.UNRESOLVED, detail = "dns_rcode_$rcode")
        }
        val publicIp = DotBootstrapResolver.extractFirstPublicIpv4FromDnsResponse(trimmed)
        return when {
            publicIp != null -> ProbeResult(
                status = ResolutionStatus.RESOLVED,
                resolvedIp = publicIp.hostAddress,
                detail = "public_a_record"
            )
            allowIpv6Fallback && ((trimmed[6].toInt() and 0xFF) shl 8 or (trimmed[7].toInt() and 0xFF)) == 0 ->
                ProbeResult(
                    status = ResolutionStatus.INCONCLUSIVE,
                    detail = "no_a_answer_dual_stack"
                )
            else -> ProbeResult(ResolutionStatus.UNRESOLVED, detail = "no_public_ipv4_answer")
        }
    }

    private fun querySingleServer(
        network: Network,
        server: InetAddress,
        host: String,
        timeoutMs: Int,
        families: LinkIpFamilies
    ): SingleOutcome {
        val txId = (txRandom.nextInt(0x10000) and 0xFFFF).toShort()
        val query = DotBootstrapResolver.buildMinimalAQuery(host, txId)
            ?: return SingleOutcome.Inconclusive("invalid_hostname")

        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            try {
                network.bindSocket(socket)
            } catch (e: Exception) {
                return SingleOutcome.Inconclusive("bind_failed:${e.javaClass.simpleName}")
            }
            socket.connect(server, DNS_PORT)
            val deadlineMs = safeElapsedRealtimeMs() + timeoutMs
            socket.soTimeout = timeoutMs
            val sendPacket = DatagramPacket(query, query.size)
            socket.send(sendPacket)

            val recvBuf = ByteArray(MAX_DNS_UDP_BYTES)
            while (!Thread.currentThread().isInterrupted) {
                val remaining = (deadlineMs - safeElapsedRealtimeMs()).toInt()
                if (remaining <= 0) {
                    return SingleOutcome.Unresolved("udp_timeout")
                }
                socket.soTimeout = remaining
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                socket.receive(recvPacket)

                if (!DnsWireValidator.isValidDnsResponse(recvBuf, recvPacket.length, query)) {
                    // Discard stray/mismatched packet and keep listening until server deadline.
                    continue
                }
                val evaluated = evaluateDnsReplyBytes(
                    reply = recvBuf,
                    length = recvPacket.length,
                    requestPayload = query,
                    allowIpv6Fallback = families.hasIpv6
                )
                return when (evaluated.status) {
                    ResolutionStatus.RESOLVED -> SingleOutcome.Resolved(evaluated.resolvedIp)
                    ResolutionStatus.UNRESOLVED -> SingleOutcome.Unresolved(evaluated.detail)
                    ResolutionStatus.INCONCLUSIVE -> SingleOutcome.Inconclusive(evaluated.detail)
                }
            }
            SingleOutcome.Inconclusive("interrupted")
        } catch (_: SocketTimeoutException) {
            SingleOutcome.Unresolved("udp_timeout")
        } catch (_: SecurityException) {
            SingleOutcome.Inconclusive("security_exception")
        } catch (e: Exception) {
            if (SocketBlockClassifier.isPermissionDenied(e)) {
                SingleOutcome.Inconclusive("socket_eacces")
            } else {
                SingleOutcome.Inconclusive("io_${e.javaClass.simpleName}")
            }
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun safeElapsedRealtimeMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }
}
