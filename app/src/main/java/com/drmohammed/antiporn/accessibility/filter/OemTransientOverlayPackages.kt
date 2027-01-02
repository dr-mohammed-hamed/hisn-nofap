package com.drmohammed.antiporn.accessibility.filter

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Known OEM floating sidebars, dynamic bars, and game-tool overlays that should be treated
 * as transient non-app surfaces without triggering Accessibility window inspection or
 * uncloaking an active banking session.
 *
 * Verifies each candidate package is a genuine system / updated-system app with a bounded
 * monotonic TTL cache so sideloaded apps cannot spoof an OEM overlay package name.
 */
internal object OemTransientOverlayPackages {

    private const val TAG = "AntiPorn_OemOverlay"
    internal const val CACHE_TTL_MS = 5L * 60_000L
    private const val SYSTEM_APP_MASK =
        ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP

    private val PACKAGES: Set<String> = setOf(
        "com.transsion.smartpanel",
        "com.transsion.dynamicbar",
        "com.transsion.aod",
        "com.samsung.android.game.gametools",
        "com.samsung.android.app.cocktailbarservice",
        "miui.systemui.plugin",
        "com.miui.freeform",
        "com.oplus.smartsidebar",
        "com.coloros.smartsidebar",
        "com.heytap.speechassist"
    )

    private data class CacheEntry(
        val isSystemApp: Boolean,
        val cachedAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlightPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val sharedDefaultExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AntiPorn_OemOverlay").apply { isDaemon = true }
        }
    }

    @VisibleForTesting
    @Volatile
    internal var applicationFlagsProvider: ((Context, String) -> Int?)? = null

    @VisibleForTesting
    @Volatile
    internal var clockMs: () -> Long = { safeElapsedRealtime() }

    @VisibleForTesting
    @Volatile
    internal var isMainThread: () -> Boolean = { isOnMainThreadSafely() }

    @VisibleForTesting
    @Volatile
    internal var asyncExecutor: Executor? = null

    fun isOemTransientOverlay(context: Context?, packageName: String): Boolean {
        if (packageName !in PACKAGES) return false
        val now = clockMs()
        val existing = cache[packageName]
        val isFresh = existing != null && (now - existing.cachedAtMs) in 0L..CACHE_TTL_MS
        if (isFresh) {
            return existing.isSystemApp
        }
        val appContext = context?.applicationContext ?: context
        if (appContext == null) {
            return false
        }
        if (isMainThread()) {
            scheduleAsyncVerify(appContext, packageName)
            return false
        }
        return verifyAndCacheSync(appContext, packageName)
    }

    fun warmUpAsync(context: Context) {
        val appContext = context.applicationContext ?: context
        val now = clockMs()
        for (pkg in PACKAGES) {
            val existing = cache[pkg]
            val isFresh = existing != null && (now - existing.cachedAtMs) in 0L..CACHE_TTL_MS
            if (!isFresh) {
                scheduleAsyncVerify(appContext, pkg)
            }
        }
    }

    private fun scheduleAsyncVerify(appContext: Context, packageName: String) {
        if (!inFlightPackages.add(packageName)) return
        val executor = asyncExecutor ?: sharedDefaultExecutor
        try {
            executor.execute {
                try {
                    verifyAndCacheSync(appContext, packageName)
                } finally {
                    inFlightPackages.remove(packageName)
                }
            }
        } catch (e: Exception) {
            inFlightPackages.remove(packageName)
            Timber.tag(TAG).d(e, "Failed scheduling OEM overlay verification for %s", packageName)
        }
    }

    private fun verifyAndCacheSync(appContext: Context, packageName: String): Boolean {
        val flags = resolveApplicationFlags(appContext, packageName)
        val isSystemApp = flags != null && (flags and SYSTEM_APP_MASK) != 0
        cache[packageName] = CacheEntry(isSystemApp = isSystemApp, cachedAtMs = clockMs())
        return isSystemApp
    }

    private fun resolveApplicationFlags(appContext: Context, packageName: String): Int? {
        applicationFlagsProvider?.let { return it(appContext, packageName) }
        return try {
            appContext.packageManager?.getApplicationInfo(packageName, 0)?.flags
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "OEM overlay package not installed or lookup failed: %s", packageName)
            null
        }
    }

    @VisibleForTesting
    internal fun clearForTesting() {
        cache.clear()
        inFlightPackages.clear()
        applicationFlagsProvider = null
        clockMs = { safeElapsedRealtime() }
        isMainThread = { isOnMainThreadSafely() }
        asyncExecutor = null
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
