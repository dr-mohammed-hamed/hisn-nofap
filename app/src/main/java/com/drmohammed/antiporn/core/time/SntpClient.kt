package com.drmohammed.antiporn.core.time

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.SocketBlockClassifier
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Result data class for time queries executed via [SntpClient].
 *
 * @property timeMs The true epoch time in milliseconds at response arrival.
 * @property elapsedRealtimeMs The [SystemClock.elapsedRealtime] reference at arrival.
 * @property roundTripLatencyMs The measured network round-trip latency in milliseconds.
 * @property source The origin server or fallback endpoint providing the timestamp.
 */
data class SntpResult(
    val timeMs: Long,
    val elapsedRealtimeMs: Long,
    val roundTripLatencyMs: Long,
    val source: String,
    val isQuorumVerified: Boolean = false,
    val isTlsAuthenticated: Boolean = false,
    val providerId: String = ""
)

internal data class HttpTimeEndpoint(
    val url: String,
    val providerId: String
)

/**
 * Pure Kotlin RFC 4330 / RFC 5905 SNTP protocol client over UDP [DatagramSocket].
 *
 * Features:
 * - RFC 4330 standard 48-byte NTP client packet.
 * - NTP 1900-to-1970 Unix epoch offset handling (2,208,988,800 seconds).
 * - UDP server rotation across high-reliability NTP pools.
 * - Automatic HTTPS HEAD fallback ("Date" header parsing) if UDP port 123 is blocked
 *   or restricted by firewalls, cellular carriers, or local VPN tunnels.
 * - Zero third-party dependencies (pure Android framework and Kotlin stdlib).
 */
object SntpClient {

    private const val TAG = "AntiPorn_SntpClient"

    /** Standard NTP UDP port. */
    private const val NTP_PORT = 123

    /** NTP packet size defined by RFC 4330. */
    private const val NTP_PACKET_SIZE = 48

    /** Mode 3 (Client) with Version 3 (00 011 011 = 0x1B). */
    private const val NTP_MODE_CLIENT: Byte = 0x1B

    /** Transmit timestamp byte offset in NTP packet. */
    private const val TRANSMIT_TIME_OFFSET = 40

    /** Originate timestamp byte offset in NTP packet. */
    private const val ORIGINATE_TIME_OFFSET = 24

    /** Receive timestamp byte offset in NTP packet. */
    private const val RECEIVE_TIME_OFFSET = 32

    /**
     * Seconds between NTP epoch (1900-01-01 00:00:00 UTC) and Unix epoch (1970-01-01 00:00:00 UTC).
     * 70 years = 70 * 365 + 17 leap days = 25,567 days * 86,400 seconds = 2,208,988,800 seconds.
     */
    private const val OFFSET_1900_TO_1970: Long = 2208988800L

    /** Default UDP socket timeout in milliseconds. */
    const val TIMEOUT_UDP_MS: Int = 3500

    /** Default HTTP fallback timeout in milliseconds. */
    const val TIMEOUT_HTTP_MS: Int = 4000

    /** Maximum allowed future drift without multi-server quorum (30 days). */
    const val MAX_HTTP_FUTURE_DRIFT_MS: Long = 30L * 24 * 3600 * 1000L

    /** Maximum allowed forward jump accepted from a single unverified/UDP source (15 minutes). */
    const val MAX_SINGLE_UDP_FUTURE_DRIFT_MS: Long = 15L * 60 * 1000L

    /** Maximum allowed backward drift tolerance without multi-server quorum (10 seconds). */
    const val MAX_BACKWARD_DRIFT_TOLERANCE_MS: Long = 10_000L

    /** Maximum allowed backward drift that can be self-healed via non-TLS quorum (5 minutes); TLS 2-provider HTTPS quorum can self-heal beyond this. */
    const val MAX_BACKWARD_QUORUM_RECOVERY_MS: Long = 5L * 60 * 1000L

    /** Maximum disagreement allowed between two independent time servers to form a valid quorum (10 seconds). */
    const val QUORUM_SERVER_AGREEMENT_MS: Long = 10_000L

    /** Legacy alias for backwards compatibility. */
    const val QUORUM_TOLERANCE_MS: Long = QUORUM_SERVER_AGREEMENT_MS

    /** Minimum plausible epoch boundary (2024-01-01 00:00:00 UTC) to reject corrupted packets. */
    const val MIN_PLAUSIBLE_EPOCH_MS: Long = 1704067200000L

    @Volatile
    var lastFailureSummary: String? = null

    /** High-availability NTP servers for UDP fallback rotation. */
    private val NTP_SERVERS = listOf(
        "time.google.com",
        "time.cloudflare.com",
        "pool.ntp.org"
    )

    /**
     * Multi-provider TLS-authenticated HTTPS endpoints providing standard RFC 1123 Date headers.
     * Ordered across independent providers so 2-provider quorum resolves in 2 requests.
     */
    internal val HTTP_ENDPOINTS: List<HttpTimeEndpoint> = listOf(
        HttpTimeEndpoint("https://connectivitycheck.gstatic.com/generate_204", "google"),
        HttpTimeEndpoint("https://cp.cloudflare.com/generate_204", "cloudflare"),
        HttpTimeEndpoint("https://captive.apple.com/hotspot-detect.html", "apple"),
        HttpTimeEndpoint("https://www.msftconnecttest.com/ncsi.txt", "microsoft"),
        HttpTimeEndpoint("https://clients3.google.com/generate_204", "google")
    )

    /** Legacy URL list view over [HTTP_ENDPOINTS]. */
    private val HTTP_FALLBACK_URLS: List<String> = HTTP_ENDPOINTS.map { it.url }

    @VisibleForTesting
    @Volatile
    internal var httpQueryInvoker: (HttpTimeEndpoint, Int, MutableList<String>?, ((Throwable) -> Unit)?) -> SntpResult? =
        { endpoint, timeoutMs, failures, onErr -> queryHttpEndpoint(endpoint, timeoutMs, failures, onErr) }

    @VisibleForTesting
    @Volatile
    internal var udpQueryInvoker: (String, Int, MutableList<String>?, ((Throwable) -> Unit)?) -> SntpResult? =
        { host, timeoutMs, failures, onErr -> queryUdpServer(host, timeoutMs, failures, onErr) }

    @VisibleForTesting
    internal fun resetForTesting() {
        httpQueryInvoker = { endpoint, timeoutMs, failures, onErr -> queryHttpEndpoint(endpoint, timeoutMs, failures, onErr) }
        udpQueryInvoker = { host, timeoutMs, failures, onErr -> queryUdpServer(host, timeoutMs, failures, onErr) }
        lastFailureSummary = null
    }

    /** Thread-safe formatter for standard HTTP Date header (RFC 1123). */
    private val HTTP_DATE_FORMAT = ThreadLocal.withInitial {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
    }

    /**
     * Synchronously requests trusted time from network servers.
     * Queries TLS-authenticated HTTPS endpoints FIRST across independent providers,
     * falling back to UDP NTP only if HTTPS fails or cannot form a required quorum.
     *
     * @param timeoutMs Timeout for each UDP fallback attempt.
     * @return [SntpResult] if successful, or null if all network sources fail.
     */
    fun requestTime(timeoutMs: Int = TIMEOUT_UDP_MS, context: Context? = null): SntpResult? {
        val quorumCandidates = mutableListOf<SntpResult>()
        val failureReasons = mutableListOf<String>()
        var lastError: Throwable? = null
        var lastAttemptElapsedMs = 0L

        for (endpoint in HTTP_ENDPOINTS) {
            val attemptStartNs = System.nanoTime()
            val result = httpQueryInvoker(endpoint, TIMEOUT_HTTP_MS, failureReasons) {
                lastError = it
                lastAttemptElapsedMs = ((System.nanoTime() - attemptStartNs) / 1_000_000L).coerceAtLeast(0L)
            } ?: continue
            val evaluated = evaluateCandidate(result, quorumCandidates)
            if (evaluated != null) {
                lastFailureSummary = null
                if (context != null) {
                    AppNetworkHealthMonitor.reportOutboundSuccess("sntp", context)
                }
                safeLog(Log.INFO, "HTTPS Date query succeeded from ${evaluated.source}: timeMs=${evaluated.timeMs}, latency=${evaluated.roundTripLatencyMs}ms")
                return evaluated
            }
        }

        safeLog(Log.WARN, "HTTPS Date endpoints did not yield a valid/quorum timestamp. Attempting UDP NTP fallback...")
        for (server in NTP_SERVERS) {
            val attemptStartNs = System.nanoTime()
            val result = udpQueryInvoker(server, timeoutMs, failureReasons) {
                lastError = it
                lastAttemptElapsedMs = ((System.nanoTime() - attemptStartNs) / 1_000_000L).coerceAtLeast(0L)
            } ?: continue
            val evaluated = evaluateCandidate(result, quorumCandidates)
            if (evaluated != null) {
                lastFailureSummary = null
                if (context != null) {
                    AppNetworkHealthMonitor.reportOutboundSuccess("sntp", context)
                }
                safeLog(Log.INFO, "UDP SNTP fallback succeeded from ${evaluated.source}: timeMs=${evaluated.timeMs}, latency=${evaluated.roundTripLatencyMs}ms")
                return evaluated
            }
        }

        lastFailureSummary = failureReasons.joinToString(", ").take(250)
        val capturedError = lastError
        if (context != null && capturedError != null) {
            AppNetworkHealthMonitor.reportOutboundFailure(context, "sntp", capturedError, lastAttemptElapsedMs, host = NTP_SERVERS.first())
        }
        return null
    }

    /**
     * Evaluates a candidate timestamp against anti-tampering and quorum policies:
     * 1. First-ever sync requires 2-provider independent TLS-authenticated HTTPS quorum (single UDP rejected).
     * 2. Forward jump > [MAX_SINGLE_UDP_FUTURE_DRIFT_MS] (15m) above expected time (or > 30d above lastKnown)
     *    requires 2-provider independent TLS-authenticated HTTPS quorum (single UDP rejected).
     * 3. Backward self-healing > [MAX_BACKWARD_QUORUM_RECOVERY_MS] (5m) requires 2-provider independent
     *    TLS-authenticated HTTPS quorum so a previously poisoned future timestamp can recover automatically.
     * 4. Moderate backward drift (10s..5m) requires 2-provider quorum.
     */
    @VisibleForTesting
    internal fun evaluateCandidate(
        candidate: SntpResult,
        quorumCandidates: MutableList<SntpResult>
    ): SntpResult? {
        val hasEverSynced = TrustedTimeProvider.hasEverSynced()
        val candidateProvider = candidate.providerId.ifBlank { candidate.source }

        if (!hasEverSynced) {
            if (!candidate.isTlsAuthenticated) {
                safeLog(Log.WARN, "Rejecting unauthenticated UDP candidate from ${candidate.source} for first-ever sync; HTTPS 2-provider quorum required")
                return null
            }
            return tryFormQuorum(
                candidate = candidate,
                candidateProvider = candidateProvider,
                quorumCandidates = quorumCandidates,
                requireTls = true,
                reason = "first_sync"
            )
        }

        val lastKnown = TrustedTimeProvider.getLastKnownTrueTime()
        if (lastKnown <= 0L) {
            if (!candidate.isTlsAuthenticated) return null
            return tryFormQuorum(
                candidate = candidate,
                candidateProvider = candidateProvider,
                quorumCandidates = quorumCandidates,
                requireTls = true,
                reason = "no_last_known"
            )
        }

        val expectedTime = computeExpectedTimeMs(candidate.elapsedRealtimeMs, lastKnown)
        val isBackward = candidate.timeMs < (lastKnown - MAX_BACKWARD_DRIFT_TOLERANCE_MS)
        val isLargeBackward = candidate.timeMs < (lastKnown - MAX_BACKWARD_QUORUM_RECOVERY_MS)
        val isForwardJump = candidate.timeMs > (expectedTime + MAX_SINGLE_UDP_FUTURE_DRIFT_MS) ||
            candidate.timeMs > (lastKnown + MAX_HTTP_FUTURE_DRIFT_MS)

        if (!isBackward && !isForwardJump) {
            return candidate
        }

        if (isLargeBackward) {
            if (!candidate.isTlsAuthenticated) {
                safeLog(
                    Log.WARN,
                    "Candidate from ${candidate.source} drifts backward > ${MAX_BACKWARD_QUORUM_RECOVERY_MS}ms without TLS; rejected"
                )
                return null
            }
            return tryFormQuorum(
                candidate = candidate,
                candidateProvider = candidateProvider,
                quorumCandidates = quorumCandidates,
                requireTls = true,
                reason = "backward_self_heal"
            )
        }

        if (isForwardJump) {
            if (!candidate.isTlsAuthenticated) {
                safeLog(
                    Log.WARN,
                    "Rejecting UDP forward jump > ${MAX_SINGLE_UDP_FUTURE_DRIFT_MS}ms from ${candidate.source} (time=${candidate.timeMs}, expected=$expectedTime)"
                )
                return null
            }
            return tryFormQuorum(
                candidate = candidate,
                candidateProvider = candidateProvider,
                quorumCandidates = quorumCandidates,
                requireTls = true,
                reason = "forward_jump"
            )
        }

        // Moderate backward drift (between 10s and 5m): require independent 2-provider quorum
        return tryFormQuorum(
            candidate = candidate,
            candidateProvider = candidateProvider,
            quorumCandidates = quorumCandidates,
            requireTls = candidate.isTlsAuthenticated,
            reason = "moderate_backward"
        )
    }

    private fun computeExpectedTimeMs(candidateElapsedMs: Long, lastKnown: Long): Long {
        val anchor = TrustedTimeProvider.getCurrentAnchor()
        if (anchor.trueTimeMs > 0L && anchor.isStrictlyTrusted && candidateElapsedMs >= anchor.elapsedMs) {
            return maxOf(lastKnown, anchor.trueTimeMs + (candidateElapsedMs - anchor.elapsedMs))
        }
        return lastKnown
    }

    private fun tryFormQuorum(
        candidate: SntpResult,
        candidateProvider: String,
        quorumCandidates: MutableList<SntpResult>,
        requireTls: Boolean,
        reason: String
    ): SntpResult? {
        val matching = quorumCandidates.firstOrNull { prev ->
            val prevProvider = prev.providerId.ifBlank { prev.source }
            (!requireTls || prev.isTlsAuthenticated) &&
                prevProvider != candidateProvider &&
                prev.source != candidate.source &&
                kotlin.math.abs(
                    (candidate.timeMs - candidate.elapsedRealtimeMs) -
                        (prev.timeMs - prev.elapsedRealtimeMs)
                ) <= QUORUM_SERVER_AGREEMENT_MS
        }
        if (matching != null) {
            safeLog(
                Log.INFO,
                "Time sync ($reason) verified by 2-provider quorum (agreement within ${QUORUM_SERVER_AGREEMENT_MS}ms): " +
                    "${matching.source} & ${candidate.source}"
            )
            return candidate.copy(
                source = "${candidate.source} [quorum:${matching.source}]",
                isQuorumVerified = true
            )
        }

        safeLog(
            Log.WARN,
            "Candidate from ${candidate.source} (provider=$candidateProvider, reason=$reason, time=${candidate.timeMs}) awaiting independent quorum confirmation"
        )
        quorumCandidates.add(candidate)
        return null
    }

    private fun isBeforeVerifiedFloor(candidateTimeMs: Long, sourceLabel: String): Boolean {
        if (!TrustedTimeProvider.hasEverSynced()) return false
        val lastKnown = TrustedTimeProvider.getLastKnownTrueTime()
        if (lastKnown > 0L && candidateTimeMs < (lastKnown - MAX_BACKWARD_QUORUM_RECOVERY_MS)) {
            Log.w(TAG, "Rejecting time from $sourceLabel: $candidateTimeMs is earlier than maximum quorum recovery boundary ${lastKnown - MAX_BACKWARD_QUORUM_RECOVERY_MS}")
            return true
        }
        return false
    }

    /**
     * Queries a single SNTP server via UDP socket conforming to RFC 4330.
     */
    private fun queryUdpServer(
        host: String,
        timeoutMs: Int,
        failureReasons: MutableList<String>? = null,
        onError: ((Throwable) -> Unit)? = null
    ): SntpResult? {
        var socket: DatagramSocket? = null
        return try {
            val address = InetAddress.getByName(host)
            val buffer = ByteArray(NTP_PACKET_SIZE)

            // Setup client mode packet
            buffer[0] = NTP_MODE_CLIENT

            val requestTicks = SystemClock.elapsedRealtime()
            val requestTime = System.currentTimeMillis()
            writeTimeStamp(buffer, TRANSMIT_TIME_OFFSET, requestTime)

            val requestPacket = DatagramPacket(buffer, buffer.size, address, NTP_PORT)
            socket = DatagramSocket().apply {
                soTimeout = timeoutMs
                connect(address, NTP_PORT)
            }

            socket.send(requestPacket)

            val responseBuffer = ByteArray(NTP_PACKET_SIZE)
            val responsePacket = DatagramPacket(responseBuffer, responseBuffer.size)
            socket.receive(responsePacket)
            val responseTicks = SystemClock.elapsedRealtime()

            val roundTripLatency = responseTicks - requestTicks
            if (responsePacket.length < NTP_PACKET_SIZE) {
                Log.w(TAG, "Malformed NTP response length: ${responsePacket.length} from $host")
                return null
            }

            val leapIndicator = (responseBuffer[0].toInt() shr 6) and 0x03
            val mode = responseBuffer[0].toInt() and 0x07
            val stratum = responseBuffer[1].toInt() and 0xFF

            // Mode 4 = Server, Mode 5 = Broadcast
            if (mode != 4 && mode != 5) {
                Log.w(TAG, "Invalid NTP response mode: $mode from $host")
                return null
            }

            // Stratum 0 is Kiss-o'-Death packet
            if (stratum == 0 || stratum > 15) {
                Log.w(TAG, "Unusable NTP stratum: $stratum (Kiss-o'-Death or unsynchronized) from $host")
                return null
            }

            // Leap indicator 3 indicates alarm condition (clock not synchronized)
            if (leapIndicator == 3) {
                Log.w(TAG, "NTP server reported unsynchronized leap indicator: $leapIndicator from $host")
                return null
            }

            val originateMatches = (0 until 8).all { i ->
                buffer[TRANSMIT_TIME_OFFSET + i] == responseBuffer[ORIGINATE_TIME_OFFSET + i]
            }
            if (!originateMatches) {
                Log.w(TAG, "Originate timestamp mismatch from $host (possible replay or spoofed packet)")
                return null
            }

            val originateTime = readTimeStamp(responseBuffer, ORIGINATE_TIME_OFFSET)
            val receiveTime = readTimeStamp(responseBuffer, RECEIVE_TIME_OFFSET)
            val transmitTime = readTimeStamp(responseBuffer, TRANSMIT_TIME_OFFSET)

            if (transmitTime <= 0L) {
                Log.w(TAG, "Invalid transmit timestamp: $transmitTime from $host")
                return null
            }

            // Standard RFC 4330 clock calculation:
            // Round trip delay = (responseTicks - requestTicks) - (transmitTime - receiveTime)
            // Clock true time at response arrival = transmitTime + (roundTripDelay / 2)
            val serverProcessingDelay = if (receiveTime > 0L && transmitTime >= receiveTime) {
                transmitTime - receiveTime
            } else {
                0L
            }
            val netDelay = maxOf(0L, roundTripLatency - serverProcessingDelay)
            val ntpTime = transmitTime + (netDelay / 2)

            if (ntpTime < MIN_PLAUSIBLE_EPOCH_MS) {
                Log.w(TAG, "Unreasonable NTP timestamp: $ntpTime from $host (before 2024 boundary)")
                return null
            }

            if (isBeforeVerifiedFloor(ntpTime, host)) {
                return null
            }

            SntpResult(
                timeMs = ntpTime,
                elapsedRealtimeMs = responseTicks,
                roundTripLatencyMs = roundTripLatency,
                source = "SNTP: $host",
                isTlsAuthenticated = false,
                providerId = "udp:$host"
            )
        } catch (e: Exception) {
            Log.w(TAG, "SNTP query failed for host: $host - ${e.message}")
            onError?.invoke(e)
            val errno = SocketBlockClassifier.extractErrnoLabel(e)
            val label = if (errno != null) "$host:${e.javaClass.simpleName}($errno)" else "$host:${e.javaClass.simpleName}"
            failureReasons?.add(label)
            null
        } finally {
            try {
                socket?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing UDP socket", e)
            }
        }
    }

    /**
     * Queries standard HTTP "Date" headers via lightweight TLS-authenticated HTTPS HEAD requests.
     */
    fun queryHttpDateFallback(timeoutMs: Int = TIMEOUT_HTTP_MS): SntpResult? {
        val quorumCandidates = mutableListOf<SntpResult>()
        for (endpoint in HTTP_ENDPOINTS) {
            val result = httpQueryInvoker(endpoint, timeoutMs, null, null) ?: continue
            val evaluated = evaluateCandidate(result, quorumCandidates)
            if (evaluated != null) {
                safeLog(Log.INFO, "HTTP Date query succeeded from ${evaluated.source}: estimatedTrueTime=${evaluated.timeMs}, latency=${evaluated.roundTripLatencyMs}ms")
                return evaluated
            }
        }
        return null
    }

    private fun queryHttpEndpoint(
        endpoint: HttpTimeEndpoint,
        timeoutMs: Int,
        failureReasons: MutableList<String>? = null,
        onError: ((Throwable) -> Unit)? = null
    ): SntpResult? {
        val urlString = endpoint.url
        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlString)
            val hostLabel = url.host
            val requestTicks = SystemClock.elapsedRealtime()
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                useCaches = false
            }
            connection.connect()
            val responseTicks = SystemClock.elapsedRealtime()
            val latency = responseTicks - requestTicks

            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                safeLog(Log.WARN, "Rejecting HTTP Date from $urlString: invalid response code $responseCode (captive portal / redirect / error)")
                failureReasons?.add("$hostLabel:HTTP $responseCode")
                return null
            }

            val dateHeader = connection.getHeaderField("Date")
            val parsedHeaderMs: Long? = if (!dateHeader.isNullOrBlank()) {
                try {
                    HTTP_DATE_FORMAT.get()?.parse(dateHeader)?.time
                } catch (pe: Exception) {
                    safeLog(Log.WARN, "Failed parsing Date header: $dateHeader from $urlString", pe)
                    null
                }
            } else {
                null
            }

            // Fall back to connection.date if header string parse was unsuccessful
            val headerTimeMs = parsedHeaderMs ?: connection.date.takeIf { it > 0L }
            if (headerTimeMs != null && headerTimeMs > 0L) {
                val estimatedTrueTime = headerTimeMs + (latency / 2)
                if (estimatedTrueTime < MIN_PLAUSIBLE_EPOCH_MS) {
                    safeLog(Log.WARN, "Rejecting HTTP Date from $urlString: estimated timestamp $estimatedTrueTime is before 2024 boundary")
                    failureReasons?.add("$hostLabel:Before2024")
                    return null
                }
                return SntpResult(
                    timeMs = estimatedTrueTime,
                    elapsedRealtimeMs = responseTicks,
                    roundTripLatencyMs = latency,
                    source = "HTTP: ${url.host}",
                    isTlsAuthenticated = true,
                    providerId = endpoint.providerId
                )
            } else {
                failureReasons?.add("$hostLabel:NoDate")
            }
        } catch (e: Exception) {
            val hostLabel = try { URL(urlString).host } catch (_: Exception) { urlString }
            safeLog(Log.WARN, "HTTP Date query failed for $urlString: ${e.message}")
            onError?.invoke(e)
            val errno = SocketBlockClassifier.extractErrnoLabel(e)
            val label = if (errno != null) "$hostLabel:${e.javaClass.simpleName}($errno)" else "$hostLabel:${e.javaClass.simpleName}"
            failureReasons?.add(label)
        } finally {
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                safeLog(Log.WARN, "Error disconnecting HTTP connection", e)
            }
        }
        return null
    }

    private fun safeLog(priority: Int, message: String, throwable: Throwable? = null) {
        try {
            when (priority) {
                Log.DEBUG -> Log.d(TAG, message, throwable)
                Log.INFO -> Log.i(TAG, message, throwable)
                Log.WARN -> Log.w(TAG, message, throwable)
                else -> Log.e(TAG, message, throwable)
            }
        } catch (e: RuntimeException) {
            if (e.message?.contains("not mocked") != true) throw e
        }
    }

    /**
     * Reads a 32-bit big-endian unsigned integer from [buffer] at [offset].
     */
    private fun read32(buffer: ByteArray, offset: Int): Long {
        val b0 = buffer[offset].toLong() and 0xFF
        val b1 = buffer[offset + 1].toLong() and 0xFF
        val b2 = buffer[offset + 2].toLong() and 0xFF
        val b3 = buffer[offset + 3].toLong() and 0xFF
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    /**
     * Reads an RFC 4330 64-bit NTP timestamp (32-bit seconds + 32-bit fraction)
     * and converts it to Unix epoch milliseconds.
     */
    private fun readTimeStamp(buffer: ByteArray, offset: Int): Long {
        val seconds = read32(buffer, offset)
        val fraction = read32(buffer, offset + 4)
        if (seconds == 0L && fraction == 0L) {
            return 0L
        }
        val epochSeconds = seconds - OFFSET_1900_TO_1970
        val fractionMillis = (fraction * 1000L) / 0x100000000L
        return (epochSeconds * 1000L) + fractionMillis
    }

    /**
     * Writes an RFC 4330 64-bit NTP timestamp from Unix epoch milliseconds into [buffer] at [offset].
     */
    private fun writeTimeStamp(buffer: ByteArray, offset: Int, timeMs: Long) {
        if (timeMs <= 0L) {
            for (i in 0 until 8) {
                buffer[offset + i] = 0
            }
            return
        }

        val seconds = (timeMs / 1000L) + OFFSET_1900_TO_1970
        val fraction = ((timeMs % 1000L) * 0x100000000L) / 1000L

        buffer[offset] = (seconds shr 24).toByte()
        buffer[offset + 1] = (seconds shr 16).toByte()
        buffer[offset + 2] = (seconds shr 8).toByte()
        buffer[offset + 3] = seconds.toByte()

        buffer[offset + 4] = (fraction shr 24).toByte()
        buffer[offset + 5] = (fraction shr 16).toByte()
        buffer[offset + 6] = (fraction shr 8).toByte()
        buffer[offset + 7] = fraction.toByte()
    }
}
