package com.drmohammed.antiporn.accessibility.filter

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * كاش خفيف لحزمة المشغّل الافتراضي (Launcher) مدته 5 دقائق.
 * يمنع تكرار استعلام PackageManager أثناء كل تغير للواجهة أو كل حدث نصي.
 */
object LauncherPackageCache {

    private const val TAG = "AntiPorn_LauncherCache"
    private const val CACHE_TTL_MS = 300_000L
    private const val NEGATIVE_CACHE_TTL_MS = 15_000L

    private data class CacheEntry(
        val packageName: String?,
        val cachedAtMs: Long
    )

    @Volatile
    private var cacheEntry: CacheEntry? = null

    private val clockFallbackLogged = AtomicBoolean(false)

    private fun nowMs(): Long {
        return try {
            SystemClock.elapsedRealtime()
        } catch (e: RuntimeException) {
            if (clockFallbackLogged.compareAndSet(false, true)) {
                Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
            }
            System.nanoTime() / 1_000_000L
        }
    }

    fun getDefaultLauncherPackage(context: Context): String? {
        val entry = cacheEntry
        if (entry != null) {
            val ttl = if (entry.packageName != null) CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS
            val age = nowMs() - entry.cachedAtMs
            if (age in 0L..ttl) return entry.packageName
        }
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = context.packageManager.resolveActivity(
                homeIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            val launcher = resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() }
            cacheEntry = CacheEntry(launcher, nowMs())
            launcher
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving default launcher package")
            cacheEntry = CacheEntry(null, nowMs())
            null
        }
    }

    fun isDefaultLauncher(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val launcher = getDefaultLauncherPackage(context) ?: return false
        return launcher == packageName
    }

    /**
     * Zero-IPC read-only cache peek safe for the Accessibility main thread.
     * Returns `true` only when a fresh cached default launcher matches [packageName].
     */
    fun peekIsDefaultLauncher(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val entry = cacheEntry ?: return false
        val ttl = if (entry.packageName != null) CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS
        val age = nowMs() - entry.cachedAtMs
        if (age !in 0L..ttl) return false
        return entry.packageName == packageName
    }

    fun invalidate() {
        cacheEntry = null
    }

    @VisibleForTesting
    fun clearForTesting() = invalidate()
}
