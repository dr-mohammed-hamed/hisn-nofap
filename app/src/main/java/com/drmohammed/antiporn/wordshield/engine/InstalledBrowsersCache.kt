package com.drmohammed.antiporn.wordshield.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/** كاش خفيف لقائمة المتصفحات المثبتة على الجهاز مدته 5 دقائق. */
object InstalledBrowsersCache {
    private const val TAG = "AntiPorn_BrowsersCache"
    private const val CACHE_TTL_MS = 300_000L

    @Volatile private var cachedBrowsers: Set<String>? = null
    @Volatile private var cachedAtMs: Long = 0L
    @Volatile private var testBrowsersOverride: Set<String>? = null
    private val clockFallbackLogged = AtomicBoolean(false)

    private fun nowMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (e: RuntimeException) {
        if (clockFallbackLogged.compareAndSet(false, true)) {
            Timber.tag(TAG).d(e, "SystemClock.elapsedRealtime unavailable; falling back to nanoTime")
        }
        System.nanoTime() / 1_000_000L
    }

    fun getInstalledBrowsers(context: Context): Set<String> {
        testBrowsersOverride?.let { return it }
        val cached = cachedBrowsers
        if (cached != null && (nowMs() - cachedAtMs) in 0L..CACHE_TTL_MS) return cached
        val pm = try { context.packageManager } catch (_: Exception) { null } ?: return emptySet()
        val ownPkg = try { context.packageName } catch (_: Exception) { "" }
        val browsers = queryBrowsers(pm, ownPkg)
        cachedBrowsers = browsers
        cachedAtMs = nowMs()
        return browsers
    }

    private fun queryBrowsers(pm: PackageManager, ownPkg: String): Set<String> {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val resolved = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            try {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            } catch (fallbackEx: Exception) {
                Timber.tag(TAG).w(fallbackEx, "Failed querying installed browsers")
                emptyList()
            }
        }
        return resolved.mapNotNull { info ->
            info.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != ownPkg }
        }.toSet()
    }

    fun isInstalledBrowser(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in getInstalledBrowsers(context)
    }

    fun invalidate() {
        cachedBrowsers = null
        cachedAtMs = 0L
    }

    @VisibleForTesting
    fun setInstalledBrowsersForTesting(browsers: Set<String>?) {
        testBrowsersOverride = browsers
        invalidate()
    }
}
