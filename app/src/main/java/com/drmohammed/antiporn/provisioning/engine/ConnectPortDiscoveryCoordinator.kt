package com.drmohammed.antiporn.provisioning.engine

/** Why [ConnectPortDiscoveryCoordinator] finished resolving the connect port. */
internal enum class ConnectDiscoveryResolutionReason {
    EXPLICIT_PORT,
    DISCOVERED_PORT,
    PERMISSION_DENIED,
    INVALID_CONFIGURATION,
    DISCOVERY_UNAVAILABLE,
    LOOPBACK_FALLBACK,
    TRANSIENT_TIMEOUT
}

/** Result of connect-port discovery containing a primary port, fallback candidates, and stop reason. */
internal data class DiscoveryResolution(
    val primaryPort: Int,
    val fallbackPorts: List<Int> = emptyList(),
    val reason: ConnectDiscoveryResolutionReason = ConnectDiscoveryResolutionReason.DISCOVERED_PORT
)

/** Resolves a connect port with early exit for explicit ports/denied discovery, two bounded mDNS attempts, and optional fallback probing. */
internal object ConnectPortDiscoveryCoordinator {
    private const val ATTEMPT_TIMEOUT_MS = 8_000L
    private const val POLL_INTERVAL_MS = 250L

    suspend fun resolve(
        explicitPort: Int,
        currentPort: () -> Int,
        refresh: () -> Unit,
        now: () -> Long,
        wait: suspend (Long) -> Unit,
        onAttempt: (Int) -> Unit = {},
        startAttempt: Int = 1,
        isDiscoveryDenied: () -> Boolean = { false },
        isDiscoveryInvalidConfig: () -> Boolean = { false },
        isDiscoveryUnavailable: () -> Boolean = { false }
    ): Int = resolveWithCandidates(
        explicitPort = explicitPort,
        currentPort = currentPort,
        refresh = refresh,
        now = now,
        wait = wait,
        onAttempt = onAttempt,
        startAttempt = startAttempt,
        isDiscoveryDenied = isDiscoveryDenied,
        isDiscoveryInvalidConfig = isDiscoveryInvalidConfig,
        isDiscoveryUnavailable = isDiscoveryUnavailable
    ).primaryPort

    suspend fun resolveWithCandidates(
        explicitPort: Int,
        currentPort: () -> Int,
        refresh: () -> Unit,
        now: () -> Long,
        wait: suspend (Long) -> Unit,
        onAttempt: (Int) -> Unit = {},
        startAttempt: Int = 1,
        fallbackCandidatesProvider: suspend () -> List<Int> = { emptyList() },
        isDiscoveryDenied: () -> Boolean = { false },
        isDiscoveryInvalidConfig: () -> Boolean = { false },
        isDiscoveryUnavailable: () -> Boolean = { false }
    ): DiscoveryResolution {
        fun valid(port: Int) = port.takeIf { it in 1..65535 } ?: 0
        fun terminalReasonOrNull(): ConnectDiscoveryResolutionReason? = when {
            isDiscoveryDenied() -> ConnectDiscoveryResolutionReason.PERMISSION_DENIED
            isDiscoveryInvalidConfig() -> ConnectDiscoveryResolutionReason.INVALID_CONFIGURATION
            isDiscoveryUnavailable() -> ConnectDiscoveryResolutionReason.DISCOVERY_UNAVAILABLE
            else -> null
        }

        valid(explicitPort).takeIf { it != 0 }?.let {
            return DiscoveryResolution(it, reason = ConnectDiscoveryResolutionReason.EXPLICIT_PORT)
        }
        valid(currentPort()).takeIf { it != 0 }?.let {
            return DiscoveryResolution(it, reason = ConnectDiscoveryResolutionReason.DISCOVERED_PORT)
        }
        terminalReasonOrNull()?.let { return DiscoveryResolution(0, reason = it) }
        for (attempt in startAttempt.coerceIn(1, 2)..2) {
            onAttempt(attempt)
            refresh()
            val started = now()
            while (true) {
                valid(currentPort()).takeIf { it != 0 }?.let {
                    return DiscoveryResolution(it, reason = ConnectDiscoveryResolutionReason.DISCOVERED_PORT)
                }
                terminalReasonOrNull()?.let { return DiscoveryResolution(0, reason = it) }
                val remaining = ATTEMPT_TIMEOUT_MS - (now() - started)
                if (remaining <= 0) break
                wait(minOf(POLL_INTERVAL_MS, remaining))
            }
        }
        // Final check before falling back so a port arriving right at timeout is never dropped
        // and a terminal access/config/unavailable state never triggers fallback probing.
        valid(currentPort()).takeIf { it != 0 }?.let {
            return DiscoveryResolution(it, reason = ConnectDiscoveryResolutionReason.DISCOVERED_PORT)
        }
        terminalReasonOrNull()?.let { return DiscoveryResolution(0, reason = it) }
        val fallback = fallbackCandidatesProvider()
            .filter { it in 1..65535 }
            .distinct()
        return DiscoveryResolution(
            primaryPort = fallback.firstOrNull() ?: 0,
            fallbackPorts = if (fallback.size > 1) fallback.drop(1) else emptyList(),
            reason = if (fallback.isNotEmpty()) {
                ConnectDiscoveryResolutionReason.LOOPBACK_FALLBACK
            } else {
                ConnectDiscoveryResolutionReason.TRANSIENT_TIMEOUT
            }
        )
    }
}
