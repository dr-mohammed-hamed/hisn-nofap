package com.drmohammed.antiporn.hiddenbrowser.registry

import android.content.Context
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry

/**
 * Curated app catalog and exclusion rules for Hidden Browser Shield.
 *
 * Provides:
 * - Popular social/messaging apps that commonly host embedded WebViews or launch Custom Tabs.
 * - Hybrid shopping/email apps that rely heavily on WebViews for core functionality (for UI warning).
 * - Strict exclusion check preventing targeting of Hisn itself, system frameworks,
 *   banking apps, traditional browsers, or the active local launcher.
 */
object HiddenBrowserAppCatalog {

    val RECOMMENDED_PACKAGES: Set<String> = setOf(
        // Facebook
        "com.facebook.katana",
        "com.facebook.lite",
        // Instagram
        "com.instagram.android",
        "com.instagram.lite",
        // Messenger
        "com.facebook.orca",
        "com.facebook.mlite",
        // Threads
        "com.instagram.barcelona",
        // Telegram & variants
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.telegram.messenger.beta",
        "org.thunderdog.challegram",
        "org.telegram.plus",
        "nekox.messenger",
        "com.iMe.android",
        "org.aka.messenger",
        "com.turrit.telegram",
        "org.vidogram.messenger",
        // TikTok & variants
        "com.zhiliaoapp.musically",
        "com.zhiliaoapp.musically.go",
        "com.ss.android.ugc.trill",
        "com.ss.android.ugc.aweme",
        // Snapchat
        "com.snapchat.android",
        // WhatsApp
        "com.whatsapp",
        "com.whatsapp.w4b",
        // Pinterest
        "com.pinterest",
        // Quora
        "com.quora.android",
        // X / Twitter
        "com.twitter.android",
        "com.twitter.android.lite",
        // Reddit
        "com.reddit.frontpage",
        // Discord
        "com.discord",
        // LinkedIn
        "com.linkedin.android"
    )

    val HYBRID_WARNING_PACKAGES: Set<String> = setOf(
        // Shopping apps with heavy WebView reliance
        "com.amazon.mShop.android.shopping",
        "in.amazon.mShop.android.shopping",
        "com.noon.buyerapp",
        "com.jumia.android",
        "com.alibaba.aliexpresshd",
        "com.zzkko",
        "com.einnovation.temu",
        // Email apps rendering HTML messages via WebView
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.yahoo.mobile.client.android.mail"
    )

    fun isRecommendedPackage(pkg: String): Boolean = pkg in RECOMMENDED_PACKAGES

    fun isHybridWarningApp(pkg: String): Boolean = pkg in HYBRID_WARNING_PACKAGES

    fun isExcludedPackage(
        context: Context,
        pkg: String,
        isRemote: Boolean,
        installedBrowsers: Set<String> = emptySet()
    ): Boolean {
        if (pkg.isBlank()) return true
        if (pkg == context.packageName) return true
        if (pkg == "android" || pkg == "com.android.systemui") return true
        if (BankingAppRegistry.isAllowed(pkg)) return true
        if (AppPolicyRegistry.isImmune(pkg)) return true
        if (
            pkg in installedBrowsers ||
            pkg in AppPolicyRegistry.getTargetBrowserPackages() ||
            AppPolicyRegistry.isRestrictedBrowser(pkg) ||
            AppPolicyRegistry.isSecurityBypassTool(pkg)
        ) {
            return true
        }
        if (!isRemote && LauncherPackageCache.isDefaultLauncher(context, pkg)) return true
        return false
    }
}
