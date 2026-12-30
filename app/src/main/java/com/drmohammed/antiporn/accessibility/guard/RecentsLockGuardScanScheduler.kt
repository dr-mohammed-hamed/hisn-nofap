package com.drmohammed.antiporn.accessibility.guard

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

internal enum class GuardScanPriority(val rank: Int) {
    LOW(0),
    MEDIUM(1),
    HIGH(2)
}

/**
 * Priority-tiered, thread-safe scan scheduler with generation invalidation and a guaranteed
 * trailing dirty slot for coalesced launcher content-change scans.
 *
 * Invariants:
 *  - [GuardScanPriority.LOW] never preempts any pending or in-flight scan; instead it parks
 *    the latest request in the dirty slot so one trailing rescan runs once the active scan ends
 *    (unless suppressed after a blocking reaction or cleared by [invalidateAll]).
 *  - [GuardScanPriority.MEDIUM] never preempts a pending or in-flight verification scan.
 *  - [GuardScanPriority.HIGH] preempts any pending scan and bumps the generation counter.
 */
internal class RecentsLockGuardScanScheduler(
    private val clockMs: () -> Long = { defaultMonotonicNowMs() },
    private val lowDebounceMs: Long = DEFAULT_LOW_DEBOUNCE_MS,
    private val trailingContentDebounceMs: Long = DEFAULT_TRAILING_CONTENT_DEBOUNCE_MS
) {
    private val lock = Any()
    private val scanGeneration = AtomicLong(0L)
    private var pendingRunnable: Runnable? = null
    private var pendingPriority: GuardScanPriority? = null
    private var isPendingVerification: Boolean = false
    private var inFlightCount: Int = 0
    private var inFlightHighCount: Int = 0
    private var inFlightVerificationCount: Int = 0
    private var lastLowPriorityEnqueueMs: Long = 0L
    private var dirtyContentTask: ((expectedGen: Long, markSuppressTrailing: () -> Unit) -> Unit)? = null

    @Volatile private var workerThread: HandlerThread? = null
    @Volatile private var workerHandler: Handler? = null

    @VisibleForTesting internal var executorOverride: ((Runnable) -> Unit)? = null

    /**
     * Schedules [task] according to [priority]. Returns `true` if enqueued immediately on the
     * worker (or [executorOverride]), or `false` if parked in the dirty slot, skipped due to
     * debounce/verification priority, or posting failed.
     */
    fun schedule(
        priority: GuardScanPriority,
        delayMs: Long,
        isVerification: Boolean = false,
        allowPreemptVerification: Boolean = false,
        task: (expectedGen: Long, markSuppressTrailing: () -> Unit) -> Unit
    ): Boolean = scheduleInternal(
        priority = priority,
        delayMs = delayMs,
        isVerification = isVerification,
        allowPreemptVerification = allowPreemptVerification,
        bypassLowDebounce = false,
        requiredGen = null,
        task = task
    )

    private fun scheduleInternal(
        priority: GuardScanPriority,
        delayMs: Long,
        isVerification: Boolean,
        allowPreemptVerification: Boolean,
        bypassLowDebounce: Boolean,
        requiredGen: Long?,
        task: (expectedGen: Long, markSuppressTrailing: () -> Unit) -> Unit
    ): Boolean {
        val now = clockMs()
        lateinit var runnable: Runnable
        var prevLowEnqueueMs: Long? = null
        val accepted = synchronized(lock) {
            if (requiredGen != null && scanGeneration.get() != requiredGen) {
                return@synchronized false
            }
            if (priority == GuardScanPriority.LOW) {
                if (pendingRunnable != null || inFlightCount > 0) {
                    dirtyContentTask = task
                    return@synchronized false
                }
                if (!bypassLowDebounce &&
                    lastLowPriorityEnqueueMs > 0L &&
                    (now - lastLowPriorityEnqueueMs) in 0L until lowDebounceMs
                ) {
                    return@synchronized false
                }
                prevLowEnqueueMs = lastLowPriorityEnqueueMs
                lastLowPriorityEnqueueMs = now
            } else if (!isVerification && !allowPreemptVerification &&
                (isPendingVerification || inFlightVerificationCount > 0)
            ) {
                return@synchronized false
            } else if (priority == GuardScanPriority.MEDIUM &&
                (pendingPriority == GuardScanPriority.HIGH || inFlightHighCount > 0)
            ) {
                return@synchronized false
            }

            val gen = invalidatePendingLocked()
            runnable = createWorkerRunnable(gen, priority, isVerification, task)
            pendingRunnable = runnable
            pendingPriority = priority
            isPendingVerification = isVerification
            true
        }
        if (!accepted) return false
        val posted = postRunnable(runnable, delayMs)
        if (!posted && prevLowEnqueueMs != null) {
            synchronized(lock) {
                if (lastLowPriorityEnqueueMs == now) {
                    lastLowPriorityEnqueueMs = prevLowEnqueueMs ?: 0L
                }
            }
        }
        return posted
    }

    private fun createWorkerRunnable(
        expectedGen: Long,
        priority: GuardScanPriority,
        isVerification: Boolean,
        task: (expectedGen: Long, markSuppressTrailing: () -> Unit) -> Unit
    ): Runnable {
        lateinit var runnable: Runnable
        runnable = Runnable {
            val active = synchronized(lock) {
                if (pendingRunnable === runnable) {
                    pendingRunnable = null
                    pendingPriority = null
                    isPendingVerification = false
                }
                if (scanGeneration.get() != expectedGen) {
                    return@synchronized false
                }
                inFlightCount++
                if (priority == GuardScanPriority.HIGH) inFlightHighCount++
                if (isVerification) inFlightVerificationCount++
                true
            }
            if (!active) return@Runnable
            var suppressTrailing = false
            try {
                task(expectedGen) { suppressTrailing = true }
            } catch (t: Throwable) {
                Timber.tag(TAG).e(t, "Unhandled failure in Recents guard worker")
            } finally {
                val (trailingToRun, trailingGen) = synchronized(lock) {
                    inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
                    if (priority == GuardScanPriority.HIGH) {
                        inFlightHighCount = (inFlightHighCount - 1).coerceAtLeast(0)
                    }
                    if (isVerification) {
                        inFlightVerificationCount = (inFlightVerificationCount - 1).coerceAtLeast(0)
                    }
                    if (suppressTrailing) {
                        dirtyContentTask = null
                        null to -1L
                    } else if (dirtyContentTask != null && pendingRunnable == null && inFlightCount == 0) {
                        dirtyContentTask.also { dirtyContentTask = null } to scanGeneration.get()
                    } else {
                        null to -1L
                    }
                }
                if (trailingToRun != null) {
                    val waitMs = if (lastLowPriorityEnqueueMs > 0L) {
                        val elapsed = (clockMs() - lastLowPriorityEnqueueMs).coerceAtLeast(0L)
                        (lowDebounceMs - elapsed).coerceAtLeast(trailingContentDebounceMs)
                    } else trailingContentDebounceMs
                    scheduleInternal(
                        priority = GuardScanPriority.LOW,
                        delayMs = waitMs,
                        isVerification = false,
                        allowPreemptVerification = false,
                        bypassLowDebounce = true,
                        requiredGen = trailingGen,
                        task = trailingToRun
                    )
                }
            }
        }
        return runnable
    }

    private fun postRunnable(runnable: Runnable, delayMs: Long): Boolean {
        executorOverride?.let { exec ->
            return try {
                exec.invoke(runnable)
                true
            } catch (t: Throwable) {
                clearPendingIfSame(runnable)
                throw t
            }
        }
        val handler = getOrCreateWorkerHandler() ?: run {
            clearPendingIfSame(runnable)
            return false
        }
        val posted = runCatching {
            if (delayMs > 0L) handler.postDelayed(runnable, delayMs) else handler.post(runnable)
        }.onFailure { e -> Timber.tag(TAG).d(e, "Failed scheduling Recents guard worker scan") }
            .getOrDefault(false)
        if (!posted) clearPendingIfSame(runnable)
        return posted
    }

    private fun clearPendingIfSame(runnable: Runnable) {
        synchronized(lock) {
            if (pendingRunnable === runnable) {
                pendingRunnable = null
                pendingPriority = null
                isPendingVerification = false
            }
        }
    }

    fun invalidateAll(resetLowDebounce: Boolean = false): Long = synchronized(lock) {
        dirtyContentTask = null
        if (resetLowDebounce) lastLowPriorityEnqueueMs = 0L
        invalidatePendingLocked()
    }

    private fun invalidatePendingLocked(): Long {
        val gen = scanGeneration.incrementAndGet()
        val runnable = pendingRunnable ?: return gen
        pendingRunnable = null
        pendingPriority = null
        isPendingVerification = false
        runCatching { workerHandler?.removeCallbacks(runnable) }
            .onFailure { Timber.tag(TAG).d(it, "Failed removing pending Recents guard scan callback") }
        return gen
    }

    fun shutdown() {
        val threadToQuit = synchronized(lock) {
            dirtyContentTask = null
            lastLowPriorityEnqueueMs = 0L
            invalidatePendingLocked()
            workerHandler = null
            workerThread.also { workerThread = null }
        }
        runCatching { threadToQuit?.quitSafely() }
            .onFailure { Timber.tag(TAG).d(it, "Failed quitting Recents guard worker thread") }
    }

    private fun getOrCreateWorkerHandler(): Handler? {
        workerHandler?.let { return it }
        synchronized(lock) {
            workerHandler?.let { return it }
            var startedThread: HandlerThread? = null
            return try {
                val ht = HandlerThread("HisnRecentsGuardWorker", Process.THREAD_PRIORITY_BACKGROUND)
                ht.start()
                startedThread = ht
                val looper = ht.looper ?: throw IllegalStateException("HandlerThread looper was null")
                Handler(looper).also {
                    workerThread = ht
                    workerHandler = it
                }
            } catch (t: Throwable) {
                runCatching { startedThread?.quitSafely() }
                Timber.tag(TAG).e(t, "Failed creating Recents guard worker HandlerThread")
                null
            }
        }
    }

    fun currentGeneration(): Long = scanGeneration.get()
    fun hasPendingScan(): Boolean = synchronized(lock) { pendingRunnable != null }
    @VisibleForTesting internal fun hasDirtyContentScan(): Boolean = synchronized(lock) { dirtyContentTask != null }
    @VisibleForTesting internal fun pendingPriority(): GuardScanPriority? = synchronized(lock) { pendingPriority }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(lock) {
            dirtyContentTask = null
            lastLowPriorityEnqueueMs = 0L
            inFlightCount = 0
            inFlightHighCount = 0
            inFlightVerificationCount = 0
            invalidatePendingLocked()
        }
        executorOverride = null
    }

    companion object {
        private const val TAG = "AntiPorn_RecentsSched"
        const val DEFAULT_LOW_DEBOUNCE_MS = 300L
        const val DEFAULT_TRAILING_CONTENT_DEBOUNCE_MS = 180L

        private val nanoFallbackOriginMs: Long by lazy { (System.nanoTime() / 1_000_000L) - 1L }

        internal fun defaultMonotonicNowMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            ((System.nanoTime() / 1_000_000L) - nanoFallbackOriginMs).coerceAtLeast(1L)
        }
    }
}
