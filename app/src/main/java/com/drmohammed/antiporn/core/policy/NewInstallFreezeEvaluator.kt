package com.drmohammed.antiporn.core.policy

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import timber.log.Timber

data class MatchedInstalledApp(
    val packageName: String,
    val appName: String
)

object NewInstallFreezeEvaluator {

    private const val TAG = "Hisn_NewInstallEval"
    private const val VPN_SERVICE_ACTION = "android.net.VpnService"

    fun isPackageTargeted(
        context: Context?,
        packageName: String,
        policy: DevicePolicyBundle,
        isUnmanagedBrowserOverride: ((String) -> Boolean)? = null,
        isVpnAppOverride: ((String) -> Boolean)? = null
    ): Boolean = isPackageTargeted(
        context = context,
        packageName = packageName,
        config = policy.effectiveNewInstallFreezeConfig(),
        isUnmanagedBrowserOverride = isUnmanagedBrowserOverride,
        isVpnAppOverride = isVpnAppOverride
    )

    fun isPackageTargeted(
        context: Context?,
        packageName: String,
        config: NewInstallFreezeConfig,
        isUnmanagedBrowserOverride: ((String) -> Boolean)? = null,
        isVpnAppOverride: ((String) -> Boolean)? = null
    ): Boolean {
        val normalizedPkg = packageName.trim().lowercase()
        if (normalizedPkg.isEmpty()) return false
        val selfPkg = context?.let { runCatching { it.packageName }.getOrNull() }?.trim()?.lowercase()
        if (normalizedPkg == selfPkg || AppPolicyRegistry.classify(normalizedPkg) == AppClassification.ALWAYS_IMMUNE) {
            return false
        }
        val norm = config.normalized()
        return when (norm.mode) {
            NewInstallFreezeMode.OFF -> false
            NewInstallFreezeMode.ALL -> true
            NewInstallFreezeMode.CUSTOM -> {
                if (normalizedPkg in norm.excludedPackages) return false
                if (normalizedPkg in norm.customPackages) return true
                if (NewInstallFreezeCatalog.matchesAnyCategory(normalizedPkg, norm.frozenCategories)) return true
                if (norm.freezeUnmanagedBrowsers) {
                    val isUnmanaged = isUnmanagedBrowserOverride?.invoke(packageName)
                        ?: isDynamicUnmanagedBrowser(context, packageName)
                    if (isUnmanaged) return true
                }
                if (norm.freezeVpnApps) {
                    val isVpn = isVpnAppOverride?.invoke(packageName)
                        ?: isDynamicVpnApp(context, packageName)
                    if (isVpn) return true
                }
                false
            }
        }
    }

    /**
     * Returns true if moving from [initial] to [draft] weakens protection.
     * - ALL -> CUSTOM or OFF is weakening.
     * - CUSTOM -> OFF is weakening.
     * - CUSTOM -> CUSTOM removing any category, detector flag, or custom package is weakening.
     */
    fun isWeakening(initial: NewInstallFreezeConfig, draft: NewInstallFreezeConfig): Boolean {
        val initNorm = initial.normalized()
        val draftNorm = draft.normalized()
        return when (initNorm.mode) {
            NewInstallFreezeMode.OFF -> false
            NewInstallFreezeMode.ALL -> draftNorm.mode != NewInstallFreezeMode.ALL
            NewInstallFreezeMode.CUSTOM -> when (draftNorm.mode) {
                NewInstallFreezeMode.OFF -> true
                NewInstallFreezeMode.ALL -> false
                NewInstallFreezeMode.CUSTOM -> {
                    (initNorm.frozenCategories - draftNorm.frozenCategories).isNotEmpty() ||
                        (initNorm.freezeUnmanagedBrowsers && !draftNorm.freezeUnmanagedBrowsers) ||
                        (initNorm.freezeVpnApps && !draftNorm.freezeVpnApps) ||
                        (initNorm.customPackages - draftNorm.customPackages).isNotEmpty() ||
                        (draftNorm.excludedPackages - initNorm.excludedPackages).isNotEmpty()
                }
            }
        }
    }

    /**
     * Monotonic ratchet-up merge used when Guardian disables `selfControlNewAppsAllowed`.
     * Allows tightening (OFF -> CUSTOM -> ALL, or adding rules) while blocking any weakening.
     */
    fun tightenMerge(
        current: NewInstallFreezeConfig,
        proposed: NewInstallFreezeConfig
    ): NewInstallFreezeConfig {
        val cur = current.normalized()
        val prop = proposed.normalized()
        if (cur.mode == NewInstallFreezeMode.ALL || prop.mode == NewInstallFreezeMode.ALL) {
            return NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
        }
        if (cur.mode == NewInstallFreezeMode.OFF) {
            return prop
        }
        return NewInstallFreezeConfig(
            mode = NewInstallFreezeMode.CUSTOM,
            frozenCategories = cur.frozenCategories + prop.frozenCategories,
            freezeUnmanagedBrowsers = cur.freezeUnmanagedBrowsers || prop.freezeUnmanagedBrowsers,
            freezeVpnApps = cur.freezeVpnApps || prop.freezeVpnApps,
            customPackages = cur.customPackages + prop.customPackages,
            excludedPackages = cur.excludedPackages intersect prop.excludedPackages
        ).normalized()
    }

    /**
     * Finds currently installed, non-system, non-immune user apps that match [config]
     * and are not already in [excludePackages] (e.g., already blacklisted, suspended, or pending).
     */
    fun findMatchingInstalledApps(
        context: Context,
        config: NewInstallFreezeConfig,
        excludePackages: Set<String>
    ): List<MatchedInstalledApp> {
        val norm = config.normalized()
        if (norm.mode != NewInstallFreezeMode.CUSTOM) return emptyList()
        val pm = context.packageManager ?: return emptyList()
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrElse {
            Timber.tag(TAG).w(it, "Failed querying installed applications for custom freeze scan")
            return emptyList()
        }

        val normalizedExcluded = excludePackages.map { it.trim().lowercase() }.toSet()
        val selfPkg = context.packageName.lowercase()
        val knownStoresLower = CurfewConfig.KNOWN_APP_STORES.mapTo(HashSet()) { it.lowercase() }
        val playStoreLower = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE.lowercase()
        val browserCandidates = if (norm.freezeUnmanagedBrowsers) resolveBrowserPackages(context) else emptySet()
        val vpnCandidates = if (norm.freezeVpnApps) resolveVpnPackages(context) else emptySet()
        val results = mutableListOf<MatchedInstalledApp>()

        for (appInfo in installed) {
            val pkg = appInfo.packageName ?: continue
            val pkgLower = pkg.lowercase()
            if (pkgLower == selfPkg || pkgLower in normalizedExcluded) continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
            if (isSystem) continue
            if (pkgLower == playStoreLower || pkgLower in knownStoresLower) continue
            if (CurfewAppResolver.isSystemCriticalOrImmune(context, pkg)) continue

            val targeted = isPackageTargeted(
                context = context,
                packageName = pkg,
                config = norm,
                isUnmanagedBrowserOverride = if (norm.freezeUnmanagedBrowsers) { p ->
                    p.lowercase() in browserCandidates &&
                        BrowserComplianceClassifier.classify(
                            context = context,
                            packageName = p,
                            includeManifestCheck = true
                        ).tier != BrowserComplianceTier.MANAGED_VERIFIED
                } else {
                    null
                },
                isVpnAppOverride = if (norm.freezeVpnApps) { p -> p.lowercase() in vpnCandidates } else null
            )
            if (targeted) {
                val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                    .onFailure { Timber.tag(TAG).w(it, "Failed resolving app label for %s", pkg) }
                    .getOrDefault(pkg)
                results += MatchedInstalledApp(packageName = pkg, appName = label)
            }
        }
        return results.sortedBy { it.appName.lowercase() }
    }

    internal fun createBatchTargetMatcher(
        context: Context,
        policy: DevicePolicyBundle
    ): (String) -> Boolean {
        val norm = policy.effectiveNewInstallFreezeConfig()
        return when (norm.mode) {
            NewInstallFreezeMode.OFF -> { _ -> false }
            NewInstallFreezeMode.ALL -> { _ -> true }
            NewInstallFreezeMode.CUSTOM -> {
                val browserCandidates = if (norm.freezeUnmanagedBrowsers) resolveBrowserPackages(context) else emptySet()
                val vpnCandidates = if (norm.freezeVpnApps) resolveVpnPackages(context) else emptySet()
                val unmanagedCheck: ((String) -> Boolean)? = if (norm.freezeUnmanagedBrowsers) { p ->
                    p.lowercase() in browserCandidates &&
                        BrowserComplianceClassifier.classify(
                            context = context,
                            packageName = p,
                            includeManifestCheck = true
                        ).tier != BrowserComplianceTier.MANAGED_VERIFIED
                } else {
                    null
                }
                val vpnCheck: ((String) -> Boolean)? = if (norm.freezeVpnApps) { p ->
                    p.lowercase() in vpnCandidates
                } else {
                    null
                }
                { pkg ->
                    isPackageTargeted(
                        context = context,
                        packageName = pkg,
                        config = norm,
                        isUnmanagedBrowserOverride = unmanagedCheck,
                        isVpnAppOverride = vpnCheck
                    )
                }
            }
        }
    }

    private fun packageQueryFlags(): Int =
        PackageManager.MATCH_ALL or PackageManager.MATCH_DISABLED_COMPONENTS

    internal fun resolveBrowserPackages(context: Context): Set<String> {
        val pm = context.packageManager ?: return emptySet()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        return runCatching {
            val flags = packageQueryFlags()
            val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags)
            }
            matches.mapNotNull { it.activityInfo?.packageName?.trim()?.lowercase() }.toSet()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed batch-querying browser activities")
        }.getOrDefault(emptySet())
    }

    internal fun resolveVpnPackages(context: Context): Set<String> {
        val pm = context.packageManager ?: return emptySet()
        val selfPkg = runCatching { context.packageName }.getOrNull()?.trim()?.lowercase()
        val intent = Intent(VPN_SERVICE_ACTION)
        return runCatching {
            val flags = packageQueryFlags()
            val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, flags)
            }
            services.mapNotNull { it.serviceInfo?.packageName?.trim()?.lowercase() }
                .filterNot { it == selfPkg || AppPolicyRegistry.classify(it) == AppClassification.ALWAYS_IMMUNE }
                .toSet()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed batch-querying VPN services")
        }.getOrDefault(emptySet())
    }

    internal fun isDynamicUnmanagedBrowser(context: Context?, packageName: String): Boolean {
        if (context == null) return false
        val pm = context.packageManager ?: return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            setPackage(packageName)
        }
        val handlesHttps = runCatching {
            val flags = packageQueryFlags()
            val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags)
            }
            matches.isNotEmpty()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed querying browser activities for %s", packageName)
        }.getOrDefault(false)
        if (!handlesHttps) return false
        val classified = BrowserComplianceClassifier.classify(
            context = context,
            packageName = packageName,
            includeManifestCheck = true
        )
        return classified.tier != BrowserComplianceTier.MANAGED_VERIFIED
    }

    internal fun isDynamicVpnApp(context: Context?, packageName: String): Boolean {
        if (context == null) return false
        val pm = context.packageManager ?: return false
        val intent = Intent(VPN_SERVICE_ACTION).setPackage(packageName)
        return runCatching {
            val flags = packageQueryFlags()
            val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, flags)
            }
            services.isNotEmpty()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed querying VPN services for %s", packageName)
        }.getOrDefault(false)
    }
}
