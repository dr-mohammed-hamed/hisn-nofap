package com.drmohammed.antiporn.accessibility.filter

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import timber.log.Timber
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monotonic TTL cache for enabled input method (IME) packages.
 * Refreshes asynchronously when queried from the main thread so Accessibility callbacks
 * never block on `InputMethodManager` Binder IPC.
 */
internal class ImePackageCache(
    private val appContext: Context,
    private val clockMs: () -> Long = { safeElapsedRealtime() },
    private val isMainThread: () -> Boolean = { isOnMainThreadSafely() },
    private val fetcher: () -> Set<String>? = { fetchEnabledImePackages(appContext) },
    private val asyncExecutor: Executor? = null
) {

    private data class CacheState(
        val packages: Set<String>,
        val updatedAtMs: Long,
        val useShortRetry: Boolean
    )

    @Volatile
    private var cacheState: CacheState? = null

    private val refreshInFlight = AtomicBoolean(false)
    private val refreshLock = Any()

    fun warmUpAsync() {
        if (cacheState == null) {
            scheduleAsyncRefresh()
        }
    }

    fun isImePackage(packageName: String): Boolean {
        val now = clockMs()
        val state = cacheState
        val isStale = if (state == null) {
            true
        } else {
            val ttl = if (state.packages.isEmpty() || state.useShortRetry) {
                IME_EMPTY_RETRY_TTL_MS
            } else {
                IME_CACHE_TTL_MS
            }
            (now - state.updatedAtMs) !in 0L..ttl
        }
        if (isStale) {
            if (isMainThread()) {
                scheduleAsyncRefresh()
            } else {
                refreshSync()
            }
        }
        return cacheState?.packages?.contains(packageName) == true
    }

    private fun scheduleAsyncRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) return
        val executor = asyncExecutor ?: sharedDefaultExecutor
        try {
            executor.execute {
                try {
                    refreshSync()
                } finally {
                    refreshInFlight.set(false)
                }
            }
        } catch (e: Exception) {
            refreshInFlight.set(false)
            Timber.tag(TAG).d(e, "Failed scheduling async IME cache refresh")
        }
    }

    private fun refreshSync() {
        synchronized(refreshLock) {
            val fetched = fetcher()
            val now = clockMs()
            cacheState = if (fetched == null) {
                val previous = cacheState?.packages.orEmpty()
                CacheState(packages = previous, updatedAtMs = now, useShortRetry = true)
            } else {
                CacheState(packages = fetched, updatedAtMs = now, useShortRetry = fetched.isEmpty())
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_ImeCache"
        internal const val IME_CACHE_TTL_MS = 60_000L
        internal const val IME_EMPTY_RETRY_TTL_MS = 5_000L

        private val sharedDefaultExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "AntiPorn_ImeCache").apply { isDaemon = true }
            }
        }

        private fun fetchEnabledImePackages(appContext: Context): Set<String>? {
            return try {
                val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    ?: return null
                val imes = imm.enabledInputMethodList.orEmpty()
                imes.mapNotNull { it?.packageName?.takeIf { p -> p.isNotBlank() } }.toSet()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed resolving enabled input method packages")
                null
            }
        }

        private fun isOnMainThreadSafely(): Boolean = try {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() === mainLooper
        } catch (_: RuntimeException) {
            false
        }

        private fun safeElapsedRealtime(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.nanoTime() / 1_000_000L
        }
    }
}
