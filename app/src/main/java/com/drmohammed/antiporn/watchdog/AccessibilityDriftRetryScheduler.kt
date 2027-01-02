package com.drmohammed.antiporn.watchdog

import android.os.Handler
import timber.log.Timber

/**
 * Coalesces delayed retry evaluations for [AccessibilityDriftWatcher] on either the
 * observer [Handler] or an injected test scheduler, guarding against re-entrant
 * synchronous recursion and thrown scheduler exceptions.
 */
internal class AccessibilityDriftRetryScheduler(
    private val customScheduler: ((delayMs: Long, action: () -> Unit) -> Unit)?
) {
    private val retryLock = Any()
    private var observerHandler: Handler? = null
    private var pendingRetryRunnable: Runnable? = null
    private var pendingRetryDueMs: Long = Long.MAX_VALUE
    private var postBackoffRetryScheduled: Boolean = false
    private val inSyncRetry = ThreadLocal.withInitial { false }

    fun setHandler(handler: Handler?) {
        synchronized(retryLock) {
            observerHandler = handler
        }
    }

    fun isPostBackoffRetryScheduled(): Boolean = synchronized(retryLock) { postBackoffRetryScheduled }

    fun setPostBackoffRetryScheduled(value: Boolean) {
        synchronized(retryLock) {
            postBackoffRetryScheduled = value
        }
    }

    fun cancelPendingRetry() {
        synchronized(retryLock) {
            val pending = pendingRetryRunnable
            if (pending != null) {
                observerHandler?.removeCallbacks(pending)
                pendingRetryRunnable = null
                pendingRetryDueMs = Long.MAX_VALUE
            }
            postBackoffRetryScheduled = false
        }
    }

    fun scheduleCoalescedRetry(
        delayMs: Long,
        nowMs: Long,
        retryAction: () -> Unit
    ): Boolean {
        val safeDelayMs = delayMs.coerceAtLeast(1L)
        val dueMs = AccessibilityDriftBackoffTracker.saturatingAdd(nowMs, safeDelayMs)
        lateinit var runnable: Runnable
        runnable = Runnable {
            val shouldRun = synchronized(retryLock) {
                if (pendingRetryRunnable !== runnable) {
                    false
                } else {
                    pendingRetryRunnable = null
                    pendingRetryDueMs = Long.MAX_VALUE
                    true
                }
            }
            if (!shouldRun) return@Runnable
            retryAction()
        }

        val handler = synchronized(retryLock) {
            val currentPending = pendingRetryRunnable
            if (currentPending != null && pendingRetryDueMs <= dueMs) {
                return false
            }
            val currentHandler = observerHandler
            if (customScheduler == null && currentHandler == null) {
                Timber.tag(TAG).w("No observer handler available to schedule accessibility drift retry (delayMs=$safeDelayMs)")
                return false
            }
            if (currentPending != null) {
                currentHandler?.removeCallbacks(currentPending)
            }
            pendingRetryRunnable = runnable
            pendingRetryDueMs = dueMs
            currentHandler
        }

        if (customScheduler != null) {
            if (inSyncRetry.get() == true) {
                clearIfCurrent(runnable)
                Timber.tag(TAG).w("Skipped re-entrant synchronous accessibility drift retry (delayMs=$safeDelayMs)")
                return false
            }
            return try {
                inSyncRetry.set(true)
                customScheduler.invoke(safeDelayMs) { runnable.run() }
                true
            } catch (e: Exception) {
                clearIfCurrent(runnable)
                Timber.tag(TAG).e(e, "Custom retry scheduler threw while scheduling accessibility drift retry")
                false
            } finally {
                inSyncRetry.set(false)
            }
        }
        if (handler != null && handler.postDelayed(runnable, safeDelayMs)) {
            return true
        }
        clearIfCurrent(runnable)
        Timber.tag(TAG).w("Failed posting accessibility drift retry (delayMs=$safeDelayMs)")
        return false
    }

    private fun clearIfCurrent(runnable: Runnable) {
        synchronized(retryLock) {
            if (pendingRetryRunnable === runnable) {
                pendingRetryRunnable = null
                pendingRetryDueMs = Long.MAX_VALUE
            }
        }
    }

    private companion object {
        const val TAG = "AntiPorn_A11yDriftWatch"
    }
}
