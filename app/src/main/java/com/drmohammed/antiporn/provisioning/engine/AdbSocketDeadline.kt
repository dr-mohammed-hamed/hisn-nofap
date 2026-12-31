package com.drmohammed.antiporn.provisioning.engine

import kotlinx.coroutines.CancellationException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks a single absolute monotonic deadline across TCP connect, header read, TLS handshake,
 * and ADB handshake so slow byte-by-byte replies cannot extend timeouts indefinitely.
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
 * Uses an independent daemon watchdog thread to call [Socket.close] when [deadline] expires
 * or cancellation occurs, interrupting blocked `connect()`, `read()`, or TLS handshake calls.
 */
internal class OwnedSocketGuard(
    val socket: Socket,
    val deadline: AdbSocketDeadline,
    private val scheduler: ScheduledExecutorService = sharedWatchdogScheduler
) {
    private val closed = AtomicBoolean(false)
    private val handedOff = AtomicBoolean(false)
    @Volatile var timedOut: Boolean = false
        private set
    @Volatile var cancelled: Boolean = false
        private set
    @Volatile private var watchdogFuture: ScheduledFuture<*>? = null

    fun armWatchdog() {
        if (handedOff.get() || closed.get()) return
        val delayMs = deadline.remainingMs()
        if (delayMs <= 0L) {
            timedOut = true
            closeOnce()
            return
        }
        val future = scheduler.schedule({
            if (!handedOff.get()) {
                timedOut = true
                closeOnce()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
        watchdogFuture = future
        if (handedOff.get() || closed.get()) {
            future.cancel(false)
        }
    }

    fun cancelFromCoroutine() {
        if (handedOff.get()) return
        cancelled = true
        watchdogFuture?.cancel(false)
        watchdogFuture = null
        closeOnce()
    }

    /**
     * Atomically transfers socket ownership from the connect attempt to a healthy session.
     * Cancels the connect watchdog and clears `SO_TIMEOUT` so legitimate post-connect ADB
     * commands running longer than a probe timeout are never closed by the old watchdog.
     *
     * @throws CancellationException if cancellation won the race before handoff.
     * @throws SocketTimeoutException if the deadline watchdog already fired and closed the socket.
     */
    fun handoffToSession() {
        if (!handedOff.compareAndSet(false, true)) return
        watchdogFuture?.cancel(false)
        watchdogFuture = null
        if (cancelled) {
            closeOnce()
            throw CancellationException("ADB connection cancelled during handoff")
        }
        if (timedOut || closed.get() || socket.isClosed) {
            closeOnce()
            throw SocketTimeoutException("ADB connect deadline expired before session handoff")
        }
        try {
            socket.soTimeout = 0
        } catch (_: Exception) {
            closeOnce()
            throw SocketTimeoutException("ADB socket closed before session handoff")
        }
    }

    fun closeOnce() {
        watchdogFuture?.cancel(false)
        watchdogFuture = null
        if (!closed.compareAndSet(false, true)) return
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
