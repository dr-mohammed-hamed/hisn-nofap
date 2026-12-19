package com.drmohammed.antiporn.provisioning.engine

/** Result of connect-port discovery containing a primary port and ordered fallback candidates. */
internal data class DiscoveryResolution(
    val primaryPort: Int,
    val fallbackPorts: List<Int> = emptyList()
)

/** Resolves a connect port with two bounded mDNS discovery attempts and optional fallback probing. */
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
        startAttempt: Int = 1
    ): Int = resolveWithCandidates(
        explicitPort = explicitPort,
        currentPort = currentPort,
        refresh = refresh,
        now = now,
        wait = wait,
        onAttempt = onAttempt,
        startAttempt = startAttempt
    ).primaryPort

    suspend fun resolveWithCandidates(
        explicitPort: Int,
        currentPort: () -> Int,
        refresh: () -> Unit,
        now: () -> Long,
        wait: suspend (Long) -> Unit,
        onAttempt: (Int) -> Unit = {},
        startAttempt: Int = 1,
        fallbackCandidatesProvider: suspend () -> List<Int> = { emptyList() }
    ): DiscoveryResolution {
        fun valid(port: Int) = port.takeIf { it in 1..65535 } ?: 0
        valid(explicitPort).takeIf { it != 0 }?.let { return DiscoveryResolution(it) }
        valid(currentPort()).takeIf { it != 0 }?.let { return DiscoveryResolution(it) }
        for (attempt in startAttempt.coerceIn(1, 2)..2) {
            onAttempt(attempt)
            refresh()
            val started = now()
            while (true) {
                valid(currentPort()).takeIf { it != 0 }?.let { return DiscoveryResolution(it) }
                val remaining = ATTEMPT_TIMEOUT_MS - (now() - started)
                if (remaining <= 0) break
                wait(minOf(POLL_INTERVAL_MS, remaining))
            }
        }
        val fallback = fallbackCandidatesProvider()
            .filter { it in 1..65535 }
            .distinct()
        return DiscoveryResolution(
            primaryPort = fallback.firstOrNull() ?: 0,
            fallbackPorts = if (fallback.size > 1) fallback.drop(1) else emptyList()
        )
    }
}
