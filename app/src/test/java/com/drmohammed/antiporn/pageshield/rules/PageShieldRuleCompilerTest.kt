package com.drmohammed.antiporn.pageshield.rules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PageShieldRuleCompilerTest {

    private fun readBundledAsset(): String {
        val candidates = listOf(
            File("src/main/assets/page_shield_rules.json"),
            File("app/src/main/assets/page_shield_rules.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Bundled page_shield_rules.json not found from cwd=${File(".").absolutePath}")
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun compileBundledAsset_compilesAll14Pages() {
        val compiled = PageShieldRuleCompiler.compilePayload(
            payloadJson = readBundledAsset(),
            sourceTier = RuleSourceTier.BUNDLED_ASSET
        )
        assertNotNull(compiled)
        val ruleSet = requireNotNull(compiled)
        assertEquals(1, ruleSet.schemaVersion)
        assertEquals(1, ruleSet.rulesVersion)
        assertEquals(RuleSourceTier.BUNDLED_ASSET, ruleSet.sourceTier)

        val expectedIds = setOf(
            "youtube_shorts",
            "facebook_reels",
            "facebook_watch",
            "facebook_marketplace",
            "instagram_reels",
            "instagram_explore",
            "instagram_stories",
            "tiktok_for_you",
            "tiktok_live",
            "snapchat_spotlight",
            "snapchat_discover",
            "snapchat_stories",
            "whatsapp_channels",
            "whatsapp_status"
        )
        assertEquals(expectedIds, ruleSet.strategiesByPageId.keys)
    }

    @Test
    fun compilePayload_invalidJsonOrSchemaOrEmptyPages_returnsNull() {
        assertNull(PageShieldRuleCompiler.compilePayload("{not-json", RuleSourceTier.REMOTE_CACHED))
        assertNull(
            PageShieldRuleCompiler.compilePayload(
                """{"schemaVersion":2,"rulesVersion":1,"minAppVersionCode":68,"pages":{}}""",
                RuleSourceTier.REMOTE_CACHED
            )
        )
        assertNull(
            PageShieldRuleCompiler.compilePayload(
                """{"schemaVersion":1,"rulesVersion":1,"minAppVersionCode":68,"pages":{}}""",
                RuleSourceTier.REMOTE_CACHED
            )
        )
    }

    @Test
    fun compilePayload_deeplyNestedComposite_failsSafely() {
        var node = """{"type":"activity","targetClassNames":["MainActivity"]}"""
        repeat(8) {
            node = """{"type":"composite","operator":"ANY","children":[$node]}"""
        }
        val payload = """{"schemaVersion":1,"rulesVersion":1,"minAppVersionCode":68,"pages":{"deep_page":$node}}"""
        val compiled = PageShieldRuleCompiler.compilePayload(payload, RuleSourceTier.REMOTE_CACHED)
        assertTrue(compiled == null || "deep_page" !in compiled.strategiesByPageId)
    }
}
