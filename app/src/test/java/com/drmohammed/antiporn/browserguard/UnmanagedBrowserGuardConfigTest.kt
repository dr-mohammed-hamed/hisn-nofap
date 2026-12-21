package com.drmohammed.antiporn.browserguard

import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnmanagedBrowserGuardConfigTest {

    @Test
    fun defaultConfig_usesExitHomeAndIsActiveWhenCustomBlockedUrlsAndNoVpn() {
        val config = UnmanagedBrowserGuardConfig()
        assertTrue(config.isEnabled)
        assertEquals(UnmanagedBrowserReaction.EXIT_HOME, config.defaultReaction)
        assertTrue(config.needsAccessibilityFor("mark.via.gp"))

        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com"),
            unmanagedBrowserGuardConfig = config
        )
        assertTrue(config.isEffectivelyActiveForUrlGuard(policy))
    }

    @Test
    fun isEffectivelyActiveForUrlGuard_returnsFalseWhenFullSystemVpnEnabled() {
        val config = UnmanagedBrowserGuardConfig()
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = true,
            customBlockedUrls = setOf("reddit.com"),
            unmanagedBrowserGuardConfig = config
        )
        assertFalse(config.isEffectivelyActiveForUrlGuard(policy))
    }

    @Test
    fun jsonAndMapRoundTrip_preservesPerBrowserOverridesAndHandlesUnknownEnumSafely() {
        val original = UnmanagedBrowserGuardConfig(
            isEnabled = true,
            defaultReaction = UnmanagedBrowserReaction.BACK_THEN_HOME,
            perBrowserReactions = mapOf(
                "mark.via.gp" to UnmanagedBrowserReaction.SUSPEND_BROWSER,
                "   " to UnmanagedBrowserReaction.ALLOW_UNRESTRICTED
            )
        )

        val fromMap = UnmanagedBrowserGuardConfig.fromMap(original.toMap())
        assertEquals(original.normalized(), fromMap)
        assertEquals(UnmanagedBrowserReaction.SUSPEND_BROWSER, fromMap.reactionFor("mark.via.gp"))
        assertEquals(UnmanagedBrowserReaction.BACK_THEN_HOME, fromMap.reactionFor("net.quetta.browser"))
        assertFalse(fromMap.needsAccessibilityFor("mark.via.gp"))

        val fromJson = UnmanagedBrowserGuardConfig.fromJson(original.toJson())
        assertEquals(original.normalized(), fromJson)

        val unknownJson = JSONObject()
            .put("isEnabled", true)
            .put("defaultReaction", "UNKNOWN_VALUE")
            .put("perBrowserReactions", JSONObject().put("mark.via.gp", "NOT_REAL"))
        val safeParsed = UnmanagedBrowserGuardConfig.fromJson(unknownJson)
        assertEquals(UnmanagedBrowserReaction.EXIT_HOME, safeParsed.defaultReaction)
        assertEquals(UnmanagedBrowserReaction.EXIT_HOME, safeParsed.reactionFor("mark.via.gp"))
    }

    @Test
    fun evaluator_blocksYoutubeInBothBlocklistAndWhitelistOnlyModes() {
        val blocklistPolicy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            customBlockedUrls = setOf("youtube.com", "play.google.com")
        )
        val blocklistEval = com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator(blocklistPolicy)
        assertTrue(
            blocklistEval.evaluate("youtube.com") is
                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator.EvaluationResult.Blocked
        )
        assertTrue(
            blocklistEval.evaluate("play.google.com") is
                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator.EvaluationResult.Blocked
        )

        val whitelistPolicy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customAllowedUrls = setOf("wikipedia.org")
        )
        val whitelistEval = com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator(whitelistPolicy)
        assertTrue(
            whitelistEval.evaluate("youtube.com") is
                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator.EvaluationResult.Blocked
        )
        assertTrue(
            whitelistEval.evaluate("wikipedia.org") is
                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlEvaluator.EvaluationResult.Allowed
        )
    }
}
