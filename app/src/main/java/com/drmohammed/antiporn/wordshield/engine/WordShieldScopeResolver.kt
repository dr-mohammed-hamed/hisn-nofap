package com.drmohammed.antiporn.wordshield.engine

import android.content.Context
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.banking.BankingAppRegistry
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
        if (packageName in DEFAULT_SMART_SCOPE_PACKAGES ||
            packageName in config.targetPackages
        ) {
            return true
        }
        return context != null && InstalledBrowsersCache.isInstalledBrowser(context, packageName)
    }
}
