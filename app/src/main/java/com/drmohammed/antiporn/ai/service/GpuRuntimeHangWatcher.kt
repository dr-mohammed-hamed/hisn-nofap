package com.drmohammed.antiporn.ai.service

import android.os.SystemClock
import timber.log.Timber
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Monitors active GPU delegate inference/initialization calls using [SystemClock.uptimeMillis]
 * (excluding deep sleep) and triggers a one-shot hang recovery callback if a single GPU call
 * exceeds [hangThresholdMs].
 */
internal class GpuRuntimeHangWatcher(
    private val isActive: () -> Boolean,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    private val uptimeMsProvider: () -> Long = { SystemClock.uptimeMillis() },
    private val hangThresholdMs: Long = AiInferenceCoordinator.GPU_RUNTIME_HANG_THRESHOLD_MS,
    private val pollIntervalMs: Long = AiInferenceCoordinator.GPU_RUNTIME_WATCHDOG_POLL_MS,
    private val onHangDetected: (elapsedMs: Long) -> Unit
) {
    private val activeGpuInferenceStartedAtMs = AtomicLong(0L)
    private val runtimeHangReported = AtomicBoolean(false)

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!isActive()) return
            try {
                checkOnce()
            } catch (e: Exception) {
                safeLogE("GPU runtime watchdog check error", e)
            } finally {
                if (isActive() && !runtimeHangReported.get()) {
                    postDelayed(this, pollIntervalMs)
                }
            }
        }
    }

    fun reset() {
        activeGpuInferenceStartedAtMs.set(0L)
        runtimeHangReported.set(false)
    }

    fun start() {
        removeCallbacks(watchdogRunnable)
        postDelayed(watchdogRunnable, pollIntervalMs)
    }

    fun stop() {
        activeGpuInferenceStartedAtMs.set(0L)
        removeCallbacks(watchdogRunnable)
    }

    fun onInferenceAttemptStarted(delegateName: String) {
        if (delegateName.startsWith("GPU")) {
            activeGpuInferenceStartedAtMs.set(uptimeMsProvider())
        } else {
            activeGpuInferenceStartedAtMs.set(0L)
        }
    }

    fun onInferenceAttemptFinished() {
        activeGpuInferenceStartedAtMs.set(0L)
    }

    fun hasReportedHang(): Boolean = runtimeHangReported.get()

    internal fun checkOnce() {
        val startedAtMs = activeGpuInferenceStartedAtMs.get()
        if (startedAtMs <= 0L) return
        val nowMs = uptimeMsProvider()
        // Re-validate startedAtMs after reading nowMs so thread preemption after inference finishes
        // cannot trigger a false-positive hang downgrade.
        if (isGpuRuntimeHangDetected(startedAtMs, nowMs, hangThresholdMs) &&
            activeGpuInferenceStartedAtMs.get() == startedAtMs &&
            runtimeHangReported.compareAndSet(false, true)
        ) {
            val elapsedMs = (nowMs - startedAtMs).coerceAtLeast(0L)
            onHangDetected(elapsedMs)
        }
    }

    private fun safeLogE(msg: String, tr: Throwable) {
        try {
            Timber.tag(TAG).e(tr, msg)
        } catch (_: RuntimeException) {
        } catch (_: LinkageError) {
        }
    }

    companion object {
        private const val TAG = "GpuRuntimeHangWatcher"

        val watchdogIoExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AiWatchdogIO").apply { isDaemon = true }
        }

        internal fun isGpuRuntimeHangDetected(
            startedAtMs: Long,
            nowMs: Long,
            thresholdMs: Long = AiInferenceCoordinator.GPU_RUNTIME_HANG_THRESHOLD_MS
        ): Boolean {
            if (startedAtMs <= 0L) return false
            return (nowMs - startedAtMs) >= thresholdMs
        }
    }
}
