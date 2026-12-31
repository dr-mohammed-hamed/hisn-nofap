package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.ConnectRecoveryStore
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbException
import io.github.rhythmcache.adb.FileKeyProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Handles local wireless ADB connect-port discovery, host candidate filtering, TLS connection
 * retries, and failure classification for [DeviceOwnerPromoter].
 */
internal object AdbConnectSessionController {

    private const val TAG = "AntiPorn_AdbConnect"
    internal const val LOCALHOST = "127.0.0.1"
    internal const val LOOPBACK_CONNECT_TIMEOUT_MS = 2_500L
    internal val POST_PAIRING_NOT_PAIRED_BACKOFF_MS = longArrayOf(800L, 1_200L, 1_800L, 2_500L)
    internal const val DEFAULT_TLS_CONNECT_TIMEOUT_MS = 30_000L

    private fun localizedString(context: Context, resId: Int, vararg args: Any): String? = try {
        val value = if (args.isEmpty()) context.resources.getString(resId) else context.resources.getString(resId, *args)
        value.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed resolving string resource id=$resId")
        null
    }

    fun isNotPairedException(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is AdbException.NotPaired) return true
            cur = cur.cause
        }
        return false
    }

    internal fun nextPostPairingNotPairedDelayMs(
        justPairedInCurrentRun: Boolean,
        isFallbackPort: Boolean,
        retryIndex: Int,
        remainingBudgetMs: Long,
        reserveBudgetMs: Long,
        backoffScheduleMs: LongArray = POST_PAIRING_NOT_PAIRED_BACKOFF_MS
    ): Long? {
        if (!justPairedInCurrentRun || isFallbackPort) return null
        if (retryIndex !in backoffScheduleMs.indices) return null
        val plannedDelay = backoffScheduleMs[retryIndex]
        if (plannedDelay <= 0L) return null
        if (remainingBudgetMs != Long.MAX_VALUE) {
            val safeReserve = reserveBudgetMs.coerceAtLeast(0L)
            if (remainingBudgetMs <= 0L || remainingBudgetMs <= safeReserve) return null
            if (plannedDelay >= remainingBudgetMs - safeReserve) return null
        }
        return plannedDelay
    }

    internal data class ConnectLoopOutcome<T>(
        val client: T?,
        val connectedPort: Int,
        val lastException: Exception?,
        val lastExceptionIsFallback: Boolean,
        val lastExceptionIsExplicit: Boolean = false
    )

    internal suspend fun <T : Any> executeConnectAttempts(
        endpoints: List<Pair<String, Int>>,
        initialPort: Int,
        hasExplicitPort: Boolean,
        excludedPort: Int?,
        additionalPorts: Set<Int>,
        singleAttemptPorts: Set<Int>,
        justPairedInCurrentRun: Boolean,
        remainingBudgetProvider: () -> Long,
        candidateReserveBudgetMs: Long,
        capturedConnectPortProvider: () -> Int = { 0 },
        sleeper: suspend (Long) -> Unit = { delay(it) },
        connector: suspend (host: String, port: Int, isFallbackPort: Boolean, timeoutMs: Long?, candidateIndex: Int) -> T,
        onConnected: (Int) -> Unit = {}
    ): ConnectLoopOutcome<T> {
        var lastException: Exception? = null
        var lastExceptionIsFallback = false
        var lastExceptionIsExplicit = false
        var primaryNotPairedException: Exception? = null
        var primaryNotPairedIsExplicit = false
        var connectedClient: T? = null
        var connectedPort = initialPort
        var isRetry = false
        var postPairNotPairedRetries = 0
        var postPairBackoffEndpointIndex: Int? = null

        hostLoop@ for ((index, endpoint) in endpoints.withIndex()) {
            val (host, candidatePort) = endpoint
            val remainingBudgetMs = remainingBudgetProvider()
            if (index > 0 && remainingBudgetMs <= candidateReserveBudgetMs) {
                Timber.tag(TAG).w("Stopping connect candidate attempts due to low remaining budget")
                break@hostLoop
            }
            var effectiveConnectPort = candidatePort
            val isFallbackPort = candidatePort in singleAttemptPorts
            val maxAttempts = if (isFallbackPort) 1 else 2
            var attempt = 1
            while (attempt <= maxAttempts) {
                if (isRetry && !hasExplicitPort && candidatePort !in additionalPorts && !isFallbackPort) {
                    effectiveConnectPort = capturedConnectPortProvider()
                        .takeIf { it in 1..65535 && it != excludedPort }
                        ?: effectiveConnectPort
                }
                val timeoutMs: Long? = if (isFallbackPort) {
                    computeLoopbackCandidateTimeoutMs(
                        candidateIndex = index,
                        remainingBudgetMs = remainingBudgetProvider(),
                        reserveBudgetMs = candidateReserveBudgetMs
                    ) ?: break@hostLoop
                } else {
                    val remaining = remainingBudgetProvider()
                    if (remaining != Long.MAX_VALUE) {
                        val safeReserve = candidateReserveBudgetMs.coerceAtLeast(0L)
                        val bounded = (remaining - safeReserve).coerceAtMost(DEFAULT_TLS_CONNECT_TIMEOUT_MS)
                        if (bounded <= 0L) {
                            if (lastException == null) {
                                lastException = SocketTimeoutException("Connect budget exhausted")
                                lastExceptionIsFallback = isFallbackPort
                                lastExceptionIsExplicit = hasExplicitPort
                            }
                            break@hostLoop
                        }
                        bounded
                    } else {
                        null
                    }
                }
                try {
                    Timber.tag(TAG).i("Connecting to ADB service (attempt $attempt, postPairRetry=$postPairNotPairedRetries)")
                    connectedClient = connector(host, effectiveConnectPort, isFallbackPort, timeoutMs, index)
                    connectedPort = effectiveConnectPort
                    onConnected(connectedPort)
                    break@hostLoop
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isFallbackPort && isNotPairedException(e) && primaryNotPairedException == null) {
                        primaryNotPairedException = e
                        primaryNotPairedIsExplicit = hasExplicitPort
                    }
                    lastException = e
                    lastExceptionIsFallback = isFallbackPort
                    lastExceptionIsExplicit = hasExplicitPort
                    isRetry = true
                    Timber.tag(TAG).w("Connect attempt $attempt failed: ${e.javaClass.simpleName}")
                    val isNotPaired = isNotPairedException(e)
                    if (isNotPaired && justPairedInCurrentRun && !isFallbackPort) {
                        if (postPairBackoffEndpointIndex == null) {
                            postPairBackoffEndpointIndex = index
                        }
                        if (index == postPairBackoffEndpointIndex) {
                            val postPairDelay = nextPostPairingNotPairedDelayMs(
                                justPairedInCurrentRun = true,
                                isFallbackPort = false,
                                retryIndex = postPairNotPairedRetries,
                                remainingBudgetMs = remainingBudgetProvider(),
                                reserveBudgetMs = candidateReserveBudgetMs
                            )
                            if (postPairDelay != null) {
                                postPairNotPairedRetries++
                                Timber.tag(TAG).i("adbd returned NotPaired right after pairing; waiting ${postPairDelay}ms (retry #$postPairNotPairedRetries)")
                                sleeper(postPairDelay)
                                continue
                            }
                            break
                        }
                    }
                    if (attempt < maxAttempts) sleeper(500L)
                    attempt++
                }
            }
        }
        val effectiveException = if (connectedClient == null && primaryNotPairedException != null) {
            primaryNotPairedException
        } else {
            lastException
        }
        val effectiveIsFallback = if (connectedClient == null && primaryNotPairedException != null) {
            false
        } else {
            lastExceptionIsFallback
        }
        val effectiveIsExplicit = if (connectedClient == null && primaryNotPairedException != null) {
            primaryNotPairedIsExplicit
        } else {
            lastExceptionIsExplicit
        }
        return ConnectLoopOutcome(
            client = connectedClient,
            connectedPort = connectedPort,
            lastException = effectiveException,
            lastExceptionIsFallback = effectiveIsFallback,
            lastExceptionIsExplicit = effectiveIsExplicit
        )
    }

    fun isRecoverableWrongPairingCode(t: Throwable): Boolean =
        AdbPairingGateway.isRecoverableWrongPairingCode(t)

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
        lastExceptionIsFallback: Boolean = false,
        justPairedInCurrentRun: Boolean = false,
        keyVerifiedForRetry: Boolean = justPairedInCurrentRun,
        hasExplicitPort: Boolean = false,
        discoveryResolutionReason: ConnectDiscoveryResolutionReason? = null
    ): PromotionResult.Failure? {
        if (lastException != null && isNotPairedException(lastException) && !lastExceptionIsFallback) {
            // C11: An unverified manual port returning NotPaired must NEVER delete or invalidate a saved key.
            // Keep the user in connect-port recovery so they can correct the port without re-pairing.
            if (hasExplicitPort && !justPairedInCurrentRun) {
                val retryPortMsg = localizedString(appContext, R.string.provisioning_error_connect_port_timeout)
                    ?: "Could not verify pairing on the entered connect port. Recheck the port and retry."
                return PromotionResult.Failure(
                    message = retryPortMsg,
                    cause = lastException,
                    reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT,
                    discoveryResolutionReason = discoveryResolutionReason ?: ConnectDiscoveryResolutionReason.EXPLICIT_PORT,
                    allowKeyInvalidation = false
                )
            }
            val notPairedMsg = if (justPairedInCurrentRun && keyVerifiedForRetry) {
                localizedString(appContext, R.string.provisioning_error_adb_key_sync_delayed)
                    ?: "Pairing succeeded, but the system delayed activating the key. Retry without a new code or toggle Wireless debugging."
            } else {
                localizedString(appContext, R.string.provisioning_error_adb_not_paired)
                    ?: "Wireless pairing session expired. Please enter a new pairing code."
            }
            return PromotionResult.Failure(
                message = notPairedMsg,
                cause = lastException,
                reason = PromotionFailureReason.NOT_PAIRED,
                discoveryResolutionReason = discoveryResolutionReason,
                allowKeyInvalidation = !justPairedInCurrentRun && !hasExplicitPort
            )
        }
        if (justPairedInCurrentRun && !keyVerifiedForRetry && lastException != null &&
            (usedLoopbackFallbackOnly ||
                isTransportConnectFailure(lastException) ||
                (lastExceptionIsFallback && isNotPairedException(lastException)))
        ) {
            val storageErr = localizedString(appContext, R.string.provisioning_error_pairing_key_storage_failed)
                ?: "Could not save the pairing key on this device. Please pair again."
            return PromotionResult.Failure(
                message = storageErr,
                cause = lastException,
                reason = PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED,
                discoveryResolutionReason = discoveryResolutionReason,
                allowKeyInvalidation = false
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
                reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT,
                discoveryResolutionReason = discoveryResolutionReason,
                allowKeyInvalidation = false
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
        val safeMax = maxTimeoutMs.coerceAtLeast(1L)
        if (remainingBudgetMs == Long.MAX_VALUE) return safeMax
        if (remainingBudgetMs <= 0L) return null
        val safeReserve = reserveBudgetMs.coerceAtLeast(0L)
        val availableMs = if (candidateIndex > 0) remainingBudgetMs - safeReserve else remainingBudgetMs
        if (availableMs < 500L) return null
        return availableMs.coerceAtMost(safeMax)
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
            isDiscoveryDenied = { AdbPairingNotificationService.isConnectDiscoveryDenied(flowMode) },
            isDiscoveryInvalidConfig = { AdbPairingNotificationService.isConnectDiscoveryInvalidConfig(flowMode) },
            isDiscoveryUnavailable = {
                !AdbPairingNotificationService.isServiceActive() ||
                    AdbPairingNotificationService.activeFlowMode() != flowMode
            },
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
        connectTimeoutMs: Long? = null,
        remainingBudgetProvider: (() -> Long)? = null
    ): OwnedAdbSession? {
        val port = fallbackPort.takeIf { it in 1..65535 }
            ?: AdbPairingNotificationService.capturedConnectPort.takeIf { it in 1..65535 }
            ?: return null
        val hosts = LocalAdbEndpointPolicy.filterAllowedHosts(
            candidates = hostsOverride ?: connectCandidateHosts()
        )
        if (hosts.isEmpty()) return null
        val baseBudgetMs = connectTimeoutMs ?: DEFAULT_TLS_CONNECT_TIMEOUT_MS
        val parentRemaining = remainingBudgetProvider?.invoke() ?: Long.MAX_VALUE
        val effectiveTotalMs = if (parentRemaining == Long.MAX_VALUE) {
            baseBudgetMs.coerceAtLeast(1L)
        } else {
            minOf(baseBudgetMs.coerceAtLeast(1L), parentRemaining)
        }
        if (effectiveTotalMs <= 0L) {
            Timber.tag(TAG).w("Skipping TLS reconnect: no remaining budget")
            return null
        }
        // Share ONE monotonic deadline across all candidate hosts so reconnect never restarts a full 30s per host.
        val sharedDeadline = AdbSocketDeadline(effectiveTotalMs)
        for (host in hosts) {
            if (sharedDeadline.isExpired()) {
                Timber.tag(TAG).w("Stopping TLS reconnect host loop: shared deadline expired")
                break
            }
            try {
                val client = AdbSessionConnector.connectTlsBounded(
                    host = host,
                    port = port,
                    keyProvider = keyProvider,
                    timeoutMs = sharedDeadline.remainingMs().coerceAtLeast(1L),
                    deadlineOverride = sharedDeadline
                )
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
        justPairedInCurrentRun: Boolean = false,
        keyVerifiedForRetry: Boolean = justPairedInCurrentRun,
        onConnected: () -> Unit,
        block: suspend (OwnedAdbSession, suspend () -> OwnedAdbSession?, suspend () -> OwnedAdbSession?) -> PromotionResult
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
            if (justPairedInCurrentRun && !keyVerifiedForRetry) {
                val storageErr = localizedString(appContext, R.string.provisioning_error_pairing_key_storage_failed)
                    ?: "Could not save the pairing key on this device. Please pair again."
                Timber.tag(TAG).e(storageErr)
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "CONNECT_PORT_TIMEOUT_KEY_UNPERSISTED",
                    isSuccess = false,
                    details = "discoveryReason=${resolution.reason.name}",
                    error = "key_unpersisted"
                )
                return PromotionResult.Failure(
                    storageErr,
                    reason = PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED,
                    discoveryResolutionReason = resolution.reason
                )
            }
            val discoveryEvent = when (resolution.reason) {
                ConnectDiscoveryResolutionReason.PERMISSION_DENIED -> "CONNECT_DISCOVERY_DENIED"
                ConnectDiscoveryResolutionReason.INVALID_CONFIGURATION -> "CONNECT_DISCOVERY_INVALID_CONFIG"
                ConnectDiscoveryResolutionReason.DISCOVERY_UNAVAILABLE -> "CONNECT_DISCOVERY_UNAVAILABLE"
                else -> "CONNECT_PORT_TIMEOUT"
            }
            val timeoutErr = localizedString(appContext, R.string.provisioning_error_connect_port_timeout)
                ?: "Connect port discovery timed out after successful pairing"
            Timber.tag(TAG).w("Connect discovery ended without port (event=$discoveryEvent, reason=${resolution.reason})")
            BlackBoxRecorder.recordPairing(
                appContext,
                discoveryEvent,
                isSuccess = false,
                details = "discoveryReason=${resolution.reason.name}, flowMode=${flowMode.name}",
                error = resolution.reason.name
            )
            return PromotionResult.Failure(
                timeoutErr,
                reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT,
                discoveryResolutionReason = resolution.reason
            )
        }
        Timber.tag(TAG).i("Connecting to discovered ADB service")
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
        val outcome = executeConnectAttempts(
            endpoints = endpoints,
            initialPort = effectiveConnectPort,
            hasExplicitPort = hasExplicitPort,
            excludedPort = excludedPort,
            additionalPorts = additionalPorts.toSet(),
            singleAttemptPorts = singleAttemptPorts,
            justPairedInCurrentRun = justPairedInCurrentRun,
            remainingBudgetProvider = remainingBudgetProvider,
            candidateReserveBudgetMs = candidateReserveBudgetMs,
            capturedConnectPortProvider = { AdbPairingNotificationService.capturedConnectPort },
            connector = { host, port, _, timeoutMs, _ ->
                val effectiveTimeoutMs = (timeoutMs ?: DEFAULT_TLS_CONNECT_TIMEOUT_MS).coerceAtLeast(1L)
                AdbSessionConnector.connectTlsBounded(
                    host = host,
                    port = port,
                    keyProvider = keyProvider,
                    timeoutMs = effectiveTimeoutMs
                )
            },
            onConnected = { connectedPort ->
                onConnected()
                AdbLoopbackPortProber.saveLastConnectPort(appContext, connectedPort)
            }
        )
        val client = outcome.client
        val connectedPort = outcome.connectedPort
        val lastException = outcome.lastException
        val lastExceptionIsFallback = outcome.lastExceptionIsFallback
        if (client == null) {
            val classified = classifyConnectFailure(
                appContext = appContext,
                lastException = lastException,
                usedLoopbackFallbackOnly = usedLoopbackFallbackOnly,
                preserveRecoveryOnTransientError = preserveRecoveryOnTransientError,
                lastExceptionIsFallback = lastExceptionIsFallback,
                justPairedInCurrentRun = justPairedInCurrentRun,
                keyVerifiedForRetry = keyVerifiedForRetry,
                hasExplicitPort = hasExplicitPort || outcome.lastExceptionIsExplicit,
                discoveryResolutionReason = resolution.reason
            )
            if (classified != null) {
                val event = when (classified.reason) {
                    PromotionFailureReason.NOT_PAIRED -> "CONNECT_NOT_PAIRED"
                    PromotionFailureReason.PAIRING_KEY_STORAGE_FAILED -> "CONNECT_KEY_STORAGE_FAILED"
                    else -> "CONNECT_PORT_TIMEOUT"
                }
                Timber.tag(TAG).e("Connect failed ($event); reason=${classified.reason}, allowKeyInvalidation=${classified.allowKeyInvalidation}")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    event,
                    isSuccess = false,
                    details = "loopbackFallbackCandidates=${probedLoopbackPorts.size}, hasExplicitPort=$hasExplicitPort, justPaired=$justPairedInCurrentRun, keyResumable=$keyVerifiedForRetry, allowKeyInvalidation=${classified.allowKeyInvalidation}",
                    error = lastException?.javaClass?.simpleName ?: classified.reason.name
                )
                return classified
            }
            throw (lastException ?: IllegalStateException("Failed to connect over TLS"))
        }
        val reconnectProvider: suspend () -> OwnedAdbSession? = {
            openFreshAdbClient(
                appContext = appContext,
                fallbackPort = connectedPort,
                keyProvider = keyProvider,
                connectTimeoutMs = DEFAULT_TLS_CONNECT_TIMEOUT_MS,
                remainingBudgetProvider = remainingBudgetProvider
            )
        }
        // Independent bounded budget for NonCancellable finally freeze recovery (§7.3).
        val recoveryReconnectProvider: suspend () -> OwnedAdbSession? = {
            openFreshAdbClient(
                appContext = appContext,
                fallbackPort = connectedPort,
                keyProvider = keyProvider,
                connectTimeoutMs = AdbPackageFreezeManager.RECONNECT_FINALLY_TIMEOUT_MS
            )
        }
        return client.use { block(it, reconnectProvider, recoveryReconnectProvider) }
    }
}
