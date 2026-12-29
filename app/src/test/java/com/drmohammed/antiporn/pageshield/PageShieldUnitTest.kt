package com.drmohammed.antiporn.pageshield

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.ActivityClassStrategy
import com.drmohammed.antiporn.pageshield.registry.CompositePageStrategy
import com.drmohammed.antiporn.pageshield.registry.PageDetectorStrategy
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.registry.StrategyOperator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageShieldUnitTest {

    @Test
    fun testDefaultPageShieldConfig() {
        val config = PageShieldConfig()
        assertFalse(config.isEnabled)
        assertTrue(config.appPolicies.isEmpty())
        assertTrue(config.getTargetPackages().isEmpty())
        assertFalse(config.hasActiveRulesForPackage(PageShieldRegistry.PACKAGE_YOUTUBE))
    }

    @Test
    fun testAppPageShieldPolicySerialization() {
        val policy = AppPageShieldPolicy(
            packageName = "com.google.android.youtube",
            enabledPageIds = setOf("youtube_shorts"),
            reaction = PageShieldReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 25
        )

        val map = policy.toMap()
        val restoredFromMap = AppPageShieldPolicy.fromMap(map)
        assertNotNull(restoredFromMap)
        assertEquals(policy.packageName, restoredFromMap?.packageName)
        assertEquals(policy.enabledPageIds, restoredFromMap?.enabledPageIds)
        assertEquals(policy.reaction, restoredFromMap?.reaction)
        assertEquals(policy.freezeDurationMinutes, restoredFromMap?.freezeDurationMinutes)

        val json = policy.toJson()
        val restoredFromJson = AppPageShieldPolicy.fromJson(json)
        assertNotNull(restoredFromJson)
        assertEquals(policy.packageName, restoredFromJson?.packageName)
        assertEquals(policy.enabledPageIds, restoredFromJson?.enabledPageIds)
        assertEquals(policy.reaction, restoredFromJson?.reaction)
        assertEquals(policy.freezeDurationMinutes, restoredFromJson?.freezeDurationMinutes)
    }

    @Test
    fun testPageShieldConfigRoundtrip() {
        val appPolicy = AppPageShieldPolicy(
            packageName = "com.google.android.youtube",
            enabledPageIds = setOf("youtube_shorts"),
            reaction = PageShieldReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 30
        )
        val config = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(appPolicy.packageName to appPolicy)
        )

        val json = config.toJson()
        val restored = PageShieldConfig.fromJson(json)

        assertTrue(restored.isEnabled)
        assertEquals(1, restored.appPolicies.size)
        assertTrue(restored.hasActiveRulesForPackage("com.google.android.youtube"))
        assertEquals(setOf("com.google.android.youtube"), restored.getTargetPackages())

        val restoredPolicy = restored.appPolicies["com.google.android.youtube"]
        assertNotNull(restoredPolicy)
        assertEquals(PageShieldReaction.EXIT_AND_FREEZE, restoredPolicy?.reaction)
        assertEquals(30, restoredPolicy?.freezeDurationMinutes)
    }

    @Test
    fun testDevicePolicyBundleBackwardCompatibility() {
        // An old JSON representation without pageShieldConfig
        val legacyJsonStr = """
            {
                "version": 1,
                "isCurfewEnabled": false,
                "dnsHost": "family.cloudflare-dns.com"
            }
        """.trimIndent()

        val parsed = DevicePolicyBundle.fromJson(legacyJsonStr)
        assertNotNull(parsed)
        assertFalse(parsed.pageShieldConfig.isEnabled)
        assertTrue(parsed.pageShieldConfig.appPolicies.isEmpty())
        assertTrue(parsed.selfControlPageShieldAllowed)

        // Explicit false in JSON must still be honored
        val explicitFalseParsed = DevicePolicyBundle.fromJson("""{"selfControlPageShieldAllowed": false}""")
        assertFalse(explicitFalseParsed.selfControlPageShieldAllowed)

        // Bundle roundtrip with active PageShieldConfig
        val activePolicy = AppPageShieldPolicy(
            packageName = PageShieldRegistry.PACKAGE_YOUTUBE,
            enabledPageIds = setOf(PageShieldRegistry.PAGE_YOUTUBE_SHORTS),
            reaction = PageShieldReaction.EXIT_ONLY
        )
        val activeConfig = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(PageShieldRegistry.PACKAGE_YOUTUBE to activePolicy)
        )
        val bundleWithShield = parsed.copy(
            pageShieldConfig = activeConfig,
            selfControlPageShieldAllowed = true
        )

        val roundtripJson = bundleWithShield.toJson()
        val roundtripRestored = DevicePolicyBundle.fromJson(roundtripJson)

        assertTrue(roundtripRestored.pageShieldConfig.isEnabled)
        assertTrue(roundtripRestored.selfControlPageShieldAllowed)
        assertTrue(roundtripRestored.pageShieldConfig.hasActiveRulesForPackage(PageShieldRegistry.PACKAGE_YOUTUBE))
    }

    @Test
    fun testPageShieldRegistryOpenClosed() {
        val ytApp = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_YOUTUBE)
        assertNotNull(ytApp)
        assertEquals(PageShieldRegistry.PACKAGE_YOUTUBE, ytApp?.packageName)

        val shortsPage = PageShieldRegistry.findPage(
            PageShieldRegistry.PACKAGE_YOUTUBE,
            PageShieldRegistry.PAGE_YOUTUBE_SHORTS
        )
        assertNotNull(shortsPage)
        assertEquals(PageShieldRegistry.PAGE_YOUTUBE_SHORTS, shortsPage?.pageId)

        // Facebook App & Reels verification
        val fbApp = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_FACEBOOK)
        assertNotNull(fbApp)
        assertEquals(PageShieldRegistry.PACKAGE_FACEBOOK, fbApp?.packageName)

        val reelsPage = PageShieldRegistry.findPage(
            PageShieldRegistry.PACKAGE_FACEBOOK,
            PageShieldRegistry.PAGE_FACEBOOK_REELS
        )
        assertNotNull(reelsPage)
        assertEquals(PageShieldRegistry.PAGE_FACEBOOK_REELS, reelsPage?.pageId)
        assertTrue(PageShieldRegistry.registeredApps.size >= 2)

        // Non-registered package should safely return null
        assertNull(PageShieldRegistry.findApp("com.unregistered.app"))
        assertNull(PageShieldRegistry.findPage("com.unregistered.app", "any_page"))

        // TikTok global and MENA (trill) packages both resolve For You & LIVE, with ALL strategy on For You
        val tiktokGlobal = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_TIKTOK)
        val tiktokTrill = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_TIKTOK_TRILL)
        assertNotNull(tiktokGlobal)
        assertNotNull(tiktokTrill)
        val fypGlobal = PageShieldRegistry.findPage(PageShieldRegistry.PACKAGE_TIKTOK, PageShieldRegistry.PAGE_TIKTOK_FOR_YOU)
        val fypTrill = PageShieldRegistry.findPage(PageShieldRegistry.PACKAGE_TIKTOK_TRILL, PageShieldRegistry.PAGE_TIKTOK_FOR_YOU)
        assertNotNull(fypGlobal)
        assertNotNull(fypTrill)
        assertNotNull(PageShieldRegistry.findPage(PageShieldRegistry.PACKAGE_TIKTOK_TRILL, PageShieldRegistry.PAGE_TIKTOK_LIVE))
        assertEquals(StrategyOperator.ALL, (fypGlobal?.detectorStrategy as? CompositePageStrategy)?.operator)
        assertEquals(StrategyOperator.ALL, (fypTrill?.detectorStrategy as? CompositePageStrategy)?.operator)

        val tiktokConfig = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                PageShieldRegistry.PACKAGE_TIKTOK to AppPageShieldPolicy(
                    packageName = PageShieldRegistry.PACKAGE_TIKTOK,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_TIKTOK_FOR_YOU)
                )
            )
        )
        assertTrue(tiktokConfig.hasActiveRulesForPackage(PageShieldRegistry.PACKAGE_TIKTOK_TRILL))
        assertTrue(PageShieldRegistry.PACKAGE_TIKTOK_TRILL in tiktokConfig.getTargetPackages())
    }

    @Test
    fun testCompositePageStrategy() {
        val trueStrategy = object : PageDetectorStrategy {
            override fun isPageDetected(service: AccessibilityService, event: AccessibilityEvent?, screenWidth: Int, screenHeight: Int): Boolean = true
        }
        val falseStrategy = object : PageDetectorStrategy {
            override fun isPageDetected(service: AccessibilityService, event: AccessibilityEvent?, screenWidth: Int, screenHeight: Int): Boolean = false
        }

        // Dummy service and event are not touched by these stub strategies
        @Suppress("CAST_NEVER_SUCCEEDS")
        val dummyService = null as? AccessibilityService ?: run {
            // Using reflection or simple mock-less stub
            val anyComposite = CompositePageStrategy(trueStrategy, falseStrategy, StrategyOperator.ANY)
            val allComposite = CompositePageStrategy(trueStrategy, falseStrategy, StrategyOperator.ALL)
            val excludeComposite = CompositePageStrategy(trueStrategy, falseStrategy, StrategyOperator.EXCLUDE)

            // When testing strategy logic, verify operator truth tables
            assertTrue(anyComposite.isPageDetected(fakeService(), null, 1080, 2400))
            assertFalse(allComposite.isPageDetected(fakeService(), null, 1080, 2400))
            assertTrue(excludeComposite.isPageDetected(fakeService(), null, 1080, 2400))
        }
    }

    @Test
    fun testAppPageShieldPolicyValidationBounds() {
        // Valid duration within [1, 1440]
        val valid = AppPageShieldPolicy(
            packageName = "com.example.app",
            freezeDurationMinutes = 60
        )
        assertEquals(60, valid.freezeDurationMinutes)

        // Lower boundary
        val min = AppPageShieldPolicy(
            packageName = "com.example.app",
            freezeDurationMinutes = 1
        )
        assertEquals(1, min.freezeDurationMinutes)

        // Upper boundary
        val max = AppPageShieldPolicy(
            packageName = "com.example.app",
            freezeDurationMinutes = 1440
        )
        assertEquals(1440, max.freezeDurationMinutes)
    }

    @Test
    fun testSelfControlSectionPageShieldGate() {
        val allowedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            isSelfControlAllowed = true,
            selfControlPageShieldAllowed = true
        )
        val deniedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            isSelfControlAllowed = true,
            selfControlPageShieldAllowed = false
        )

        val allowed = com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry.isSectionPermitted(
            policy = allowedPolicy,
            section = com.drmohammed.antiporn.ui.control.gate.SelfControlSection.PAGE_SHIELD
        )
        val denied = com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry.isSectionPermitted(
            policy = deniedPolicy,
            section = com.drmohammed.antiporn.ui.control.gate.SelfControlSection.PAGE_SHIELD
        )

        assertTrue(allowed)
        assertFalse(denied)
    }

    @Test
    fun testInstagramAndTikTokRegisteredInPageShieldRegistry() {
        val igApp = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_INSTAGRAM)
        assertNotNull(igApp)
        assertEquals(3, igApp?.pages?.size)
        assertNotNull(
            PageShieldRegistry.findPage(
                PageShieldRegistry.PACKAGE_INSTAGRAM,
                PageShieldRegistry.PAGE_INSTAGRAM_REELS
            )
        )
        assertNotNull(
            PageShieldRegistry.findPage(
                PageShieldRegistry.PACKAGE_INSTAGRAM,
                PageShieldRegistry.PAGE_INSTAGRAM_EXPLORE
            )
        )

        val tiktokApp = PageShieldRegistry.findApp(PageShieldRegistry.PACKAGE_TIKTOK)
        assertNotNull(tiktokApp)
        assertEquals(2, tiktokApp?.pages?.size)
        assertNotNull(
            PageShieldRegistry.findPage(
                PageShieldRegistry.PACKAGE_TIKTOK,
                PageShieldRegistry.PAGE_TIKTOK_FOR_YOU
            )
        )
        assertNotNull(
            PageShieldRegistry.findPage(
                PageShieldRegistry.PACKAGE_TIKTOK,
                PageShieldRegistry.PAGE_TIKTOK_LIVE
            )
        )
        assertEquals(6, PageShieldRegistry.registeredApps.size)
    }

    @Test
    fun validateFreezeDuration_blankOrOutOfRange_blocksSave() {
        val pkg = PageShieldRegistry.PACKAGE_YOUTUBE
        val config = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                pkg to AppPageShieldPolicy(
                    packageName = pkg,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_YOUTUBE_SHORTS),
                    reaction = PageShieldReaction.EXIT_AND_FREEZE,
                    freezeDurationMinutes = 15
                )
            )
        )

        // Blank, zero, negative, non-numeric, and >1440 inputs must be rejected
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes(""))
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("   "))
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("0"))
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("-5"))
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("1441"))
        assertNull(com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("abc"))

        // Boundary valid values must be accepted
        assertEquals(1, com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("1"))
        assertEquals(1440, com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.parseValidMinutes("1440"))

        // Save must be blocked when EXIT_AND_FREEZE app has invalid freeze duration
        val invalidMap = com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation
            .recordInvalidRawInput(emptyMap(), pkg, "9999")
        assertEquals(mapOf(pkg to "9999"), invalidMap)
        assertFalse(
            com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.canSave(
                config = config,
                invalidFreezeDurationInputs = invalidMap
            )
        )
        assertTrue(
            com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsUiState(
                config = config,
                invalidFreezeDurationInputs = invalidMap
            ).hasValidationErrors
        )

        // Blank raw text is also preserved verbatim and blocks save
        val blankMap = com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation
            .recordInvalidRawInput(emptyMap(), pkg, "")
        assertEquals(mapOf(pkg to ""), blankMap)
        assertFalse(
            com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.canSave(
                config = config,
                invalidFreezeDurationInputs = blankMap
            )
        )

        // Save is allowed again when error is cleared or reaction is EXIT_ONLY
        val clearedMap = com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation
            .clearForPackage(invalidMap, pkg)
        assertTrue(clearedMap.isEmpty())
        assertTrue(
            com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.canSave(
                config = config,
                invalidFreezeDurationInputs = clearedMap
            )
        )
        val exitOnlyConfig = config.copy(
            appPolicies = mapOf(
                pkg to config.appPolicies.getValue(pkg).copy(reaction = PageShieldReaction.EXIT_ONLY)
            )
        )
        assertTrue(
            com.drmohammed.antiporn.pageshield.ui.PageShieldFreezeValidation.canSave(
                config = exitOnlyConfig,
                invalidFreezeDurationInputs = invalidMap
            )
        )
        assertFalse(
            com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsUiState(
                config = exitOnlyConfig,
                invalidFreezeDurationInputs = invalidMap
            ).hasValidationErrors
        )
    }

    @Test
    fun testPolicyDiff_detectsDisableRemovedPageDowngradedReactionAndShorterFreeze() {
        val pkg = PageShieldRegistry.PACKAGE_YOUTUBE
        val initial = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                pkg to AppPageShieldPolicy(
                    packageName = pkg,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_YOUTUBE_SHORTS),
                    reaction = PageShieldReaction.EXIT_AND_FREEZE,
                    freezeDurationMinutes = 30
                )
            )
        )
        val diff = com.drmohammed.antiporn.pageshield.model.PageShieldPolicyDiff

        // Disabling shield
        assertTrue(diff.isWeakened(initial, initial.copy(isEnabled = false)))
        // Removing app policy
        assertTrue(diff.isWeakened(initial, initial.copy(appPolicies = emptyMap())))
        // Removing enabled page
        assertTrue(
            diff.isWeakened(
                initial,
                initial.copy(
                    appPolicies = mapOf(
                        pkg to initial.appPolicies.getValue(pkg).copy(enabledPageIds = emptySet())
                    )
                )
            )
        )
        // Downgrading reaction EXIT_AND_FREEZE -> EXIT_ONLY
        assertTrue(
            diff.isWeakened(
                initial,
                initial.copy(
                    appPolicies = mapOf(
                        pkg to initial.appPolicies.getValue(pkg).copy(reaction = PageShieldReaction.EXIT_ONLY)
                    )
                )
            )
        )
        // Shortening freeze duration
        assertTrue(
            diff.isWeakened(
                initial,
                initial.copy(
                    appPolicies = mapOf(
                        pkg to initial.appPolicies.getValue(pkg).copy(freezeDurationMinutes = 15)
                    )
                )
            )
        )
    }

    @Test
    fun testPolicyDiff_returnsFalseWhenStrengthenedOrUnchanged() {
        val pkg = PageShieldRegistry.PACKAGE_YOUTUBE
        val initial = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                pkg to AppPageShieldPolicy(
                    packageName = pkg,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_YOUTUBE_SHORTS),
                    reaction = PageShieldReaction.EXIT_ONLY,
                    freezeDurationMinutes = 15
                )
            )
        )
        val diff = com.drmohammed.antiporn.pageshield.model.PageShieldPolicyDiff

        // Unchanged
        assertFalse(diff.isWeakened(initial, initial))
        // Upgraded reaction
        val upgraded = initial.copy(
            appPolicies = mapOf(
                pkg to initial.appPolicies.getValue(pkg).copy(
                    reaction = PageShieldReaction.EXIT_AND_FREEZE,
                    freezeDurationMinutes = 30
                )
            )
        )
        assertFalse(diff.isWeakened(initial, upgraded))
        // Longer freeze duration
        val longerFreeze = upgraded.copy(
            appPolicies = mapOf(
                pkg to upgraded.appPolicies.getValue(pkg).copy(freezeDurationMinutes = 60)
            )
        )
        assertFalse(diff.isWeakened(upgraded, longerFreeze))
    }

    @Test
    fun testPolicyDiff_handlesTikTokTrillAliasWithoutFalseWeakening() {
        val initial = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                PageShieldRegistry.PACKAGE_TIKTOK_TRILL to AppPageShieldPolicy(
                    packageName = PageShieldRegistry.PACKAGE_TIKTOK_TRILL,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_TIKTOK_FOR_YOU),
                    reaction = PageShieldReaction.EXIT_AND_FREEZE,
                    freezeDurationMinutes = 15
                )
            )
        )
        val canonicalDraft = PageShieldConfig(
            isEnabled = true,
            appPolicies = mapOf(
                PageShieldRegistry.PACKAGE_TIKTOK to AppPageShieldPolicy(
                    packageName = PageShieldRegistry.PACKAGE_TIKTOK,
                    enabledPageIds = setOf(PageShieldRegistry.PAGE_TIKTOK_FOR_YOU),
                    reaction = PageShieldReaction.EXIT_AND_FREEZE,
                    freezeDurationMinutes = 15
                )
            )
        )
        assertFalse(
            com.drmohammed.antiporn.pageshield.model.PageShieldPolicyDiff.isWeakened(
                initial,
                canonicalDraft
            )
        )
        // Reverse direction: canonical initial vs legacy trill draft must also match
        assertFalse(
            com.drmohammed.antiporn.pageshield.model.PageShieldPolicyDiff.isWeakened(
                canonicalDraft,
                initial
            )
        )
    }

    @Test
    fun testVisibleBoundsRatio_rejectsExtremeOverflowingBounds() {
        val result = com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext.meetsVisibleBoundsRatio(
            left = Int.MAX_VALUE,
            top = 0,
            right = -100,
            bottom = 2400,
            screenWidth = 1080,
            screenHeight = 2400,
            minWidthRatio = 0.80f,
            minHeightRatio = 0.60f
        )
        assertFalse(result)
    }

    @Test
    fun testVisibleBoundsRatio_rejectsOffscreenNegativeOffsetNode() {
        val result = com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext.meetsVisibleBoundsRatio(
            left = -3240,
            top = 97,
            right = -2160,
            bottom = 2200,
            screenWidth = 1080,
            screenHeight = 2400,
            minWidthRatio = 0.80f,
            minHeightRatio = 0.60f
        )
        assertFalse(result)
    }

    @Test
    fun testVisibleBoundsRatio_acceptsFullScreenNode() {
        val result = com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext.meetsVisibleBoundsRatio(
            left = 0,
            top = 100,
            right = 1080,
            bottom = 2200,
            screenWidth = 1080,
            screenHeight = 2400,
            minWidthRatio = 0.80f,
            minHeightRatio = 0.60f
        )
        assertTrue(result)
    }

    @Test
    fun testVisibleBoundsRatio_rejectsPipMiniPlayer() {
        val result = com.drmohammed.antiporn.pageshield.registry.PageEvaluationContext.meetsVisibleBoundsRatio(
            left = 600,
            top = 1600,
            right = 1050,
            bottom = 2100,
            screenWidth = 1080,
            screenHeight = 2400,
            minWidthRatio = 0.80f,
            minHeightRatio = 0.60f
        )
        assertFalse(result)
    }

    @Test
    fun testAppListResolver_sortsInstalledFirstInLocalModeAndPreservesOrderInRemoteMode() {
        val apps = PageShieldRegistry.registeredApps
        val installed = setOf(PageShieldRegistry.PACKAGE_TIKTOK, PageShieldRegistry.PACKAGE_INSTAGRAM)

        val localSorted = com.drmohammed.antiporn.pageshield.ui.PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = installed,
            isRemote = false
        )
        assertEquals(
            listOf(
                PageShieldRegistry.PACKAGE_INSTAGRAM,
                PageShieldRegistry.PACKAGE_TIKTOK,
                PageShieldRegistry.PACKAGE_YOUTUBE,
                PageShieldRegistry.PACKAGE_FACEBOOK,
                PageShieldRegistry.PACKAGE_SNAPCHAT,
                PageShieldRegistry.PACKAGE_WHATSAPP
            ),
            localSorted.map { it.packageName }
        )

        val remoteSorted = com.drmohammed.antiporn.pageshield.ui.PageShieldAppListResolver.sortApps(
            apps = apps,
            installedPackages = installed,
            isRemote = true
        )
        assertEquals(apps.map { it.packageName }, remoteSorted.map { it.packageName })
    }

    private fun fakeService(): AccessibilityService {
        return object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }
    }
}
