package com.drmohammed.antiporn.ui.control

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfControlViewModelHubSummaryTest {

    private val testStrings = SelfControlViewModel.HubSummaryStrings(
        enabled = "Enabled",
        disabled = "Disabled",
        preview = "Preview",
        previewDraft = "Preview draft",
        savedPendingPermission = "Saved · pending perm",
        sensitivityStrict = "Strict",
        sensitivityBalanced = "Balanced",
        sensitivityQuiet = "Quiet",
        webActive = { dns, count -> "$dns ($count)" },
        appsCounts = { frozen, timed -> "F:$frozen T:$timed" },
        fortressesCounts = { total, active -> "Fort:$total/$active" },
        curfewActive = { start, end -> "$start-$end" },
        waqfaActive = { apps -> "Waqfa:$apps" },
        pageShieldActive = { pages -> "Pages:$pages" },
        wordShieldActive = { words -> "Words:$words" },
        aiShieldActive = { sens -> "AI:$sens" }
    )

    private val emptySnapshot = ActiveModesSnapshot(
        isNightCurfewActive = false,
        isNightCurfewWindowActiveNow = false,
        isNightCurfewOverriddenForWindow = false,
        nightCurfewWindowEndWallMs = 0L,
        activeFortress = null
    )

    @Test
    fun `preview mode replaces active labels with preview or preview draft`() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = true,
            isScreenAiEnabledGlobally = false,
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
        )
        val summaries = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = emptySnapshot,
            strings = testStrings,
            isDeviceOwner = false
        )
        assertEquals("Preview draft", summaries.webFilterSummary)
        assertEquals("Preview draft", summaries.curfewSummary)
        assertEquals("Preview", summaries.aiShieldSummary)
        assertEquals("Preview", summaries.appManagerSummary)
    }

    @Test
    fun `saved shields without permissions show saved pending permission`() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.app.a")),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    "com.app.b" to AppPageShieldPolicy(
                        packageName = "com.app.b",
                        enabledPageIds = setOf("reels")
                    )
                )
            ),
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("bad"))
        )
        val pending = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = emptySnapshot,
            strings = testStrings,
            isDeviceOwner = true,
            isA11yBound = false,
            isA11yEnabledInSettings = false,
            isStandbyHealthy = false,
            canWriteSecureSettings = false,
            hasUsageStats = false
        )
        assertEquals("Saved · pending perm", pending.waqfaSummary)
        assertEquals("Saved · pending perm", pending.pageShieldSummary)
        assertEquals("Saved · pending perm", pending.wordShieldSummary)

        val active = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = emptySnapshot,
            strings = testStrings,
            isDeviceOwner = true,
            isA11yBound = true,
            isA11yEnabledInSettings = true,
            isStandbyHealthy = false,
            canWriteSecureSettings = false,
            hasUsageStats = true
        )
        assertEquals("Waqfa:1", active.waqfaSummary)
        assertEquals("Pages:1", active.pageShieldSummary)
        assertEquals("Words:1", active.wordShieldSummary)
    }
}
