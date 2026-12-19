package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Discovers open Wireless ADB candidate ports on loopback (`127.0.0.1`) using
 * bounded-concurrency TCP socket probes without reading `/proc/net/tcp`.
 */
object AdbLoopbackPortProber {

    private const val TAG = "AntiPorn_PortProbe"
    private const val PREFS_NAME = "hisn_adb_port_probe"
    private const val KEY_LAST_CONNECT_PORT = "last_connect_port"
    private const val ADB_WIFI_ENABLED_SETTING = "adb_wifi_enabled"
    private const val MIN_BUDGET_FOR_LAST_PORT_ONLY_MS = 1_000L

    const val LOCALHOST = "127.0.0.1"
    const val EPHEMERAL_START = 32768
    const val EPHEMERAL_END = 65535
    const val MAX_CONCURRENCY = 16
    const val LAST_PORT_TIMEOUT_MS = 200L
    const val SCAN_CONNECT_TIMEOUT_MS = 100L
    const val DEFAULT_MAX_SCAN_DURATION_MS = 6_000L
    const val MIN_RESERVE_FOR_DPM_MS = 12_000L
    const val MAX_CANDIDATES_RETURNED = 32
    const val MAX_CONSECUTIVE_TIMEOUTS = 32

    private enum class ProbeOutcome {
        OPEN,
        CLOSED,
        TIMEOUT,
        EMFILE
    }

    /** Returns the last successfully connected Wireless ADB port, or `0` if unset or invalid. */
    fun getLastConnectPort(context: Context): Int {
        val appContext = context.applicationContext ?: context
        return runCatching {
            val port = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_CONNECT_PORT, 0)
            port.takeIf { it in 1..65535 } ?: 0
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed to read last connect port")
        }.getOrDefault(0)
    }

    /** Persists a valid Wireless ADB connect port for fast-path probing on future attempts. */
    fun saveLastConnectPort(context: Context, port: Int) {
        if (port !in 1..65535) return
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_LAST_CONNECT_PORT, port)
                .apply()
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed to persist last connect port")
        }
    }

    /** Clears the remembered Wireless ADB connect port. */
    fun clearLastConnectPort(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LAST_CONNECT_PORT)
                .apply()
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed to clear last connect port")
        }
    }

    /** Safely reads whether Android Wireless Debugging is currently enabled. */
    fun isWirelessAdbEnabled(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        val resolver = appContext.contentResolver ?: return false
        return runCatching {
            Settings.Global.getInt(resolver, ADB_WIFI_ENABLED_SETTING, 0) == 1
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed to read $ADB_WIFI_ENABLED_SETTING")
        }.getOrDefault(false)
    }

    @VisibleForTesting
    internal fun resolveProbeBudgetMs(
        remainingBudgetMs: Long,
        maxScanDurationMs: Long = DEFAULT_MAX_SCAN_DURATION_MS,
        reserveBudgetMs: Long = MIN_RESERVE_FOR_DPM_MS
    ): Long {
        if (maxScanDurationMs <= 0L) return 0L
        if (remainingBudgetMs == Long.MAX_VALUE) return maxScanDurationMs
        val availableAfterReserve = remainingBudgetMs - reserveBudgetMs.coerceAtLeast(0L)
        if (availableAfterReserve <= 0L) return 0L
        return minOf(maxScanDurationMs, availableAfterReserve)
    }

    /**
     * Probes loopback TCP ports for open Wireless ADB candidates.
     *
     * The remembered connect port is probed first so it is placed at index 0 when open.
     * All returned ports are distinct, exclude [excludedPorts], and are capped at
     * [MAX_CANDIDATES_RETURNED] so callers can attempt TLS handshake on each candidate
     * until `adbd` is confirmed.
     */
    suspend fun probeOpenCandidatePorts(
        context: Context,
        excludedPorts: Set<Int> = emptySet(),
        remainingBudgetMs: Long = Long.MAX_VALUE,
        maxScanDurationMs: Long = DEFAULT_MAX_SCAN_DURATION_MS,
        reserveBudgetMs: Long = MIN_RESERVE_FOR_DPM_MS,
        portOpener: suspend (port: Int, timeoutMs: Long) -> Boolean = { port, timeoutMs ->
            openLoopbackSocket(port, timeoutMs)
        },
        wirelessAdbEnabledChecker: (Context) -> Boolean = ::isWirelessAdbEnabled,
        lastPortProvider: (Context) -> Int = ::getLastConnectPort,
        clockMs: () -> Long = { SystemClock.elapsedRealtime() },
        portRange: IntRange = EPHEMERAL_START..EPHEMERAL_END,
        maxConcurrency: Int = MAX_CONCURRENCY
    ): List<Int> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        if (!wirelessAdbEnabledChecker(appContext)) {
            Timber.tag(TAG).d("Skipping loopback port probe because wireless ADB is disabled")
            return@withContext emptyList()
        }

        val normalizedExcluded = excludedPorts.filter { it in 1..65535 }.toSet()
        val lastPort = lastPortProvider(appContext)
            .takeIf { it in 1..65535 && it !in normalizedExcluded }
            ?: 0
        val effectiveBudgetMs = resolveProbeBudgetMs(remainingBudgetMs, maxScanDurationMs, reserveBudgetMs)
        val emfileHit = AtomicBoolean(false)

        if (effectiveBudgetMs <= 0L) {
            if (maxScanDurationMs > 0L && remainingBudgetMs > MIN_BUDGET_FOR_LAST_PORT_ONLY_MS && lastPort > 0) {
                val quickTimeout = minOf(LAST_PORT_TIMEOUT_MS, remainingBudgetMs)
                val outcome = withTimeoutOrNull(quickTimeout) {
                    invokePortOpener(lastPort, quickTimeout, portOpener, emfileHit)
                }
                if (outcome == ProbeOutcome.OPEN) {
                    return@withContext listOf(lastPort)
                }
            }
            Timber.tag(TAG).d("Skipping loopback port scan due to insufficient budget")
            return@withContext emptyList()
        }

        val startedAt = clockMs()
        val discovered = LinkedHashSet<Int>()
        val foundCount = AtomicInteger(0)
        val consecutiveTimeouts = AtomicInteger(0)
        val timeoutAbort = AtomicBoolean(false)

        if (lastPort > 0) {
            val lastTimeout = minOf(LAST_PORT_TIMEOUT_MS, effectiveBudgetMs)
            val outcome = withTimeoutOrNull(effectiveBudgetMs) {
                invokePortOpener(lastPort, lastTimeout, portOpener, emfileHit)
            }
            when (outcome) {
                ProbeOutcome.OPEN -> {
                    consecutiveTimeouts.set(0)
                    synchronized(discovered) {
                        discovered.add(lastPort)
                        foundCount.set(discovered.size)
                    }
                }
                ProbeOutcome.TIMEOUT -> {
                    if (consecutiveTimeouts.incrementAndGet() >= MAX_CONSECUTIVE_TIMEOUTS) {
                        timeoutAbort.set(true)
                    }
                }
                ProbeOutcome.EMFILE -> return@withContext emptyList()
                ProbeOutcome.CLOSED -> consecutiveTimeouts.set(0)
                null -> Unit
            }
        }

        val scanStart = portRange.first.coerceAtLeast(1)
        val scanEnd = portRange.last.coerceAtMost(65535)
        val remainingScanBudgetMs = effectiveBudgetMs - (clockMs() - startedAt)
        val hasScanWork = scanStart <= scanEnd && !emfileHit.get() && !timeoutAbort.get() && foundCount.get() < MAX_CANDIDATES_RETURNED

        if (hasScanWork && remainingScanBudgetMs > 0L) {
            val totalRangePorts = scanEnd.toLong() - scanStart.toLong() + 1L
            val workerCap = maxConcurrency.coerceIn(1, MAX_CONCURRENCY)
            val workerCount = minOf(workerCap.toLong(), totalRangePorts).toInt()
            val nextPort = AtomicInteger(scanStart)
            val probeDispatcher = Dispatchers.IO.limitedParallelism(workerCount)

            withTimeoutOrNull(remainingScanBudgetMs) {
                coroutineScope {
                    repeat(workerCount) {
                        launch(probeDispatcher) {
                            runScanWorker(
                                scanEnd = scanEnd,
                                lastPort = lastPort,
                                excludedPorts = normalizedExcluded,
                                startedAt = startedAt,
                                effectiveBudgetMs = effectiveBudgetMs,
                                nextPort = nextPort,
                                emfileHit = emfileHit,
                                consecutiveTimeouts = consecutiveTimeouts,
                                timeoutAbort = timeoutAbort,
                                foundCount = foundCount,
                                discovered = discovered,
                                portOpener = portOpener,
                                clockMs = clockMs
                            )
                        }
                    }
                }
            }
        }

        val results = synchronized(discovered) { discovered.toList() }
        Timber.tag(TAG).i("Loopback port probe completed with ${results.size} open candidate(s)")
        results
    }

    private suspend fun runScanWorker(
        scanEnd: Int,
        lastPort: Int,
        excludedPorts: Set<Int>,
        startedAt: Long,
        effectiveBudgetMs: Long,
        nextPort: AtomicInteger,
        emfileHit: AtomicBoolean,
        consecutiveTimeouts: AtomicInteger,
        timeoutAbort: AtomicBoolean,
        foundCount: AtomicInteger,
        discovered: LinkedHashSet<Int>,
        portOpener: suspend (port: Int, timeoutMs: Long) -> Boolean,
        clockMs: () -> Long
    ) {
        while (currentCoroutineContext().isActive) {
            if (emfileHit.get() || timeoutAbort.get() || foundCount.get() >= MAX_CANDIDATES_RETURNED) return
            if (clockMs() - startedAt >= effectiveBudgetMs) return
            val port = nextPort.getAndIncrement()
            if (port > scanEnd) return
            if (port == lastPort || port in excludedPorts) continue

            val remaining = effectiveBudgetMs - (clockMs() - startedAt)
            if (remaining <= 0L) return
            val timeoutMs = minOf(SCAN_CONNECT_TIMEOUT_MS, remaining)
            val outcome = invokePortOpener(port, timeoutMs, portOpener, emfileHit)

            when (outcome) {
                ProbeOutcome.OPEN -> {
                    consecutiveTimeouts.set(0)
                    synchronized(discovered) {
                        if (discovered.size < MAX_CANDIDATES_RETURNED) {
                            discovered.add(port)
                            foundCount.set(discovered.size)
                        }
                    }
                }
                ProbeOutcome.TIMEOUT -> {
                    if (consecutiveTimeouts.incrementAndGet() >= MAX_CONSECUTIVE_TIMEOUTS) {
                        if (timeoutAbort.compareAndSet(false, true)) {
                            Timber.tag(TAG).w("Hit %d consecutive loopback probe timeouts; stopping scan early", MAX_CONSECUTIVE_TIMEOUTS)
                        }
                        return
                    }
                }
                ProbeOutcome.EMFILE -> {
                    emfileHit.set(true)
                    return
                }
                ProbeOutcome.CLOSED -> consecutiveTimeouts.set(0)
            }
        }
    }

    private suspend fun invokePortOpener(
        port: Int,
        timeoutMs: Long,
        portOpener: suspend (port: Int, timeoutMs: Long) -> Boolean,
        emfileHit: AtomicBoolean
    ): ProbeOutcome {
        return try {
            if (portOpener(port, timeoutMs)) ProbeOutcome.OPEN else ProbeOutcome.CLOSED
        } catch (e: CancellationException) {
            throw e
        } catch (_: SocketTimeoutException) {
            ProbeOutcome.TIMEOUT
        } catch (e: IOException) {
            if (isEmfileError(e)) {
                if (emfileHit.compareAndSet(false, true)) {
                    Timber.tag(TAG).w(e, "File descriptor exhaustion while probing loopback port; stopping scan")
                }
                ProbeOutcome.EMFILE
            } else {
                ProbeOutcome.CLOSED
            }
        } catch (e: SecurityException) {
            if (emfileHit.compareAndSet(false, true)) {
                Timber.tag(TAG).w(e, "SecurityException probing loopback port; stopping scan")
            }
            ProbeOutcome.EMFILE
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unexpected error probing loopback port %d", port)
            ProbeOutcome.CLOSED
        }
    }

    private fun isEmfileError(error: IOException): Boolean {
        var current: Throwable? = error
        while (current != null) {
            val message = current.message?.lowercase(Locale.ROOT).orEmpty()
            if (message.contains("emfile") || message.contains("too many open files")) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun openLoopbackSocket(port: Int, timeoutMs: Long): Boolean {
        val safeTimeoutMs = timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(LOCALHOST, port), safeTimeoutMs)
            true
        } finally {
            runCatching { socket.close() }
        }
    }
}
