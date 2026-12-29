package com.drmohammed.antiporn.pageshield.ui

import android.content.pm.PackageManager
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.registry.ProtectedAppDefinition
import timber.log.Timber

object PageShieldAppListResolver {

    private const val TAG = "PageShieldAppList"

    fun resolveInstalledPackages(packageManager: PackageManager): Set<String> {
        val installed = mutableSetOf<String>()
        for (app in PageShieldRegistry.registeredApps) {
            val candidates = if (app.packageName == PageShieldRegistry.PACKAGE_TIKTOK) {
                listOf(PageShieldRegistry.PACKAGE_TIKTOK, PageShieldRegistry.PACKAGE_TIKTOK_TRILL)
            } else {
                listOf(app.packageName)
            }
            val isPresent = candidates.any { pkg ->
                try {
                    packageManager.getApplicationInfo(pkg, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed checking installed state for %s", pkg)
                    false
                }
            }
            if (isPresent) installed.add(app.packageName)
        }
        return installed
    }

    /**
     * In local mode: installed apps first (preserving registry order within each group).
     * In remote mode: preserve canonical registry order (we do not inspect guardian's device).
     */
    fun sortApps(
        apps: List<ProtectedAppDefinition>,
        installedPackages: Set<String>,
        isRemote: Boolean
    ): List<ProtectedAppDefinition> {
        if (isRemote || installedPackages.isEmpty()) return apps
        val (installed, uninstalled) = apps.partition { it.packageName in installedPackages }
        return installed + uninstalled
    }
}
