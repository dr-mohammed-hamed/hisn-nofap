package com.drmohammed.antiporn.core.policy

import android.content.Context
import android.content.RestrictionsManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class BrowserComplianceTier {
    MANAGED_VERIFIED,
    BLACKLISTED_PROXY,
    UNMANAGED
}

data class DiscoveredBrowser(
    val packageName: String,
    val tier: BrowserComplianceTier,
    val declaresUrlBlocklistInManifest: Boolean
)

/**
 * Classifies installed browsers by their managed policy compliance tier:
 * - [BrowserComplianceTier.BLACKLISTED_PROXY]: Proxy/bypass browsers from [AppPolicyRegistry].
 * - [BrowserComplianceTier.MANAGED_VERIFIED]: Verified Chromium browsers enforcing URLBlocklist.
 * - [BrowserComplianceTier.UNMANAGED]: Lightweight/WebView or non-compliant browsers (e.g., Via, Quetta).
 */
object BrowserComplianceClassifier {

    private const val TAG = "AntiPorn_BrowserTier"
    private const val MANIFEST_CACHE_TTL_MS = 300_000L

    private data class ManifestCacheEntry(
        val declaresUrlBlocklist: Boolean,
        val cachedAtMs: Long
    )

    private val manifestUrlBlocklistCache = ConcurrentHashMap<String, ManifestCacheEntry>()
    private val cacheEpoch = AtomicLong(0L)

    val NON_COMPLIANT_BROWSERS: Set<String> = setOf(
        "net.quetta.browser",
        "mark.via",
        "mark.via.gp"
    )

    private val PROXY_BROWSER_PACKAGES: Set<String> = AppPolicyRegistry.RULES
        .filter { !it.isWildcard && it.highRiskCategory == AppPolicyRegistry.CATEGORY_PROXY_BROWSER }
        .map { it.pattern.lowercase() }
        .toSet()

    fun invalidateManifestCache() {
        cacheEpoch.incrementAndGet()
        manifestUrlBlocklistCache.clear()
    }

    /**
     * Pure in-memory tier lookup with zero Binder IPC. Safe on hot paths and the main thread.
     */
    fun classifyTier(packageName: String): BrowserComplianceTier {
        val normalized = packageName.trim().lowercase()
        return when {
            normalized in PROXY_BROWSER_PACKAGES -> BrowserComplianceTier.BLACKLISTED_PROXY
            normalized in NON_COMPLIANT_BROWSERS -> BrowserComplianceTier.UNMANAGED
            AppPolicyRegistry.isRestrictedBrowser(packageName) -> {
                val cached = getFreshManifestCache(normalized)
                if (cached == false) BrowserComplianceTier.UNMANAGED else BrowserComplianceTier.MANAGED_VERIFIED
            }
            else -> BrowserComplianceTier.UNMANAGED
        }
    }

    fun classify(
        context: Context?,
        packageName: String,
        includeManifestCheck: Boolean = false
    ): DiscoveredBrowser {
        val normalized = packageName.trim().lowercase()
        val declaresUrlBlocklist = if (includeManifestCheck && context != null && normalized.isNotBlank()) {
            resolveManifestUrlBlocklist(context, packageName)
        } else {
            false
        }

        return DiscoveredBrowser(
            packageName = packageName,
            tier = classifyTier(packageName),
            declaresUrlBlocklistInManifest = declaresUrlBlocklist
        )
    }

    fun discoverAll(
        context: Context,
        includeManifestCheck: Boolean = false
    ): List<DiscoveredBrowser> {
        return InstalledBrowsersCache.getInstalledBrowsers(context)
            .sorted()
            .map { pkg -> classify(context, pkg, includeManifestCheck = includeManifestCheck) }
    }

    private fun resolveManifestUrlBlocklist(context: Context, packageName: String): Boolean {
        val normalized = packageName.trim().lowercase()
        getFreshManifestCache(normalized)?.let { return it }
        val epoch = cacheEpoch.get()
        val queried = queryManifestUrlBlocklist(context, packageName)
        if (queried != null) {
            if (cacheEpoch.get() == epoch) {
                manifestUrlBlocklistCache[normalized] = ManifestCacheEntry(
                    declaresUrlBlocklist = queried,
                    cachedAtMs = nowMs()
                )
            }
            return queried
        }
        return false
    }

    private fun getFreshManifestCache(normalizedPackageName: String): Boolean? {
        val entry = manifestUrlBlocklistCache[normalizedPackageName] ?: return null
        return if ((nowMs() - entry.cachedAtMs) in 0L..MANIFEST_CACHE_TTL_MS) {
            entry.declaresUrlBlocklist
        } else {
            manifestUrlBlocklistCache.remove(normalizedPackageName, entry)
            null
        }
    }

    private fun queryManifestUrlBlocklist(context: Context, packageName: String): Boolean? {
        return runCatching {
            val restrictionsManager =
                context.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager
                    ?: return@runCatching null
            val entries = restrictionsManager.getManifestRestrictions(packageName) ?: return@runCatching false
            if (entries.isEmpty() && AppPolicyRegistry.isRestrictedBrowser(packageName)) {
                return@runCatching null
            }
            entries.any { it.key == "URLBlocklist" }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed reading manifest restrictions for %s", packageName)
        }.getOrNull()
    }

    private fun nowMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    @VisibleForTesting
    internal fun setManifestSupportForTesting(packageName: String, declaresUrlBlocklist: Boolean) {
        manifestUrlBlocklistCache[packageName.trim().lowercase()] = ManifestCacheEntry(
            declaresUrlBlocklist = declaresUrlBlocklist,
            cachedAtMs = nowMs()
        )
    }

    @VisibleForTesting
    internal fun clearManifestCacheForTesting() {
        cacheEpoch.incrementAndGet()
        manifestUrlBlocklistCache.clear()
    }
}
