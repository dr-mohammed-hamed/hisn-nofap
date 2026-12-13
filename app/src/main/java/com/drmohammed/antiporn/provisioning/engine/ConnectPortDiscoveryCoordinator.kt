package com.drmohammed.antiporn.provisioning.engine

/** Resolves a connect port with two bounded discovery attempts. */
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
    ): Int {
        fun valid(port: Int) = port.takeIf { it in 1..65535 } ?: 0
        valid(explicitPort).takeIf { it != 0 }?.let { return it }
        valid(currentPort()).takeIf { it != 0 }?.let { return it }
        for (attempt in startAttempt.coerceIn(1, 2)..2) {
            onAttempt(attempt)
            refresh()
            val started = now()
            while (true) {
                valid(currentPort()).takeIf { it != 0 }?.let { return it }
                val remaining = ATTEMPT_TIMEOUT_MS - (now() - started)
                if (remaining <= 0) break
                wait(minOf(POLL_INTERVAL_MS, remaining))
            }
        }
        return 0
    }
}
