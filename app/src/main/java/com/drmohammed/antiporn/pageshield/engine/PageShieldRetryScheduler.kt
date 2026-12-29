package com.drmohammed.antiporn.pageshield.engine

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manages delayed asynchronous retry evaluations for [PageShieldAccessibilityHook]
 * so per-package retries cancel cleanly on foreground changes or service disconnect.
 */
internal class PageShieldRetryScheduler(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val pendingJobs = ConcurrentHashMap<String, Job>()

    fun schedule(
        packageName: String,
        delayMs: Long = DEFAULT_RETRY_DELAY_MS,
        block: () -> Unit
    ) {
        val key = packageName.lowercase()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(delayMs)
                if (!isActive) return@launch
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error in delayed PageShield evaluation for %s", packageName)
            }
        }
        job.invokeOnCompletion {
            pendingJobs.remove(key, job)
        }
        pendingJobs.put(key, job)?.cancel()
        job.start()
    }

    fun cancelForPackage(packageName: String) {
        pendingJobs.remove(packageName.lowercase())?.cancel()
    }

    fun cancelOtherPackages(activePackage: String, keepActive: Boolean) {
        val activeKey = activePackage.lowercase()
        for ((pkg, job) in pendingJobs) {
            if ((pkg != activeKey || !keepActive) && pendingJobs.remove(pkg, job)) {
                job.cancel()
            }
        }
    }

    fun cancelAll() {
        for ((pkg, job) in pendingJobs) {
            if (pendingJobs.remove(pkg, job)) {
                job.cancel()
            }
        }
    }

    fun shutdown() {
        cancelAll()
        scope.cancel()
    }

    companion object {
        private const val TAG = "AntiPorn_PageShieldRetry"
        const val DEFAULT_RETRY_DELAY_MS = 150L
    }
}
