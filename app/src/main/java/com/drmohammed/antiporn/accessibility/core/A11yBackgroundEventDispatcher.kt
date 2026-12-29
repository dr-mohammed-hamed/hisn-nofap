package com.drmohammed.antiporn.accessibility.core

import android.os.Process
import android.os.SystemClock
import com.drmohammed.antiporn.banking.BankingAppRegistry
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable primitive snapshot extracted on the Accessibility main thread so neither
 * [android.view.accessibility.AccessibilityEvent] nor [android.view.accessibility.AccessibilityNodeInfo]
 * ever crosses thread boundaries.
 */
data class A11yEventSnapshot(
    val packageName: String,
    val className: String?,
    val eventType: Int,
    val windowId: Int,
    val isPassword: Boolean,
    val epoch: Long,
    val runWordShield: Boolean = true,
    val runHiddenBrowser: Boolean = true,
    val runUnmanagedBrowserGuard: Boolean = true,
    val runPageShield: Boolean = false,
    val runTelegramLink: Boolean = false
)

/**
 * Single-worker background dispatcher for heavy Accessibility tree inspections and
 * `TYPE_WINDOW_CONTENT_CHANGED` (`0x800`) storm coalescing.
 *
 * Guarantees:
 * - Bounded per-package/epoch coalescing (~280ms) so 60Hz content storms collapse to <= 4 scans/sec.
 * - Monotonic [foregroundEpoch] invalidation on every window-state change, banking switch, or unbind.
 * - Zero stale-epoch reactions: validity (`epoch`, foreground package, non-banking, active service)
 *   is verified before AND during background evaluation.
 */
class A11yBackgroundEventDispatcher internal constructor(
    private val isActiveProvider: () -> Boolean,
    private val currentForegroundProvider: () -> String?,
    private val isContentPackageVisibleProvider: ((String) -> Boolean)? = null,
    private val isBankingPackage: (String) -> Boolean = { BankingAppRegistry.isAllowed(it) },
    private val clockMs: () -> Long = { defaultElapsedRealtime() },
    private val coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
    private val executor: ScheduledExecutorService = createDefaultExecutor(),
    private val ownsExecutor: Boolean = true,
    private val onInspectForeground: (A11yEventSnapshot, shouldAbort: () -> Boolean) -> Unit,
    private val onInspectContent: (A11yEventSnapshot, shouldAbort: () -> Boolean) -> Unit
) {

    private val foregroundEpoch = AtomicLong(0L)
    private val isShutdown = AtomicBoolean(false)
    private val stateLock = Any()

    private var pendingContentSnapshot: A11yEventSnapshot? = null
    private var pendingContentFuture: ScheduledFuture<*>? = null
    private var pendingForegroundFuture: Future<*>? = null
    private val pendingEpochFutures = mutableListOf<ScheduledFuture<*>>()
    private var lastSyncGateAtMs: Long = UNSET_TIME_MS

    fun currentEpoch(): Long = foregroundEpoch.get()

    fun bumpEpoch(): Long = foregroundEpoch.incrementAndGet()

    /**
     * Increments [foregroundEpoch] and cancels all queued foreground/content tasks immediately.
     */
    fun bumpEpochAndCancel(): Long {
        val nextEpoch = foregroundEpoch.incrementAndGet()
        cancelPending()
        return nextEpoch
    }

    fun cancelPending() {
        synchronized(stateLock) {
            pendingContentSnapshot = null
            pendingContentFuture?.cancel(false)
            pendingContentFuture = null
            pendingForegroundFuture?.cancel(false)
            pendingForegroundFuture = null
            pendingEpochFutures.forEach { it.cancel(false) }
            pendingEpochFutures.clear()
            lastSyncGateAtMs = UNSET_TIME_MS
        }
    }

    fun shutdown() {
        if (!isShutdown.compareAndSet(false, true)) return
        foregroundEpoch.incrementAndGet()
        cancelPending()
        if (ownsExecutor) {
            try {
                executor.shutdownNow()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Ignored error shutting down A11yBackgroundEventDispatcher executor")
            }
        }
    }

    /**
     * Queues an off-main-thread foreground inspection for [snapshot] (`TYPE_WINDOW_STATE_CHANGED`).
     * Returns `false` if the snapshot is already stale, banking-exempt, or the dispatcher is shut down.
     */
    fun enqueueForegroundInspection(snapshot: A11yEventSnapshot): Boolean {
        if (!isSnapshotStillValid(snapshot)) return false
        synchronized(stateLock) {
            if (!isSnapshotStillValid(snapshot)) return false
            pendingForegroundFuture?.cancel(false)
            pendingForegroundFuture = null
            val future = try {
                executor.submit { executeForegroundInspection(snapshot) }
            } catch (e: RejectedExecutionException) {
                Timber.tag(TAG).d(e, "Foreground inspection rejected during shutdown")
                return false
            }
            pendingForegroundFuture = future
        }
        return true
    }

    /**
     * Coalesces `TYPE_WINDOW_CONTENT_CHANGED` (`0x800`) bursts per `(packageName, epoch)` into a
     * single trailing background evaluation after [coalesceWindowMs].
     *
     * @return `true` at most once per [coalesceWindowMs] window when callers may execute a fast
     * synchronous non-storm check (such as PageShield), `false` when coalesced or rejected.
     */
    fun onContentChanged(snapshot: A11yEventSnapshot): Boolean {
        if (!isSnapshotStillValid(snapshot)) return false
        var allowLeadingSyncCheck = false
        synchronized(stateLock) {
            if (!isSnapshotStillValid(snapshot)) return false
            val existingSnapshot = pendingContentSnapshot
            val existingFuture = pendingContentFuture
            val canCoalesceIntoExisting = existingSnapshot != null &&
                existingSnapshot.epoch == snapshot.epoch &&
                existingSnapshot.packageName == snapshot.packageName &&
                existingFuture != null &&
                !existingFuture.isDone

            if (canCoalesceIntoExisting) {
                pendingContentSnapshot = snapshot
                return false
            }

            existingFuture?.cancel(false)
            pendingContentFuture = null
            pendingContentSnapshot = snapshot

            val now = clockMs()
            if (lastSyncGateAtMs == UNSET_TIME_MS || (now - lastSyncGateAtMs) >= coalesceWindowMs) {
                lastSyncGateAtMs = now
                allowLeadingSyncCheck = true
            }

            val scheduled = try {
                executor.schedule(
                    { flushCoalescedContent(snapshot.epoch, snapshot.packageName) },
                    coalesceWindowMs,
                    TimeUnit.MILLISECONDS
                )
            } catch (e: RejectedExecutionException) {
                Timber.tag(TAG).d(e, "Content inspection rejected during shutdown")
                pendingContentSnapshot = null
                return false
            }
            pendingContentFuture = scheduled
        }
        return allowLeadingSyncCheck
    }

    /**
     * Schedules a one-shot delayed background task on the dispatcher's worker thread,
     * automatically aborted if [foregroundEpoch] changes or the dispatcher is shut down.
     */
    fun scheduleEpochTask(
        delayMs: Long,
        expectedEpoch: Long = foregroundEpoch.get(),
        task: (shouldAbort: () -> Boolean) -> Unit
    ): Boolean {
        if (isShutdown.get() || expectedEpoch != foregroundEpoch.get() || !isActiveProvider()) {
            return false
        }
        return try {
            val future = executor.schedule(
                {
                    if (isShutdown.get() || expectedEpoch != foregroundEpoch.get() || !isActiveProvider()) {
                        return@schedule
                    }
                    try {
                        task {
                            isShutdown.get() ||
                                expectedEpoch != foregroundEpoch.get() ||
                                !isActiveProvider()
                        }
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Scheduled epoch task failed")
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS
            )
            synchronized(stateLock) {
                if (isShutdown.get() || expectedEpoch != foregroundEpoch.get()) {
                    future.cancel(false)
                    return false
                }
                pendingEpochFutures.removeAll { it.isDone || it.isCancelled }
                pendingEpochFutures.add(future)
            }
            true
        } catch (e: RejectedExecutionException) {
            Timber.tag(TAG).d(e, "Scheduled epoch task rejected during shutdown")
            false
        }
    }

    internal fun isSnapshotStillValid(snapshot: A11yEventSnapshot): Boolean {
        if (isShutdown.get() || snapshot.isPassword) return false
        if (snapshot.epoch != foregroundEpoch.get()) return false
        if (!isActiveProvider()) return false
        val isVisible = if (snapshot.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            isContentPackageVisibleProvider != null
        ) {
            isContentPackageVisibleProvider.invoke(snapshot.packageName)
        } else {
            currentForegroundProvider() == snapshot.packageName
        }
        if (!isVisible) return false
        if (isBankingPackage(snapshot.packageName)) return false
        return true
    }

    private fun executeForegroundInspection(snapshot: A11yEventSnapshot) {
        synchronized(stateLock) {
            if (pendingForegroundFuture?.isDone == true) {
                pendingForegroundFuture = null
            }
        }
        if (!isSnapshotStillValid(snapshot)) return
        try {
            onInspectForeground(snapshot) { !isSnapshotStillValid(snapshot) }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Foreground background inspection failed for pkg=%s", snapshot.packageName)
        }
    }

    private fun flushCoalescedContent(expectedEpoch: Long, expectedPackage: String) {
        val snapshotToRun = synchronized(stateLock) {
            val current = pendingContentSnapshot
            if (current == null || current.epoch != expectedEpoch || current.packageName != expectedPackage) {
                return
            }
            pendingContentSnapshot = null
            pendingContentFuture = null
            current
        }
        if (!isSnapshotStillValid(snapshotToRun)) return
        try {
            onInspectContent(snapshotToRun) { !isSnapshotStillValid(snapshotToRun) }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Coalesced content inspection failed for pkg=%s", snapshotToRun.packageName)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_A11yBgDisp"
        internal const val DEFAULT_COALESCE_WINDOW_MS = 280L
        private const val UNSET_TIME_MS = Long.MIN_VALUE / 4
        private val clockFallbackLogged = AtomicBoolean(false)

        private fun createDefaultExecutor(): ScheduledExecutorService {
            return Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread({
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    } catch (_: Throwable) {
                        // JVM unit tests do not load Android's Process native library.
                    }
                    runnable.run()
                }, "HisnA11yBgWorker").apply {
                    isDaemon = true
                }
            }
        }

        private fun defaultElapsedRealtime(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (e: Throwable) {
            if (clockFallbackLogged.compareAndSet(false, true)) {
                Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
            }
            System.nanoTime() / 1_000_000L
        }
    }
}
