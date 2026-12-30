package com.drmohammed.antiporn.wordshield.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/** كاش خفيف لقائمة المتصفحات المثبتة على الجهاز مدته 5 دقائق. */
object InstalledBrowsersCache {
    private const val TAG = "AntiPorn_BrowsersCache"
    private const val CACHE_TTL_MS = 300_000L
    private const val RESOLVER_ACTIVITY_NAME = "com.android.internal.app.ResolverActivity"
    private const val INTENT_RESOLVER_PKG = "com.android.intentresolver"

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
        val pm = try {
            context.packageManager
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed accessing packageManager")
            null
        } ?: return emptySet()
        val ownPkg = try {
            context.packageName
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed accessing packageName")
            ""
        }
        val browsers = queryBrowsers(pm, ownPkg)
        cachedBrowsers = browsers
        cachedAtMs = nowMs()
        return browsers
    }

    private fun queryBrowsers(pm: PackageManager, ownPkg: String): Set<String> {
        val intents = listOf(
            Intent(Intent.ACTION_VIEW, "https://example.com".toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE),
            Intent(Intent.ACTION_VIEW, "http://example.com".toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE),
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_APP_BROWSER)
        )
        val result = LinkedHashSet<String>()
        for (intent in intents) {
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
            for (info in resolved) {
                val activityInfo = info.activityInfo ?: continue
                val pkg = activityInfo.packageName
                val name = activityInfo.name
                if (!pkg.isNullOrBlank() &&
                    pkg != ownPkg &&
                    pkg != "android" &&
                    pkg != INTENT_RESOLVER_PKG &&
                    name != RESOLVER_ACTIVITY_NAME
                ) {
                    result.add(pkg)
                }
            }
        }
        return result
    }

    fun isInstalledBrowser(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in getInstalledBrowsers(context)
    }

    /**
     * Zero-IPC read-only cache peek safe for the Accessibility main thread.
     * Returns `null` when the cache is cold or expired so callers can fall back conservatively.
     */
    fun peekIsInstalledBrowser(packageName: String?): Boolean? {
        if (packageName.isNullOrBlank()) return false
        testBrowsersOverride?.let { return packageName in it }
        val cached = cachedBrowsers ?: return null
        return if ((nowMs() - cachedAtMs) in 0L..CACHE_TTL_MS) {
            packageName in cached
        } else {
            null
        }
    }

    fun invalidate() {
        cachedBrowsers = null
        cachedAtMs = 0L
        BrowserComplianceClassifier.invalidateManifestCache()
    }

    @VisibleForTesting
    fun setInstalledBrowsersForTesting(browsers: Set<String>?) {
        testBrowsersOverride = browsers
        invalidate()
    }
}
