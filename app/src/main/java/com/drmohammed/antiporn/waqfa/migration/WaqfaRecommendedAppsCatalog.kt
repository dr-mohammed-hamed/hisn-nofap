package com.drmohammed.antiporn.waqfa.migration

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import timber.log.Timber

/**
 * Curated catalog of infinite-scroll / short-video apps auto-seeded into Waqfa once
 * after Device Owner + WRITE_SECURE_SETTINGS activation on standalone devices.
 *
 * Only packages actually installed on the device (and not immune/self) are seeded.
 */
object WaqfaRecommendedAppsCatalog {

    private const val TAG = "AntiPorn_WaqfaCatalog"

    val CURATED_INFINITE_SCROLL_PACKAGES: Set<String> = linkedSetOf(
        // TikTok (global, Asia/MENA, Lite)
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go",
        // Instagram (main & Lite)
        "com.instagram.android",
        "com.instagram.lite",
        // Facebook (main & Lite)
        "com.facebook.katana",
        "com.facebook.lite",
        // X (Twitter) (main & Lite)
        "com.twitter.android",
        "com.twitter.android.lite",
        // Snapchat
        "com.snapchat.android",
        // Reddit
        "com.reddit.frontpage",
        // Threads
        "com.instagram.barcelona",
        // YouTube
        "com.google.android.youtube",
        // Kwai & Likee
        "com.kwai.video",
        "video.like"
    )

    /**
     * Pure filter for unit tests and runtime use.
     */
    fun filterRecommendedPackages(
        installedPackages: Set<String>,
        selfPackageName: String,
        blacklistedPackages: Set<String> = emptySet()
    ): Set<String> {
        return CURATED_INFINITE_SCROLL_PACKAGES.filterTo(linkedSetOf()) { pkg ->
            pkg.isNotBlank() &&
                pkg != selfPackageName &&
                installedPackages.contains(pkg) &&
                !blacklistedPackages.contains(pkg) &&
                !AppPolicyRegistry.isImmune(pkg)
        }
    }

    /**
     * Queries PackageManager for currently installed packages matching [CURATED_INFINITE_SCROLL_PACKAGES].
     */
    fun resolveInstalledRecommendedPackages(
        context: Context,
        blacklistedPackages: Set<String> = emptySet()
    ): Set<String> {
        val appContext = context.applicationContext ?: context
        val pm = appContext.packageManager ?: return emptySet()
        val installed = linkedSetOf<String>()
        for (pkg in CURATED_INFINITE_SCROLL_PACKAGES) {
            if (isPackageInstalled(pm, pkg)) {
                installed.add(pkg)
            }
        }
        return filterRecommendedPackages(
            installedPackages = installed,
            selfPackageName = appContext.packageName,
            blacklistedPackages = blacklistedPackages
        )
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking package installation status for %s", packageName)
            false
        }
    }
}
