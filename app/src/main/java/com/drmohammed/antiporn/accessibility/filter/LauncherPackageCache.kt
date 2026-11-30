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

    @Volatile
    private var cachedPackage: String? = null

    @Volatile
    private var cachedAtMs: Long = 0L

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
        val cached = cachedPackage
        if (cached != null) {
            val age = nowMs() - cachedAtMs
            if (age in 0L..CACHE_TTL_MS) return cached
        }
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = context.packageManager.resolveActivity(
                homeIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            val launcher = resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() }
            cachedPackage = launcher
            cachedAtMs = nowMs()
            launcher
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving default launcher package")
            null
        }
    }

    fun isDefaultLauncher(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val launcher = getDefaultLauncherPackage(context) ?: return false
        return launcher == packageName
    }

    fun invalidate() {
        cachedPackage = null
        cachedAtMs = 0L
    }

    @VisibleForTesting
    fun clearForTesting() = invalidate()
}
