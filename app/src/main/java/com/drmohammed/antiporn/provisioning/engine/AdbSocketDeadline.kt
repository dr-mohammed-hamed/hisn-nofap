package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.CancellationException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks a single absolute monotonic deadline across TCP connect, header read, TLS handshake,
 * pairing, and ADB handshake so slow byte-by-byte replies cannot extend timeouts indefinitely.
 */
internal class AdbSocketDeadline(
    private val timeoutMs: Long,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    init {
        require(timeoutMs > 0L) { "AdbSocketDeadline timeoutMs must be > 0, was $timeoutMs" }
    }

    private val startMs: Long = nowMs()
    val deadlineMs: Long = if (Long.MAX_VALUE - startMs < timeoutMs) Long.MAX_VALUE else startMs + timeoutMs

    fun remainingMs(): Long = (deadlineMs - nowMs()).coerceAtLeast(0L)

    fun isExpired(): Boolean = remainingMs() <= 0L

    /**
     * Returns a strictly positive timeout suitable for [Socket.setSoTimeout] and [Socket.connect]
     * (never 0, which Java treats as infinite wait).
     */
    fun requireRemainingIntMs(stage: String): Int {
        val rem = remainingMs()
        if (rem <= 0L) {
            throw SocketTimeoutException("ADB deadline expired during $stage after ${timeoutMs}ms")
        }
        return rem.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }
}

/**
 * Owns a raw [Socket] from before TCP connect until atomic handoff to an active ADB session.
 *
 * Uses a single atomic [GuardState] machine so watchdog expiration, coroutine cancellation,
 * session handoff, and teardown are strictly mutually exclusive:
 * - A delayed watchdog that fires after [handoffToSession] won CANNOT close the healthy session.
 * - [handoffToSession] checks [AdbSocketDeadline.isExpired] before committing ownership and
 *   rejects handoff once the deadline has passed, even if the watchdog thread has not run yet.
 * - [closeSession] is owned solely by the handed-off session handle and closes the socket once
 *   to unblock any pending blocking reader immediately.
 */
internal class OwnedSocketGuard(
    val socket: Socket,
    val deadline: AdbSocketDeadline,
    private val scheduler: ScheduledExecutorService = sharedWatchdogScheduler
) {
    internal enum class GuardState {
        ACTIVE,
        HANDED_OFF,
        TIMED_OUT,
        CANCELLED,
        CLOSED
    }

    private val state = AtomicReference(GuardState.ACTIVE)
    private val socketClosed = AtomicBoolean(false)
    @Volatile private var watchdogFuture: ScheduledFuture<*>? = null

    val currentState: GuardState
        get() = state.get()

    val timedOut: Boolean
        get() = state.get() == GuardState.TIMED_OUT

    val cancelled: Boolean
        get() = state.get() == GuardState.CANCELLED

    val isHandedOff: Boolean
        get() = state.get() == GuardState.HANDED_OFF

    fun armWatchdog() {
        if (state.get() != GuardState.ACTIVE) return
        val delayMs = deadline.remainingMs()
        if (delayMs <= 0L) {
            onWatchdogExpired()
            return
        }
        val future = scheduler.schedule({
            onWatchdogExpired()
        }, delayMs, TimeUnit.MILLISECONDS)
        watchdogFuture = future
        if (state.get() != GuardState.ACTIVE) {
            future.cancel(false)
            watchdogFuture = null
        }
    }

    internal fun onWatchdogExpired() {
        if (state.compareAndSet(GuardState.ACTIVE, GuardState.TIMED_OUT)) {
            watchdogFuture = null
            closeSocketRaw()
        }
    }

    private fun cancelWatchdog() {
        watchdogFuture?.cancel(false)
        watchdogFuture = null
    }

    fun cancelFromCoroutine() {
        if (state.compareAndSet(GuardState.ACTIVE, GuardState.CANCELLED)) {
            cancelWatchdog()
            closeSocketRaw()
        }
    }

    /**
     * Atomically transfers socket ownership from the connect attempt to a healthy session.
     * Cancels the connect watchdog and clears `SO_TIMEOUT` so legitimate post-connect ADB
     * commands running longer than a probe timeout are never closed by the old watchdog.
     *
     * @throws CancellationException if cancellation won the race before handoff.
     * @throws SocketTimeoutException if the deadline expired or the socket closed before handoff.
     */
    fun handoffToSession() {
        if (deadline.isExpired()) {
            if (state.compareAndSet(GuardState.ACTIVE, GuardState.TIMED_OUT)) {
                cancelWatchdog()
                closeSocketRaw()
            }
            if (state.get() == GuardState.CANCELLED) {
                closeSocketRaw()
                throw CancellationException("ADB connection cancelled during handoff")
            }
            throw SocketTimeoutException("ADB connect deadline expired before session handoff")
        }
        if (!state.compareAndSet(GuardState.ACTIVE, GuardState.HANDED_OFF)) {
            when (state.get()) {
                GuardState.CANCELLED -> {
                    closeSocketRaw()
                    throw CancellationException("ADB connection cancelled during handoff")
                }
                GuardState.TIMED_OUT, GuardState.CLOSED -> {
                    closeSocketRaw()
                    throw SocketTimeoutException("ADB connect deadline expired before session handoff")
                }
                GuardState.HANDED_OFF -> {
                    if (socketClosed.get() || socket.isClosed) {
                        throw SocketTimeoutException("ADB socket closed before session handoff")
                    }
                    return
                }
                GuardState.ACTIVE -> throw SocketTimeoutException("ADB socket state conflict during handoff")
            }
        }
        cancelWatchdog()
        if (socketClosed.get() || socket.isClosed) {
            state.compareAndSet(GuardState.HANDED_OFF, GuardState.CLOSED)
            closeSocketRaw()
            throw SocketTimeoutException("ADB socket closed before session handoff")
        }
        try {
            socket.soTimeout = 0
        } catch (_: Exception) {
            state.compareAndSet(GuardState.HANDED_OFF, GuardState.CLOSED)
            closeSocketRaw()
            throw SocketTimeoutException("ADB socket closed before session handoff")
        }
    }

    /**
     * Closes the socket during a pre-handoff failure without disturbing a handed-off session
     * unless called via [closeSession].
     */
    fun closeOnce() {
        cancelWatchdog()
        val prev = state.getAndUpdate { current ->
            when (current) {
                GuardState.ACTIVE -> GuardState.CLOSED
                GuardState.HANDED_OFF,
                GuardState.TIMED_OUT,
                GuardState.CANCELLED,
                GuardState.CLOSED -> current
            }
        }
        if (prev != GuardState.HANDED_OFF) {
            closeSocketRaw()
        }
    }

    /**
     * Atomically arbitrates the terminal cause of a bounded socket operation (such as pairing or
     * handshake teardown) BEFORE closing the socket:
     * - If [deadline] has already expired while still [GuardState.ACTIVE], transitions
     *   `ACTIVE -> TIMED_OUT` even if the watchdog runnable has not fired yet.
     * - Otherwise transitions `ACTIVE` or `HANDED_OFF` -> `CLOSED`.
     * - Preserves an existing [GuardState.TIMED_OUT] or [GuardState.CANCELLED] cause.
     * Always disarms the watchdog and closes the raw socket before returning the winning state.
     */
    fun arbitrateCompletion(): GuardState {
        cancelWatchdog()
        val finalState = state.updateAndGet { current ->
            when (current) {
                GuardState.ACTIVE ->
                    if (deadline.isExpired()) GuardState.TIMED_OUT else GuardState.CLOSED
                GuardState.HANDED_OFF -> GuardState.CLOSED
                GuardState.TIMED_OUT,
                GuardState.CANCELLED,
                GuardState.CLOSED -> current
            }
        }
        closeSocketRaw()
        return finalState
    }

    /**
     * Unconditionally closes the owned socket regardless of current state (including after
     * [handoffToSession]), while preserving terminal [GuardState.TIMED_OUT] and
     * [GuardState.CANCELLED] causes so callers never lose timeout/cancellation attribution.
     */
    fun closeSession() {
        cancelWatchdog()
        state.getAndUpdate { current ->
            when (current) {
                GuardState.ACTIVE,
                GuardState.HANDED_OFF -> GuardState.CLOSED
                GuardState.TIMED_OUT,
                GuardState.CANCELLED,
                GuardState.CLOSED -> current
            }
        }
        closeSocketRaw()
    }

    private fun closeSocketRaw() {
        if (!socketClosed.compareAndSet(false, true)) return
        try {
            socket.close()
        } catch (_: Exception) {
            // Socket close is best-effort during timeout/cancellation teardown.
        }
    }

    companion object {
        private val sharedWatchdogScheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "Hisn-AdbSocketWatchdog").apply { isDaemon = true }
            }
        }
    }
}
