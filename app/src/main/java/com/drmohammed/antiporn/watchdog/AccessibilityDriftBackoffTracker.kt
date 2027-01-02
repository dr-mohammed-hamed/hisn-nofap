package com.drmohammed.antiporn.watchdog

/**
 * Tracks rate limiting, consecutive failure backoff, and Huawei/OEM unbound-heal backoff
 * state for [AccessibilityDriftWatcher]. Caller must synchronize access under `healLock`.
 */
internal class AccessibilityDriftBackoffTracker {

    var lastHealGeneration: Long = -1L
        private set
    var hasAttempted: Boolean = false
        private set
    var lastAttemptMs: Long = -1L
        private set
    var isInBackoff: Boolean = false
        private set
    var backoffUntilMs: Long = -1L
        private set
    var consecutiveBackoffCycles: Int = 0
        private set

    private val failureTimestamps = ArrayDeque<Long>()
    private var lastHealSucceededAtMs: Long = -1L
    private val unverifiedHealTimestamps = ArrayDeque<Long>()

    val recentFailureCount: Int
        get() = failureTimestamps.size

    fun reset(generation: Long) {
        lastHealGeneration = generation
        hasAttempted = false
        lastAttemptMs = -1L
        isInBackoff = false
        backoffUntilMs = -1L
        consecutiveBackoffCycles = 0
        failureTimestamps.clear()
        lastHealSucceededAtMs = -1L
        unverifiedHealTimestamps.clear()
    }

    /**
     * Checks whether previous silent heals actually bound the service.
     * Must be invoked after [RATE_LIMIT_MS] has elapsed so duplicate sub-1.5s `onChange`
     * bursts from a single strip are never double-counted.
     * Returns `true` when [MAX_UNVERIFIED_HEALS] unbound heals occur inside [UNVERIFIED_HEAL_WINDOW_MS]
     * and the tracker has entered [UNVERIFIED_HEAL_BACKOFF_MS] backoff.
     */
    fun checkUnboundProgress(
        now: Long,
        isServiceConnected: Boolean,
        lastConnectedAtMs: Long = -1L
    ): Boolean {
        val lastSucceeded = lastHealSucceededAtMs
        if (isServiceConnected || (lastSucceeded >= 0L && lastConnectedAtMs >= lastSucceeded)) {
            lastHealSucceededAtMs = -1L
            unverifiedHealTimestamps.clear()
            return false
        }
        if (lastSucceeded >= 0L && (now - lastSucceeded) >= RATE_LIMIT_MS) {
            while (unverifiedHealTimestamps.isNotEmpty() &&
                (now - unverifiedHealTimestamps.first()) > UNVERIFIED_HEAL_WINDOW_MS
            ) {
                unverifiedHealTimestamps.removeFirst()
            }
            unverifiedHealTimestamps.addLast(lastSucceeded)
            lastHealSucceededAtMs = -1L
            if (unverifiedHealTimestamps.size >= MAX_UNVERIFIED_HEALS) {
                backoffUntilMs = saturatingAdd(now, UNVERIFIED_HEAL_BACKOFF_MS)
                isInBackoff = true
                consecutiveBackoffCycles = MAX_AUTO_BACKOFF_CYCLES
                unverifiedHealTimestamps.clear()
                return true
            }
        }
        return false
    }

    fun shouldUseRebindToggle(isServiceConnected: Boolean): Boolean =
        unverifiedHealTimestamps.size == 1 && !isServiceConnected

    fun markBackoffCycleScheduled() {
        consecutiveBackoffCycles++
    }

    fun clearExpiredBackoff() {
        isInBackoff = false
        backoffUntilMs = -1L
    }

    fun markAttempt(now: Long) {
        hasAttempted = true
        lastAttemptMs = now
    }

    fun onHealSuccess(now: Long, isServiceConnected: Boolean) {
        failureTimestamps.clear()
        isInBackoff = false
        backoffUntilMs = -1L
        consecutiveBackoffCycles = 0
        lastHealSucceededAtMs = if (isServiceConnected) -1L else now
    }

    /**
     * Records a failed heal attempt. Returns `true` if the failure threshold triggered backoff.
     */
    fun onHealFailure(now: Long): Boolean {
        while (failureTimestamps.isNotEmpty() && (now - failureTimestamps.first()) > FAILURE_WINDOW_MS) {
            failureTimestamps.removeFirst()
        }
        failureTimestamps.addLast(now)
        if (failureTimestamps.size >= MAX_CONSECUTIVE_FAILURES) {
            backoffUntilMs = saturatingAdd(now, BACKOFF_DURATION_MS)
            isInBackoff = true
            failureTimestamps.clear()
            return true
        }
        return false
    }

    companion object {
        internal const val RATE_LIMIT_MS = 1_500L
        internal const val FAILURE_WINDOW_MS = 30_000L
        internal const val MAX_CONSECUTIVE_FAILURES = 3
        internal const val BACKOFF_DURATION_MS = 60_000L
        internal const val MAX_AUTO_BACKOFF_CYCLES = 1
        internal const val UNVERIFIED_HEAL_WINDOW_MS = 10L * 60_000L
        internal const val MAX_UNVERIFIED_HEALS = 3
        internal const val UNVERIFIED_HEAL_BACKOFF_MS = 15L * 60_000L

        internal fun saturatingAdd(baseMs: Long, deltaMs: Long): Long =
            if (deltaMs > 0L && baseMs > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else baseMs + deltaMs
    }
}
