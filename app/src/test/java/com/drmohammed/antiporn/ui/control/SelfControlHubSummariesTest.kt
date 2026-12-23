package com.drmohammed.antiporn.ui.control

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfControlHubSummariesTest {

    private val arabicStrings = SelfControlViewModel.HubSummaryStrings(
        enabled = "مفعّل",
        disabled = "متوقف",
        sensitivityStrict = "صارم",
        sensitivityBalanced = "متوازن",
        sensitivityQuiet = "هادئ",
        webActive = { dns, count -> "$dns • $count قاعدة" },
        appsCounts = { frozen, timed -> "$frozen مجمّد • $timed محدّد وقت" },
        fortressesCounts = { total, active -> "$total حصون • $active نشط" },
        curfewActive = { start, end -> "مفعّل • $start – $end" },
        waqfaActive = { count -> "مفعّل على $count تطبيق" },
        pageShieldActive = { count -> "مفعّل على $count صفحة" },
        wordShieldActive = { count -> "$count كلمة محظورة" },
        aiShieldActive = { sens -> "مفعّل • حساسية $sens" }
    )

    private val englishStrings = SelfControlViewModel.HubSummaryStrings(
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
    )

    private fun emptySnapshot() = ActiveModesSnapshot(
        isNightCurfewActive = false,
        isNightCurfewWindowActiveNow = false,
        isNightCurfewOverriddenForWindow = false,
        nightCurfewWindowEndWallMs = 0L,
        activeFortress = null
    )

    @Test
    fun defaultPolicy_returnsDisabledSummariesAndNoErrors() {
        val summaries = SelfControlViewModel.buildHubSummaries(
            policy = DevicePolicyBundle.defaultPolicy(),
            activeModesSnapshot = emptySnapshot(),
            strings = arabicStrings
        )

        assertEquals("متوقف", summaries.webFilterSummary)
        assertEquals("متوقف", summaries.appManagerSummary)
        assertEquals("متوقف", summaries.screenTimeSummary)
        assertEquals("متوقف", summaries.fortressesSummary)
        assertEquals("متوقف", summaries.curfewSummary)
        assertEquals("متوقف", summaries.waqfaSummary)
        assertEquals("متوقف", summaries.pageShieldSummary)
        assertEquals("متوقف", summaries.wordShieldSummary)
        assertEquals("متوقف", summaries.aiShieldSummary)
        assertEquals("متوقف", summaries.otherSettingsSummary)
    }

    @Test
    fun activePolicy_formatsAccurateCountsInArabic() {
        val customFortress = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 60
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
            customBlockedUrls = setOf("a.com", "b.com", "c.com"),
            customAllowedUrls = setOf("safe.com"),
            customBlacklistPackages = setOf("com.bad.one", "com.bad.two"),
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.social.one" to 30),
                maxSessionMinutes = mapOf("com.social.two" to 15)
            ),
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf("com.social.one" to listOf(AppScheduleWindow(20 * 60, 22 * 60)))
            ),
            fortressesConfig = FortressesConfig.default().upsert(customFortress),
            isCurfewEnabled = true,
            curfewStartHour = 23,
            curfewStartMinute = 15,
            curfewEndHour = 6,
            curfewEndMinute = 0,
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                targetPackages = setOf("com.app1", "com.app2", "com.app3")
            ),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    "com.zhiliaoapp.musically" to AppPageShieldPolicy(
                        packageName = "com.zhiliaoapp.musically",
                        enabledPageIds = setOf("search", "explore")
                    ),
                    "com.instagram.android" to AppPageShieldPolicy(
                        packageName = "com.instagram.android",
                        enabledPageIds = setOf("reels")
                    )
                )
            ),
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word1", "word2", "  ", "word3")
            ),
            isScreenAiEnabledGlobally = true,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            isDateTimeLocked = true
        )
        val activeSnapshot = emptySnapshot().copy(
            activeFortress = ActiveFortressSession(
                fortressId = "study",
                fortressName = "Study",
                isEmergency = false,
                durationMinutes = 60,
                startElapsedMs = 100L,
                endElapsedMs = 59_100L,
                endWallMs = 60_000L,
                remainingMs = 59_000L,
                isKioskModeEnabled = false,
                isStrictNoEarlyUnlock = false
            )
        )

        val summaries = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = activeSnapshot,
            strings = arabicStrings
        )

        assertEquals("AdGuard • 4 قاعدة", summaries.webFilterSummary)
        assertEquals("2 مجمّد • 2 محدّد وقت", summaries.appManagerSummary)
        assertEquals("مفعّل", summaries.screenTimeSummary)
        assertEquals("2 حصون • 1 نشط", summaries.fortressesSummary)
        assertEquals("مفعّل • 23:15 – 06:00", summaries.curfewSummary)
        assertEquals("مفعّل على 3 تطبيق", summaries.waqfaSummary)
        assertEquals("مفعّل على 3 صفحة", summaries.pageShieldSummary)
        assertEquals("3 كلمة محظورة", summaries.wordShieldSummary)
        assertEquals("مفعّل • حساسية صارم", summaries.aiShieldSummary)
        assertEquals("مفعّل", summaries.otherSettingsSummary)

        listOf(
            summaries.webFilterSummary,
            summaries.appManagerSummary,
            summaries.screenTimeSummary,
            summaries.fortressesSummary,
            summaries.curfewSummary,
            summaries.waqfaSummary,
            summaries.pageShieldSummary,
            summaries.wordShieldSummary,
            summaries.aiShieldSummary,
            summaries.otherSettingsSummary
        ).forEach { summary ->
            assertTrue("Summary exceeds 40 chars: '$summary'", summary.length <= 40)
        }
    }

    @Test
    fun activePolicy_formatsConciseEnglishAndCapsLongCustomDns() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            dnsHost = "very-long-custom-dns-endpoint.example.internal.domain",
            customAllowedUrls = setOf("docs.example.com"),
            isScreenAiEnabledGlobally = true,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            isClearAppDataAllowed = false
        )

        val summaries = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = emptySnapshot(),
            strings = englishStrings
        )

        assertTrue(summaries.webFilterSummary.length <= 40)
        assertTrue(summaries.webFilterSummary.endsWith("• 1 rules"))
        assertEquals("Active • Quiet sensitivity", summaries.aiShieldSummary)
        assertEquals("Active", summaries.otherSettingsSummary)
    }

    @Test
    fun disabledShieldsWithConfiguredItems_showDisabled() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = false, targetPackages = setOf("com.a")),
            pageShieldConfig = PageShieldConfig(
                isEnabled = false,
                appPolicies = mapOf(
                    "com.instagram.android" to AppPageShieldPolicy("com.instagram.android", setOf("reels"))
                )
            ),
            wordShieldConfig = WordShieldConfig(isEnabled = false, blockedWords = listOf("bad")),
            appTimerConfig = AppTimerConfig(
                isEnabled = false,
                dailyLimitsMinutes = mapOf("com.a" to 30)
            )
        )

        val summaries = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = emptySnapshot(),
            strings = englishStrings
        )

        assertEquals("Off", summaries.waqfaSummary)
        assertEquals("Off", summaries.pageShieldSummary)
        assertEquals("Off", summaries.wordShieldSummary)
        assertEquals("Off", summaries.appManagerSummary)
        assertEquals("Off", summaries.screenTimeSummary)
    }

    @Test
    fun deferredRejectionTracker_supportsUndoAndAtMostOnceCommit() {
        val tracker = SelfControlViewModel.DeferredRejectionTracker()

        assertTrue(tracker.defer("com.example.one"))
        assertEquals(false, tracker.defer("com.example.one"))
        assertEquals(setOf("com.example.one"), tracker.snapshot())

        // Undo removes package and prevents subsequent commit
        assertTrue(tracker.undo("com.example.one"))
        assertEquals(false, tracker.consumeForCommit("com.example.one"))
        assertTrue(tracker.snapshot().isEmpty())

        // Commit consumes atomically (at-most-once)
        assertTrue(tracker.defer("com.example.two"))
        assertTrue(tracker.defer("com.example.three"))
        assertTrue(tracker.consumeForCommit("com.example.two"))
        assertEquals(false, tracker.consumeForCommit("com.example.two"))

        // Drain returns remaining and clears
        assertEquals(listOf("com.example.three"), tracker.drainAllForCommit())
        assertTrue(tracker.drainAllForCommit().isEmpty())
    }
}
