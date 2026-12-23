package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.ui.accountability.GuardianPolicyDiffSummarizer.DiffDomain
import com.drmohammed.antiporn.ui.control.SelfControlViewModel
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianPolicyDiffSummarizerTest {

    private val diffStrings = GuardianPolicyDiffSummarizer.DiffStrings(
        domainLabel = { domain ->
            when (domain) {
                DiffDomain.WEB_FILTER -> "Sites & Network"
                DiffDomain.APP_MANAGER -> "App Management"
                DiffDomain.FORTRESSES -> "Fortresses"
                DiffDomain.CURFEW -> "Night Curfew"
                DiffDomain.WAQFA -> "Waqfa System"
                DiffDomain.PAGE_SHIELD -> "Page Shield"
                DiffDomain.WORD_SHIELD -> "Word Shield"
                DiffDomain.AI_SHIELD -> "AI Visual Shield"
                DiffDomain.OTHER_SETTINGS -> "Other Settings"
            }
        },
        moreChanges = { remaining -> "and $remaining more changes" },
        fallback = "The ward modified allowed protection settings."
    )

    private val hubStrings = GuardianPolicyDiffSummarizer.GuardianHubSummaryStrings(
        selfControlStrings = SelfControlViewModel.HubSummaryStrings(
            enabled = "Active",
            disabled = "Off",
            sensitivityStrict = "Strict",
            sensitivityBalanced = "Balanced",
            sensitivityQuiet = "Quiet",
            webActive = { dns, count -> "$dns • $count rules" },
            appsCounts = { frozen, timed -> "$frozen frozen • $timed timed" },
            fortressesCounts = { total, active -> "$total fortresses • $active active" },
            curfewActive = { start, end -> "Active • $start – $end" },
            waqfaActive = { count -> "Active on $count apps" },
            pageShieldActive = { count -> "Active on $count pages" },
            wordShieldActive = { count -> "$count blocked words" },
            aiShieldActive = { sens -> "Active • $sens sensitivity" }
        ),
        permsAll = "Self-control enabled",
        permsOff = "Self-control disabled",
        permsRestricted = { allowed -> "Restricted ($allowed sections allowed)" }
    )

    @Test
    fun summarizeDiffLines_identicalPolicies_returnsEmptyList() {
        val base = DevicePolicyBundle.defaultPolicy()
        val current = base.copy()

        assertTrue(GuardianPolicyDiffSummarizer.detectChangedDomains(base, current).isEmpty())
        assertTrue(GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings).isEmpty())
    }

    @Test
    fun summarizeDiffLines_nullBaseline_returnsFallbackLine() {
        val current = DevicePolicyBundle.defaultPolicy()

        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(
            baseline = null,
            current = current,
            strings = diffStrings
        )

        assertEquals(listOf("The ward modified allowed protection settings."), lines)
    }

    @Test
    fun summarizeDiffLines_twoChangedDomains_returnsExactTwoEntries() {
        val base = DevicePolicyBundle.defaultPolicy()
        val current = base.copy(
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            isCurfewEnabled = true
        )

        val domains = GuardianPolicyDiffSummarizer.detectChangedDomains(base, current)
        assertEquals(listOf(DiffDomain.WEB_FILTER, DiffDomain.CURFEW), domains)

        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(listOf("• Sites & Network", "• Night Curfew"), lines)
    }

    @Test
    fun summarizeDiffLines_fiveChangedDomains_truncatesToThreePlusRemainder() {
        val base = DevicePolicyBundle.defaultPolicy()
        val current = base.copy(
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            customBlacklistPackages = setOf("com.example.bad"),
            fortressesConfig = FortressesConfig.default().upsert(
                FortressProfile(id = "focus", name = "Focus", durationMinutes = 45)
            ),
            isCurfewEnabled = true,
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.social.app"))
        )

        val domains = GuardianPolicyDiffSummarizer.detectChangedDomains(base, current)
        assertEquals(5, domains.size)

        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(
            listOf(
                "• Sites & Network",
                "• App Management",
                "• Fortresses",
                "• and 2 more changes"
            ),
            lines
        )
    }

    @Test
    fun summarizeDiffLines_exactThreeDomains_noRemainderLine() {
        val base = DevicePolicyBundle.defaultPolicy()
        val current = base.copy(
            isScreenAiEnabledGlobally = true,
            pageShieldConfig = PageShieldConfig(isEnabled = true),
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("blocked"))
        )

        val domains = GuardianPolicyDiffSummarizer.detectChangedDomains(base, current)
        assertEquals(
            listOf(DiffDomain.PAGE_SHIELD, DiffDomain.WORD_SHIELD, DiffDomain.AI_SHIELD),
            domains
        )
        assertEquals(
            listOf("• Page Shield", "• Word Shield", "• AI Visual Shield"),
            GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        )
    }

    @Test
    fun detectChangedDomains_otherSettings_detected() {
        val base = DevicePolicyBundle.defaultPolicy()
        val current = base.copy(isDateTimeLocked = !base.isDateTimeLocked)
        assertEquals(
            listOf(DiffDomain.OTHER_SETTINGS),
            GuardianPolicyDiffSummarizer.detectChangedDomains(base, current)
        )
    }

    @Test
    fun buildGuardianHubSummaries_defaultPolicy_disabledWithAllPermissions() {
        val policy = DevicePolicyBundle.defaultPolicy()
        val snapshot = GuardianPolicyDiffSummarizer.activeModesSnapshotFromTelemetry(
            wardActiveFortressId = null,
            wardActiveFortressName = null,
            wardActiveFortressIsEmergency = false,
            wardActiveFortressEndsAtWall = 0L,
            wardIsCurfewActiveNow = false,
            nowWallMs = 1_000L
        )

        val summaries = GuardianPolicyDiffSummarizer.buildGuardianHubSummaries(policy, snapshot, hubStrings)

        assertEquals("Off", summaries.webFilterSummary)
        assertEquals("Off", summaries.appManagerSummary)
        assertEquals("Off", summaries.fortressesSummary)
        assertEquals("Off", summaries.curfewSummary)
        assertEquals("Off", summaries.waqfaSummary)
        assertEquals("Off", summaries.aiShieldSummary)
        assertEquals("Off", summaries.pageShieldSummary)
        assertEquals("Off", summaries.wordShieldSummary)
        assertEquals("Off", summaries.otherSettingsSummary)
        assertEquals("Self-control enabled", summaries.selfControlPermissionsSummary)
    }

    @Test
    fun buildGuardianHubSummaries_activeAndRestrictedStates() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            customBlockedUrls = setOf("bad.example"),
            customBlacklistPackages = setOf("com.bad.app"),
            fortressesConfig = FortressesConfig.default().upsert(
                FortressProfile(id = "deep", name = "Deep", durationMinutes = 90)
            ),
            isCurfewEnabled = true,
            curfewStartHour = 22,
            curfewStartMinute = 30,
            curfewEndHour = 6,
            curfewEndMinute = 0,
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.a", "com.b")),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    "com.instagram.android" to AppPageShieldPolicy("com.instagram.android", setOf("reels"))
                )
            ),
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("bad1", "bad2")),
            isScreenAiEnabledGlobally = true,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            isDateTimeLocked = true,
            selfControlWebAllowed = false,
            selfControlCurfewAllowed = false
        )
        val snapshot = GuardianPolicyDiffSummarizer.activeModesSnapshotFromTelemetry(
            wardActiveFortressId = "deep",
            wardActiveFortressName = "Deep",
            wardActiveFortressIsEmergency = false,
            wardActiveFortressEndsAtWall = 5_000L,
            wardIsCurfewActiveNow = true,
            nowWallMs = 1_000L
        )

        val summaries = GuardianPolicyDiffSummarizer.buildGuardianHubSummaries(policy, snapshot, hubStrings)

        assertEquals("AdGuard • 1 rules", summaries.webFilterSummary)
        assertEquals("1 frozen • 0 timed", summaries.appManagerSummary)
        assertEquals("2 fortresses • 1 active", summaries.fortressesSummary)
        assertEquals("Active • 22:30 – 06:00", summaries.curfewSummary)
        assertEquals("Active on 2 apps", summaries.waqfaSummary)
        assertEquals("Active • Strict sensitivity", summaries.aiShieldSummary)
        assertEquals("Active on 1 pages", summaries.pageShieldSummary)
        assertEquals("2 blocked words", summaries.wordShieldSummary)
        assertEquals("Active", summaries.otherSettingsSummary)
        assertEquals("Restricted (10 sections allowed)", summaries.selfControlPermissionsSummary)

        val disabledPerms = policy.copy(isSelfControlAllowed = false)
        val disabledSummaries = GuardianPolicyDiffSummarizer.buildGuardianHubSummaries(
            disabledPerms,
            snapshot,
            hubStrings
        )
        assertEquals("Self-control disabled", disabledSummaries.selfControlPermissionsSummary)
    }
}
