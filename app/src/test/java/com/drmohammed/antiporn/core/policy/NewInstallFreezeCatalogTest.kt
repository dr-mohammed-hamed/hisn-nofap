package com.drmohammed.antiporn.core.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewInstallFreezeCatalogTest {

    @Test
    fun parsePackageInput_acceptsValidPackageNameAndNormalizesCase() {
        assertEquals("com.instagram.android", NewInstallFreezeCatalog.parsePackageInput("  Com.Instagram.Android  "))
        assertEquals("org.torproject.android", NewInstallFreezeCatalog.parsePackageInput("org.torproject.android"))
    }

    @Test
    fun parsePackageInput_extractsPackageIdFromGooglePlayStoreUrl() {
        val url = "https://play.google.com/store/apps/details?id=com.instagram.android&hl=en&gl=US"
        assertEquals("com.instagram.android", NewInstallFreezeCatalog.parsePackageInput(url))

        val shortUrl = "https://play.google.com/store/apps/details?id=com.tinder"
        assertEquals("com.tinder", NewInstallFreezeCatalog.parsePackageInput(shortUrl))
    }

    @Test
    fun parsePackageInput_rejectsInvalidStringsSpacesAndSingleSegmentNames() {
        assertNull(NewInstallFreezeCatalog.parsePackageInput(""))
        assertNull(NewInstallFreezeCatalog.parsePackageInput("   "))
        assertNull(NewInstallFreezeCatalog.parsePackageInput("instagram"))
        assertNull(NewInstallFreezeCatalog.parsePackageInput("com.invalid app"))
        assertNull(NewInstallFreezeCatalog.parsePackageInput("https://example.com/no-id"))
    }

    @Test
    fun matchesAnyCategory_matchesProxyBrowsersDatingAndVpnApps() {
        val categories = setOf(
            NewInstallFreezeCatalog.CAT_PROXY_BROWSERS,
            NewInstallFreezeCatalog.CAT_ADULT_DATING,
            NewInstallFreezeCatalog.CAT_VPN
        )
        assertTrue(NewInstallFreezeCatalog.matchesAnyCategory("org.mozilla.firefox", categories))
        assertTrue(NewInstallFreezeCatalog.matchesAnyCategory("com.tinder", categories))
        assertTrue(NewInstallFreezeCatalog.matchesAnyCategory("ch.protonvpn.android", categories))
        assertFalse(NewInstallFreezeCatalog.matchesAnyCategory("com.google.android.calculator", categories))
    }

    @Test
    fun searchCatalog_findsAppsByDisplayNameAndPackageName() {
        val byName = NewInstallFreezeCatalog.searchCatalog("Proton")
        assertTrue(byName.any { it.packageName == "ch.protonvpn.android" })

        val byPkg = NewInstallFreezeCatalog.searchCatalog("org.mozilla.firefox")
        assertTrue(byPkg.any { it.packageName == "org.mozilla.firefox" })
    }
}
