package com.drmohammed.antiporn.core.policy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewInstallFreezeCatalogTest {

    @After
    fun tearDown() {
        FreezeCatalogStore.resetForTesting()
    }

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

    @Test
    fun parsePlayStoreUrl_extractsPackageFromShareSheetMessage() {
        val shared = "Check out Telegram: https://play.google.com/store/apps/details?id=org.telegram.messenger&hl=ar"
        assertEquals("org.telegram.messenger", NewInstallFreezeCatalog.parsePlayStoreUrl(shared))
    }

    @Test
    fun parsePlayStoreUrl_rejectsNonPlayStoreUrls() {
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("https://evil.example.com/?id=com.foo.bar"))
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("https://evil.example.com/?r=https://play.google.com/store/apps/details?id=com.foo.bar"))
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("https://play.google.com/store/apps/details?hl=en#id=com.foo.bar"))
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("https://play.google.com/store/apps/details?foo-id=com.foo.bar"))
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("https://play.google.com/store/apps/details?id=com.foo.bar-beta"))
        assertNull(NewInstallFreezeCatalog.parsePlayStoreUrl("com.instagram.android"))
    }

    @Test
    fun getCategoryPreviewApps_returnsNonEmptySortedEntries() {
        val preview = NewInstallFreezeCatalog.getCategoryPreviewApps(NewInstallFreezeCatalog.CAT_ADULT_DATING)
        assertTrue(preview.isNotEmpty())
        val tinder = preview.firstOrNull { it.packageName == "com.tinder" }
        assertEquals("Tinder", tinder?.displayName)
    }

    @Test
    fun allCategories_everyPreviewAppHasHumanDisplayName() {
        for (spec in NewInstallFreezeCatalog.CATEGORIES) {
            val preview = NewInstallFreezeCatalog.getCategoryPreviewApps(spec.id)
            assertTrue("Expected non-empty preview for ${spec.id}", preview.isNotEmpty())
            for (entry in preview) {
                assertFalse(
                    "Missing human display name for ${entry.packageName} in ${spec.id}",
                    entry.displayName.equals(entry.packageName, ignoreCase = true)
                )
            }
        }
    }

    @Test
    fun resolveUnifiedBlockedApps_deduplicatesCategoryAndCustomAppsAndPreservesSmartFlags() {
        val result = NewInstallFreezeCatalog.resolveUnifiedBlockedApps(
            frozenCategories = setOf(
                NewInstallFreezeCatalog.CAT_ADULT_DATING,
                NewInstallFreezeCatalog.CAT_VPN
            ),
            customPackages = setOf(
                "com.tinder",
                "com.example.customapp"
            ),
            freezeVpnApps = true,
            freezeUnmanagedBrowsers = false,
            displayNameOverrides = mapOf("com.example.customapp" to "Custom App")
        )

        assertTrue(result.freezeVpnApps)
        assertFalse(result.freezeUnmanagedBrowsers)
        assertEquals(result.apps.size, result.apps.map { it.packageName }.distinct().size)

        val first = result.apps.first()
        assertEquals("com.example.customapp", first.packageName)
        assertEquals("Custom App", first.displayName)
        assertEquals(BlockedAppSource.CUSTOM, first.source)

        val tinder = result.apps.firstOrNull { it.packageName == "com.tinder" }
        assertEquals(BlockedAppSource.CATEGORY, tinder?.source)
        assertEquals(setOf(NewInstallFreezeCatalog.CAT_ADULT_DATING), tinder?.categoryIds)
    }

    @Test
    fun matchesCategory_highRiskPlatforms_matchesTeraBoxAndCloudPlayerVariants() {
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.dubox.drive", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.terabox.android", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.terabox.drive", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.linkbox.plus.android", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.linkbox.app", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("iplayer.and.new.com", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("iplayer.link.mdisk.terabox.com", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.lite.tera.iplayerbox", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertTrue(NewInstallFreezeCatalog.matchesCategory("com.vibecast.vistata", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertFalse(NewInstallFreezeCatalog.matchesCategory("site.qifen.tv_radio", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
        assertFalse(NewInstallFreezeCatalog.matchesCategory("com.google.android.calculator", NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS))
    }

    @Test
    fun popularExtraApps_usesCanonicalKikPackageName() {
        val packages = NewInstallFreezeCatalog.POPULAR_EXTRA_APPS.map { it.packageName }.toSet()
        assertTrue(packages.contains("com.kik.android"))
        assertFalse(packages.contains("kik.android"))
    }

    @Test
    fun resolveUnifiedBlockedApps_separatesExcludedAppsAndPreservesSmartExclusions() {
        val result = NewInstallFreezeCatalog.resolveUnifiedBlockedApps(
            frozenCategories = setOf(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS),
            customPackages = emptySet(),
            freezeVpnApps = true,
            freezeUnmanagedBrowsers = false,
            excludedPackages = setOf("com.dubox.drive", "com.custom.vpn")
        )

        assertFalse(result.apps.any { it.packageName == "com.dubox.drive" })
        val excludedDubox = result.excludedApps.firstOrNull { it.packageName == "com.dubox.drive" }
        assertTrue(excludedDubox != null && excludedDubox.isExcluded)
        val excludedVpn = result.excludedApps.firstOrNull { it.packageName == "com.custom.vpn" }
        assertTrue(excludedVpn != null && excludedVpn.isExcluded && excludedVpn.source == BlockedAppSource.CATEGORY)
    }

    @Test
    fun searchCatalog_matchesArabicNameAndAliasesAfterStoreUpdate() {
        val compiled = CompiledFreezeCatalog(
            catalogVersion = 2,
            minAppVersionCode = 1,
            sourceTier = FreezeCatalogSourceTier.REMOTE_CACHED,
            entries = listOf(
                CatalogAppEntry(
                    packageName = "com.dubox.drive",
                    displayName = "TeraBox",
                    categoryId = NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS,
                    nameAr = "تيرابوكس",
                    aliases = listOf("terabox", "تيرا بوكس", "سحابة"),
                    reasonShort = "مشاركة ملفات"
                )
            ),
            packagesByCategory = mapOf(
                NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS to setOf("com.dubox.drive")
            )
        )
        FreezeCatalogStore.setActiveCatalogForTesting(compiled)

        val byArabicName = NewInstallFreezeCatalog.searchCatalog("تيرابوكس")
        assertTrue(byArabicName.any { it.packageName == "com.dubox.drive" })

        val bySpacedAlias = NewInstallFreezeCatalog.searchCatalog("تيرا بوكس")
        assertTrue(bySpacedAlias.any { it.packageName == "com.dubox.drive" })
    }
}
