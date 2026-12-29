package com.drmohammed.antiporn.pageshield

import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.ui.PageShieldAppListResolver
import org.junit.Assert.assertEquals
import org.junit.Test

class PageShieldAppListResolverTest {

    @Test
    fun sortApps_nullInstalled_preservesCanonicalOrder() {
        val apps = PageShieldRegistry.registeredApps
        val result = PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = null,
            isRemote = false
        )
        assertEquals(apps.map { it.packageName }, result.map { it.packageName })
    }

    @Test
    fun sortApps_emptyInstalled_preservesCanonicalOrder() {
        val apps = PageShieldRegistry.registeredApps
        val result = PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = emptySet(),
            isRemote = false
        )
        assertEquals(apps.map { it.packageName }, result.map { it.packageName })
    }

    @Test
    fun sortApps_localWithInstagramInstalled_movesInstagramFirst() {
        val apps = PageShieldRegistry.registeredApps
        val result = PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = setOf(PageShieldRegistry.PACKAGE_INSTAGRAM),
            isRemote = false
        )
        assertEquals(PageShieldRegistry.PACKAGE_INSTAGRAM, result.first().packageName)
        assertEquals(apps.size, result.size)
    }

    @Test
    fun sortApps_remoteMode_preservesCanonicalOrder() {
        val apps = PageShieldRegistry.registeredApps
        val result = PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = setOf(PageShieldRegistry.PACKAGE_INSTAGRAM),
            isRemote = true
        )
        assertEquals(apps.map { it.packageName }, result.map { it.packageName })
    }
}
