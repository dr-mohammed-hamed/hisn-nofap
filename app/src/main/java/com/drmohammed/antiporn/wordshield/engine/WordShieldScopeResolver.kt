package com.drmohammed.antiporn.wordshield.engine

import android.content.Context
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode

/**
 * يحدد ما إذا كان التطبيق الحالي ضمن نطاق مراقبة درع الكلمات.
 */
object WordShieldScopeResolver {

    private const val HISN_PACKAGE = "com.drmohammed.antiporn"

    val DEFAULT_SMART_SCOPE_PACKAGES: Set<String> = setOf(
        "com.google.android.youtube",
        "com.google.android.googlequicksearchbox",
        "com.android.vending",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "com.twitter.android",
        "com.instagram.android",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.reddit.frontpage",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.pinterest",
        "com.snapchat.android",
        "com.instagram.barcelona",
        "com.discord"
    )

    val KNOWN_BROWSER_PACKAGES: Set<String> = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.microsoft.emmx",
        "com.microsoft.emmx.beta",
        "com.microsoft.emmx.dev",
        "com.microsoft.emmx.canary",
        "org.mozilla.firefox",
        "org.mozilla.focus",
        "org.mozilla.klar",
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.opera.gx",
        "com.sec.android.app.sbrowser",
        "com.sec.android.app.sbrowser.beta",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.kiwibrowser.browser",
        "com.UCMobile.intl",
        "com.mi.globalbrowser",
        "com.huawei.browser",
        "mark.via.gp",
        "com.transsion.phoenix",
        "com.alohamobile.browser",
        "org.torproject.torbrowser",
        "com.yandex.browser",
        "com.ecosia.android",
        "com.amazon.cloud9",
        "com.heytap.browser",
        "com.coloros.browser",
        "com.oppo.browser"
    )

    fun detectBrowsersFromInventory(apps: List<InstalledAppDto>): Set<String> =
        apps.asSequence()
            .filter { it.packageName.isNotBlank() && (it.isBrowser || it.packageName in KNOWN_BROWSER_PACKAGES) }
            .map { it.packageName }
            .toSet()

    fun getRemoteDefaultSmartPackages(remoteBrowsers: Set<String>): Set<String> =
        DEFAULT_SMART_SCOPE_PACKAGES + remoteBrowsers

    fun getEffectiveSelectedPackagesForRemote(
        config: WordShieldConfig,
        remoteBrowsers: Set<String>
    ): Set<String> {
        val defaults = getRemoteDefaultSmartPackages(remoteBrowsers)
        return (defaults + config.targetPackages) - config.excludedPackages.toSet()
    }

    fun computeUpdatedScopeConfig(
        current: WordShieldConfig,
        selectedVisible: Set<String>,
        visiblePool: Set<String>,
        resolvedDefaults: Set<String>
    ): WordShieldConfig {
        val visibleSelected = selectedVisible intersect visiblePool
        val visibleDefaults = resolvedDefaults intersect visiblePool

        val preservedTargets = current.targetPackages.filter { it !in visiblePool }
        val preservedExcluded = current.excludedPackages.filter { it !in visiblePool }

        val updatedTargets = (preservedTargets + (visibleSelected - visibleDefaults)).distinct().sorted()
        val updatedExcluded = (preservedExcluded + (visibleDefaults - visibleSelected)).distinct().sorted()

        return current.copy(
            targetPackages = updatedTargets,
            excludedPackages = updatedExcluded
        ).normalized()
    }

    fun getDefaultSmartPackages(context: Context?): Set<String> {
        val browsers = if (context != null) InstalledBrowsersCache.getInstalledBrowsers(context) else emptySet()
        return DEFAULT_SMART_SCOPE_PACKAGES + browsers
    }

    fun getEffectiveSelectedPackages(context: Context?, config: WordShieldConfig): Set<String> {
        val defaults = getDefaultSmartPackages(context)
        return (defaults + config.targetPackages) - config.excludedPackages.toSet()
    }

    fun isPackageTargeted(
        context: Context?,
        config: WordShieldConfig,
        packageName: String?
    ): Boolean {
        if (!config.isEffectivelyActive() || packageName.isNullOrBlank()) return false
        if (packageName == HISN_PACKAGE ||
            packageName == "com.android.systemui" ||
            packageName == "android" ||
            BankingAppRegistry.isAllowed(packageName)
        ) {
            return false
        }
        if (context != null && LauncherPackageCache.isDefaultLauncher(context, packageName)) {
            return false
        }
        if (config.scopeMode == WordShieldScopeMode.ALL_APPS) {
            return true
        }
        if (packageName in config.excludedPackages) {
            return false
        }
        if (packageName in config.targetPackages ||
            packageName in DEFAULT_SMART_SCOPE_PACKAGES
        ) {
            return true
        }
        return context != null && InstalledBrowsersCache.isInstalledBrowser(context, packageName)
    }

    fun isDeepBrowserPackage(context: Context?, packageName: String?): Boolean {
        if (context == null || packageName.isNullOrBlank()) return false
        return InstalledBrowsersCache.isInstalledBrowser(context, packageName)
    }
}
