package com.drmohammed.antiporn.core.policy

import android.content.Context
import android.content.RestrictionsManager
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import timber.log.Timber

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

    val NON_COMPLIANT_BROWSERS: Set<String> = setOf(
        "net.quetta.browser",
        "mark.via",
        "mark.via.gp"
    )

    private val PROXY_BROWSER_PACKAGES: Set<String> = AppPolicyRegistry.RULES
        .filter { !it.isWildcard && it.highRiskCategory == AppPolicyRegistry.CATEGORY_PROXY_BROWSER }
        .map { it.pattern.lowercase() }
        .toSet()

    /**
     * Pure in-memory tier lookup with zero Binder IPC. Safe on hot paths and the main thread.
     */
    fun classifyTier(packageName: String): BrowserComplianceTier {
        val normalized = packageName.trim().lowercase()
        return when {
            normalized in PROXY_BROWSER_PACKAGES -> BrowserComplianceTier.BLACKLISTED_PROXY
            normalized in NON_COMPLIANT_BROWSERS -> BrowserComplianceTier.UNMANAGED
            AppPolicyRegistry.isRestrictedBrowser(packageName) -> BrowserComplianceTier.MANAGED_VERIFIED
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
            queryManifestUrlBlocklist(context, packageName)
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

    private fun queryManifestUrlBlocklist(context: Context, packageName: String): Boolean {
        return runCatching {
            val restrictionsManager =
                context.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager
            restrictionsManager
                ?.getManifestRestrictions(packageName)
                ?.any { it.key == "URLBlocklist" } == true
        }.onFailure {
            Timber.tag(TAG).d(it, "Failed reading manifest restrictions for %s", packageName)
        }.getOrDefault(false)
    }
}
