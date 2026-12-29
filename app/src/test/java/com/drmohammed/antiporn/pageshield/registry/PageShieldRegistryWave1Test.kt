package com.drmohammed.antiporn.pageshield.registry

import com.drmohammed.antiporn.pageshield.rules.PageShieldRuleCompiler
import com.drmohammed.antiporn.pageshield.rules.RuleSourceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class PageShieldRegistryWave1Test {

    @Test
    fun registeredApps_contains6AppsAnd14UniquePages() {
        val apps = PageShieldRegistry.registeredApps
        assertEquals(6, apps.size)
        val allPages = apps.flatMap { it.pages }
        assertEquals(14, allPages.size)
        assertEquals(14, allPages.map { it.pageId }.toSet().size)
    }

    @Test
    fun canonicalPackageName_andAliases_mapWhatsAppBusinessAndTikTokTrill() {
        assertEquals(
            PageShieldRegistry.PACKAGE_WHATSAPP,
            PageShieldRegistry.canonicalPackageName(PageShieldRegistry.PACKAGE_WHATSAPP_BUSINESS)
        )
        assertNotNull(PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_WHATSAPP_BUSINESS))
        assertEquals(
            PageShieldRegistry.PACKAGE_TIKTOK,
            PageShieldRegistry.canonicalPackageName(PageShieldRegistry.PACKAGE_TIKTOK_TRILL)
        )
        assertNotNull(PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_TIKTOK_TRILL))
    }

    @Test
    fun bundledRulesAsset_has100PercentParityWithRegistryPageIds() {
        val candidates = listOf(
            File("src/main/assets/page_shield_rules.json"),
            File("app/src/main/assets/page_shield_rules.json")
        )
        val assetFile = candidates.firstOrNull { it.exists() }
            ?: error("page_shield_rules.json not found")
        val compiled = requireNotNull(
            PageShieldRuleCompiler.compilePayload(assetFile.readText(Charsets.UTF_8), RuleSourceTier.BUNDLED_ASSET)
        )
        val registryPageIds = PageShieldRegistry.registeredApps.flatMap { it.pages }.map { it.pageId }.toSet()
        assertEquals(registryPageIds, compiled.strategiesByPageId.keys)
    }
}
