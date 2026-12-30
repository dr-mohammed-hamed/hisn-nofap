package com.drmohammed.antiporn.banking

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Build
import timber.log.Timber
import java.util.Locale

/**
 * Resolves installed and launchable banking packages from [PackageManager] without holding locks.
 */
internal object BankingLaunchablePackageResolver {

    private const val TAG = "AntiPorn_BankingRegistry"

    private fun queryMainCategoryActivities(
        pm: PackageManager,
        category: String,
        categoryIntentQueryOverride: ((PackageManager, String) -> List<ResolveInfo>)?
    ): List<ResolveInfo> {
        categoryIntentQueryOverride?.let { return it(pm, category) }
        val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(category) }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
    }

    fun resolveLaunchablePackagesFromPm(
        pm: PackageManager,
        candidateCanonicalByLower: Map<String, String>,
        categoryIntentQueryOverride: ((PackageManager, String) -> List<ResolveInfo>)?
    ): Pair<Set<String>, Boolean> {
        val matched = LinkedHashSet<String>()
        var useFallback = false
        try {
            val launcherList = queryMainCategoryActivities(
                pm,
                Intent.CATEGORY_LAUNCHER,
                categoryIntentQueryOverride
            )
            val infoList = queryMainCategoryActivities(
                pm,
                Intent.CATEGORY_INFO,
                categoryIntentQueryOverride
            )
            if (launcherList.isEmpty() && infoList.isEmpty()) {
                useFallback = true
            } else {
                collectMatchingPackages(launcherList, candidateCanonicalByLower, matched)
                collectMatchingPackages(infoList, candidateCanonicalByLower, matched)
                return matched to false
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "queryIntentActivities failed; falling back to per-package launch lookup")
            useFallback = true
        }

        if (!useFallback) return matched to false
        var hadTransientError = false
        for (pkg in candidateCanonicalByLower.values) {
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    matched.add(pkg)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                // Not installed on this device, skip silently
            } catch (e: Exception) {
                hadTransientError = true
                Timber.tag(TAG).w(e, "Error querying launch intent for banking package: $pkg")
            }
        }
        return matched to hadTransientError
    }

    private fun collectMatchingPackages(
        resolveInfos: List<ResolveInfo>,
        candidateCanonicalByLower: Map<String, String>,
        destination: MutableSet<String>
    ) {
        for (resolveInfo in resolveInfos) {
            resolveInfo.activityInfo?.packageName?.lowercase(Locale.ROOT)
                ?.let { candidateCanonicalByLower[it] }
                ?.let { destination.add(it) }
        }
    }

    fun findPrimaryInstalledBankingAppMetadata(
        pm: PackageManager,
        candidateCanonicalByLower: Map<String, String>,
        categoryIntentQueryOverride: ((PackageManager, String) -> List<ResolveInfo>)?
    ): Pair<String, String>? {
        val (installedPackages, _) = resolveLaunchablePackagesFromPm(
            pm,
            candidateCanonicalByLower,
            categoryIntentQueryOverride
        )
        if (installedPackages.isEmpty()) return null

        val candidates = ArrayList<Pair<String, String>>(installedPackages.size)
        for (pkg in installedPackages) {
            try {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                val appName = pm.getApplicationLabel(appInfo)?.toString() ?: pkg
                candidates.add(pkg to appName)
            } catch (_: PackageManager.NameNotFoundException) {
                // Removed between query and lookup
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying metadata for banking package: $pkg")
            }
        }
        return candidates.minWithOrNull(
            compareBy<Pair<String, String>> { it.first != BankingCloakManager.INSTAPAY_PACKAGE }
                .thenBy { it.second }
        )
    }

    fun getInstalledBankingApps(
        pm: PackageManager,
        candidateCanonicalByLower: Map<String, String>,
        categoryIntentQueryOverride: ((PackageManager, String) -> List<ResolveInfo>)?,
        categoryResolver: (String) -> BankingAppCategory
    ): List<InstalledBankingApp> {
        val (installedPackages, _) = resolveLaunchablePackagesFromPm(
            pm,
            candidateCanonicalByLower,
            categoryIntentQueryOverride
        )
        if (installedPackages.isEmpty()) return emptyList()

        val installedApps = ArrayList<InstalledBankingApp>(installedPackages.size)
        for (pkg in installedPackages) {
            try {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                val appName = pm.getApplicationLabel(appInfo)?.toString() ?: pkg
                val icon: Drawable = pm.getApplicationIcon(appInfo)
                installedApps.add(
                    InstalledBankingApp(
                        packageName = pkg,
                        appName = appName,
                        icon = icon,
                        category = categoryResolver(pkg)
                    )
                )
            } catch (_: PackageManager.NameNotFoundException) {
                // Removed between query and lookup
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error querying package info for banking package: $pkg")
            }
        }

        // ترتيب القائمة: إنستاباي في المقدمة، ثم ترتيب أبجدي لباقي البنوك
        return installedApps.sortedWith(
            compareBy<InstalledBankingApp> { it.packageName != BankingCloakManager.INSTAPAY_PACKAGE }
                .thenBy { it.appName }
        )
    }
}
