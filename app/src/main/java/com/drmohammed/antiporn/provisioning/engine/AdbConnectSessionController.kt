package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.PairingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

/**
 * Handles local wireless ADB connect-port discovery, host candidate filtering, TLS connection
 * retries, and failure classification for [DeviceOwnerPromoter].
 */
internal object AdbConnectSessionController {

    private const val TAG = "AntiPorn_AdbConnect"
    internal const val LOCALHOST = "127.0.0.1"
    internal const val LOOPBACK_CONNECT_TIMEOUT_MS = 2_500L

    private fun localizedString(context: Context, resId: Int, vararg args: Any): String? = runCatching {
        if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun isNotPairedException(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is AdbException.NotPaired) return true
            cur = cur.cause
        }
        return false
    }

    fun isRecoverableWrongPairingCode(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is PairingException) {
                val msg = cur.message?.lowercase(Locale.ROOT).orEmpty()
                if (msg.contains("wrong pairing code") ||
                    msg.contains("incorrect") ||
                    msg.contains("decrypt") ||
                    msg.contains("authentication failed") ||
                    msg.contains("peer info")
                ) {
                    return true
                }
            }
            cur = cur.cause
        }
        return false
    }

    fun isTransportConnectFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is ConnectException ||
                cur is NoRouteToHostException ||
                cur is UnknownHostException ||
                cur is SocketTimeoutException ||
                cur is EOFException ||
                cur is AdbException.Timeout ||
                cur is AdbException.Transport ||
                cur is AdbException.Io
            ) return true
            cur = cur.cause
        }
        return false
    }

    fun classifyConnectFailure(
        appContext: Context,
        lastException: Throwable?,
        usedLoopbackFallbackOnly: Boolean,
        preserveRecoveryOnTransientError: Boolean,
        lastExceptionIsFallback: Boolean = false
    ): PromotionResult.Failure? {
        if (lastException != null && isNotPairedException(lastException) && !lastExceptionIsFallback) {
            val notPairedMsg = localizedString(appContext, R.string.provisioning_error_adb_not_paired)
                ?: "Wireless pairing session expired. Please enter a new pairing code."
            return PromotionResult.Failure(
                message = notPairedMsg,
                cause = lastException,
                reason = PromotionFailureReason.NOT_PAIRED
            )
        }
        if (usedLoopbackFallbackOnly ||
            lastExceptionIsFallback && lastException != null && isNotPairedException(lastException) ||
            (preserveRecoveryOnTransientError && lastException != null && isTransportConnectFailure(lastException))
        ) {
            val timeoutErr = localizedString(appContext, R.string.provisioning_error_connect_port_timeout)
                ?: "Connect port discovery timed out after successful pairing"
            return PromotionResult.Failure(
                message = timeoutErr,
                cause = lastException,
                reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT
            )
        }
        return null
    }

    fun pairingCandidateHosts(
        pairingHost: String? = AdbMdnsDiscovery.lastDiscoveredPairingHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): List<String> = LocalAdbEndpointPolicy.filterAllowedHosts(
        candidates = listOf(LOCALHOST, pairingHost, legacyHost),
        localAddressesProvider = localAddressesProvider
    )

    fun connectCandidateHosts(
        connectHost: String? = AdbMdnsDiscovery.lastDiscoveredConnectHost,
        legacyHost: String? = AdbMdnsDiscovery.lastDiscoveredHost,
        localAddressesProvider: () -> Set<String> = LocalAdbEndpointPolicy::queryLocalInterfaceAddresses
    ): List<String> = LocalAdbEndpointPolicy.filterAllowedHosts(
        candidates = listOf(LOCALHOST, connectHost, legacyHost),
        localAddressesProvider = localAddressesProvider
    )

    fun shouldTreatConnectFailureAsPortTimeout(
        hasExplicitPort: Boolean,
        primaryPort: Int,
        probedLoopbackPorts: Set<Int>,
        additionalMdnsPorts: List<Int>
    ): Boolean = !hasExplicitPort &&
        probedLoopbackPorts.isNotEmpty() &&
        primaryPort in probedLoopbackPorts &&
        additionalMdnsPorts.isEmpty()

    fun computeLoopbackCandidateTimeoutMs(
        candidateIndex: Int,
        remainingBudgetMs: Long,
        reserveBudgetMs: Long,
        maxTimeoutMs: Long = LOOPBACK_CONNECT_TIMEOUT_MS
    ): Long? {
        if (candidateIndex > 0 && remainingBudgetMs <= reserveBudgetMs) return null
        if (remainingBudgetMs == Long.MAX_VALUE) return maxTimeoutMs
        val availableMs = if (candidateIndex > 0) remainingBudgetMs - reserveBudgetMs else remainingBudgetMs
        return availableMs.coerceIn(500L, maxTimeoutMs)
    }

    suspend fun resolveConnectPort(
        appContext: Context,
        connectPort: Int,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        excludedPairingPort: Int = 0,
        remainingBudgetProvider: () -> Long = { Long.MAX_VALUE },
        probeReserveBudgetMs: Long = AdbLoopbackPortProber.MIN_RESERVE_FOR_DPM_MS,
        onLoopbackCandidates: (List<Int>) -> Unit = {}
    ): DiscoveryResolution {
        return ConnectPortDiscoveryCoordinator.resolveWithCandidates(
            explicitPort = connectPort,
            currentPort = { AdbPairingNotificationService.capturedConnectPort },
            refresh = {
                AdbPairingNotificationService.refreshMdns(
                    appContext,
                    forConnectPort = true,
                    flowMode = flowMode,
                    allowServiceStart = false
                )
            },
            now = { SystemClock.elapsedRealtime() },
            wait = { delay(it) },
            onAttempt = { attempt ->
                if (trackRecovery) {
                    ConnectRecoveryStore.markAttempt(appContext, attempt, flowMode)
                    AdbPairingNotificationService.reportConnectDiscoveryAttempt(attempt)
                    BlackBoxRecorder.recordPairing(
                        appContext,
                        "CONNECT_DISCOVERY_ATTEMPT",
                        isSuccess = true,
                        details = "attempt=$attempt, flowMode=${flowMode.name}"
                    )
                    appContext.sendBroadcast(
                        Intent(DeviceOwnerPromoter.ACTION_CONNECT_DISCOVERY_ATTEMPT)
                            .setPackage(appContext.packageName)
                            .putExtra(DeviceOwnerPromoter.EXTRA_CONNECT_DISCOVERY_ATTEMPT, attempt)
                            .putExtra(WirelessAdbFlowMode.EXTRA_FLOW_MODE, flowMode.name)
                    )
                }
            },
            startAttempt = startAttempt,
            fallbackCandidatesProvider = {
                if (connectPort in 1..65535) {
                    emptyList()
                } else {
                    val excluded = excludedPairingPort.takeIf { it in 1..65535 }?.let { setOf(it) } ?: emptySet()
                    val candidates = AdbLoopbackPortProber.probeOpenCandidatePorts(
                        context = appContext,
                        excludedPorts = excluded,
                        remainingBudgetMs = remainingBudgetProvider(),
                        reserveBudgetMs = probeReserveBudgetMs
                    )
                    onLoopbackCandidates(candidates)
                    BlackBoxRecorder.recordPairing(
                        appContext,
                        "CONNECT_LOOPBACK_PROBE",
                        isSuccess = candidates.isNotEmpty(),
                        details = "candidates=${candidates.size}"
                    )
                    candidates
                }
            }
        )
    }

    suspend fun openFreshAdbClient(
        appContext: Context,
        fallbackPort: Int,
        keyProvider: FileKeyProvider,
        hostsOverride: List<String>? = null,
        connectTimeoutMs: Long? = null
    ): AdbClient? {
        val port = fallbackPort.takeIf { it in 1..65535 }
            ?: AdbPairingNotificationService.capturedConnectPort.takeIf { it in 1..65535 }
            ?: return null
        val hosts = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = hostsOverride ?: connectCandidateHosts()
        )
        for (host in hosts) {
            try {
                val client = if (connectTimeoutMs != null) {
                    AdbClient.connectTls(host, port, keyProvider, null, connectTimeoutMs)
                } else {
                    AdbClient.connectTls(host, port, keyProvider)
                }
                AdbLoopbackPortProber.saveLastConnectPort(appContext, port)
                return client
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w("TLS reconnect failed: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    suspend fun connectWithRetry(
        appContext: Context,
        connectPort: Int,
        keyProvider: FileKeyProvider,
        trackRecovery: Boolean = false,
        startAttempt: Int = 1,
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        excludedPairingPort: Int = 0,
        remainingBudgetProvider: () -> Long = { Long.MAX_VALUE },
        candidateReserveBudgetMs: Long = DeviceOwnerPromoter.MIN_PROMOTION_CONNECT_RESERVE_MS,
        preserveRecoveryOnTransientError: Boolean,
        onConnected: () -> Unit,
        block: suspend (AdbClient, suspend () -> AdbClient?) -> PromotionResult
    ): PromotionResult {
        val hasExplicitPort = connectPort in 1..65535
        val excludedPort = excludedPairingPort.takeIf { it in 1..65535 }
        var probedLoopbackPorts: Set<Int> = emptySet()
        val resolution = resolveConnectPort(
            appContext = appContext,
            connectPort = connectPort,
            trackRecovery = trackRecovery,
            startAttempt = startAttempt,
            flowMode = flowMode,
            excludedPairingPort = excludedPairingPort,
            remainingBudgetProvider = remainingBudgetProvider,
            onLoopbackCandidates = { probedLoopbackPorts = it.toSet() }
        )
        var effectiveConnectPort = resolution.primaryPort
        if (effectiveConnectPort <= 0) {
            val timeoutErr = localizedString(appContext, R.string.provisioning_error_connect_port_timeout)
                ?: "Connect port discovery timed out after successful pairing"
            Timber.tag(TAG).e(timeoutErr)
            BlackBoxRecorder.recordPairing(appContext, "CONNECT_PORT_TIMEOUT", isSuccess = false, error = timeoutErr)
            return PromotionResult.Failure(timeoutErr, reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT)
        }
        Timber.tag(TAG).i("Connecting to discovered ADB service")
        var lastException: Exception? = null
        var lastExceptionIsFallback = false
        var connectedClient: AdbClient? = null
        var connectedPort = effectiveConnectPort
        var isRetry = false

        val localAddresses = LocalAdbEndpointPolicy.queryLocalInterfaceAddresses()
        val targetHosts = connectCandidateHosts(localAddressesProvider = { localAddresses })
        val hostsForPrimary = if (effectiveConnectPort in probedLoopbackPorts) listOf(LOCALHOST) else targetHosts
        val fallbackLoopbackPorts = if (hasExplicitPort) emptyList() else {
            resolution.fallbackPorts
                .filter { it in 1..65535 && it != effectiveConnectPort && it != excludedPort }
                .distinct()
        }
        val additionalPorts = if (hasExplicitPort) emptyList() else {
            AdbPairingNotificationService.discoveredConnectCandidates()
                .filter { (_, host) -> LocalAdbEndpointPolicy.isAllowedLocalAddress(host) { localAddresses } }
                .map { it.first }
                .filter {
                    it in 1..65535 &&
                        it != effectiveConnectPort &&
                        it != excludedPort &&
                        it !in fallbackLoopbackPorts
                }
                .distinct()
        }
        val usedLoopbackFallbackOnly = shouldTreatConnectFailureAsPortTimeout(
            hasExplicitPort = hasExplicitPort,
            primaryPort = resolution.primaryPort,
            probedLoopbackPorts = probedLoopbackPorts,
            additionalMdnsPorts = additionalPorts
        )
        val endpoints = (hostsForPrimary.map { it to effectiveConnectPort } +
            additionalPorts.map { LOCALHOST to it } +
            fallbackLoopbackPorts.map { LOCALHOST to it }).distinct()
        val singleAttemptPorts = probedLoopbackPorts + fallbackLoopbackPorts
        hostLoop@ for ((index, endpoint) in endpoints.withIndex()) {
            val (host, candidatePort) = endpoint
            val remainingBudgetMs = remainingBudgetProvider()
            if (index > 0 && remainingBudgetMs <= candidateReserveBudgetMs) {
                Timber.tag(TAG).w("Stopping connect candidate attempts due to low remaining budget")
                break@hostLoop
            }
            effectiveConnectPort = candidatePort
            val maxAttempts = if (candidatePort in singleAttemptPorts) 1 else 2
            for (attempt in 1..maxAttempts) {
                if (isRetry && !hasExplicitPort && candidatePort !in additionalPorts && candidatePort !in singleAttemptPorts) {
                    effectiveConnectPort = AdbPairingNotificationService.capturedConnectPort
                        .takeIf { it in 1..65535 && it != excludedPort }
                        ?: effectiveConnectPort
                }
                try {
                    Timber.tag(TAG).i("Connecting to ADB service (attempt $attempt)")
                    connectedClient = if (candidatePort in singleAttemptPorts) {
                        val candidateTimeoutMs = computeLoopbackCandidateTimeoutMs(
                            candidateIndex = index,
                            remainingBudgetMs = remainingBudgetMs,
                            reserveBudgetMs = candidateReserveBudgetMs
                        ) ?: break@hostLoop
                        AdbClient.connectTls(host, effectiveConnectPort, keyProvider, null, candidateTimeoutMs)
                    } else {
                        AdbClient.connectTls(host, effectiveConnectPort, keyProvider)
                    }
                    connectedPort = effectiveConnectPort
                    onConnected()
                    AdbLoopbackPortProber.saveLastConnectPort(appContext, connectedPort)
                    break@hostLoop
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastException = e
                    lastExceptionIsFallback = candidatePort in singleAttemptPorts
                    isRetry = true
                    Timber.tag(TAG).w("Connect attempt $attempt failed: ${e.javaClass.simpleName}")
                    if (attempt < maxAttempts) delay(500)
                }
            }
        }
        val client = connectedClient
        if (client == null) {
            val classified = classifyConnectFailure(
                appContext = appContext,
                lastException = lastException,
                usedLoopbackFallbackOnly = usedLoopbackFallbackOnly,
                preserveRecoveryOnTransientError = preserveRecoveryOnTransientError,
                lastExceptionIsFallback = lastExceptionIsFallback
            )
            if (classified != null) {
                val event = if (classified.reason == PromotionFailureReason.NOT_PAIRED) "CONNECT_NOT_PAIRED" else "CONNECT_PORT_TIMEOUT"
                Timber.tag(TAG).e(lastException, "Connect failed ($event); reason=${classified.reason}")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    event,
                    isSuccess = false,
                    details = "loopbackFallbackCandidates=${probedLoopbackPorts.size}, hasExplicitPort=$hasExplicitPort",
                    error = lastException?.let { "${it.javaClass.simpleName}: ${it.message ?: classified.message}" } ?: classified.message
                )
                return classified
            }
            throw (lastException ?: IllegalStateException("Failed to connect over TLS"))
        }
        val reconnectProvider: suspend () -> AdbClient? = { openFreshAdbClient(appContext, connectedPort, keyProvider) }
        return client.use { block(it, reconnectProvider) }
    }
}
