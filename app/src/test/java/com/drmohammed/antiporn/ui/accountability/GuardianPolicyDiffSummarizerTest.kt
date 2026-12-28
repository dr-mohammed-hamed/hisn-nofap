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
        fallback = "The ward modified allowed protection settings.",
        joinSeparator = ", ",
        wordShieldAdded = { c -> if (c == 1) "1 word added" else "$c words added" },
        wordShieldRemoved = { c -> if (c == 1) "1 word removed" else "$c words removed" },
        wordShieldEnabledChanged = "status changed",
        wordShieldReactionChanged = "action changed",
        webSitesAdded = { c -> if (c == 1) "1 site added" else "$c sites added" },
        webSitesRemoved = { c -> if (c == 1) "1 site removed" else "$c sites removed" },
        webDnsOrModeChanged = "DNS or filter mode changed",
        appsFreezeAdded = { c -> if (c == 1) "1 app added to freeze" else "$c apps added to freeze" },
        appsFreezeRemoved = { c -> if (c == 1) "1 app removed from freeze" else "$c apps removed from freeze" },
        appsTimerChanged = { c -> if (c == 1) "1 app timer changed" else "$c app timers changed" },
        appsRulesChanged = "app rules changed",
        waqfaAppsAdded = { c -> if (c == 1) "1 app added" else "$c apps added" },
        waqfaAppsRemoved = { c -> if (c == 1) "1 app removed" else "$c apps removed" },
        pageShieldChanged = { c -> if (c == 1) "1 app setting changed" else "$c app settings changed" },
        fortressesChanged = { c -> if (c == 1) "1 fortress changed" else "$c fortresses changed" },
        curfewChanged = "schedule or status changed",
        aiShieldChanged = "status or sensitivity changed",
        otherSettingsChanged = "system settings changed",
        toggledFallback = "status or settings changed"
    )

    private val arabicDiffStrings = GuardianPolicyDiffSummarizer.DiffStrings(
        domainLabel = { domain ->
            when (domain) {
                DiffDomain.WEB_FILTER -> "المواقع والشبكة"
                DiffDomain.APP_MANAGER -> "إدارة التطبيقات"
                DiffDomain.FORTRESSES -> "الحصون"
                DiffDomain.CURFEW -> "الحظر الليلي"
                DiffDomain.WAQFA -> "نظام وقفة"
                DiffDomain.PAGE_SHIELD -> "درع الصفحات"
                DiffDomain.WORD_SHIELD -> "درع الكلمات"
                DiffDomain.AI_SHIELD -> "الدرع الذكي"
                DiffDomain.OTHER_SETTINGS -> "إعدادات أخرى"
            }
        },
        moreChanges = { remaining -> "و$remaining تعديلات أخرى" },
        fallback = "عدّل المكفول بعض إعدادات الحماية.",
        joinSeparator = "، ",
        wordShieldAdded = { c ->
            when (c) {
                1 -> "أُضيفت كلمة واحدة"
                2 -> "أُضيفت كلمتان"
                in 3..10 -> "أُضيفت $c كلمات"
                else -> "أُضيفت $c كلمة"
            }
        },
        wordShieldRemoved = { c ->
            when (c) {
                1 -> "أُزيلت كلمة واحدة"
                2 -> "أُزيلت كلمتان"
                in 3..10 -> "أُزيلت $c كلمات"
                else -> "أُزيلت $c كلمة"
            }
        },
        wordShieldEnabledChanged = "تغيّر التفعيل",
        wordShieldReactionChanged = "تغيّر الإجراء",
        webSitesAdded = { c -> if (c == 1) "أُضيف موقع واحد" else "أُضيفت $c مواقع" },
        webSitesRemoved = { c -> if (c == 1) "أُزيل موقع واحد" else "أُزيلت $c مواقع" },
        webDnsOrModeChanged = "تغيّر الـ DNS أو وضع التصفية",
        appsFreezeAdded = { c -> if (c == 1) "أُضيف تطبيق واحد للتجميد" else "أُضيفت $c تطبيقات للتجميد" },
        appsFreezeRemoved = { c -> if (c == 1) "أُزيل تطبيق واحد من التجميد" else "أُزيلت $c تطبيقات من التجميد" },
        waqfaAppsAdded = { c -> if (c == 1) "أُضيف تطبيق واحد" else "أُضيفت $c تطبيقات" },
        waqfaAppsRemoved = { c -> if (c == 1) "أُزيل تطبيق واحد" else "أُزيلت $c تطبيقات" },
        curfewChanged = "تغيّر الموعد أو التفعيل",
        aiShieldChanged = "تغيّر التفعيل أو الحساسية",
        otherSettingsChanged = "تغيّرت إعدادات النظام",
        toggledFallback = "تغيّر التفعيل أو الإعدادات"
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
        assertEquals(
            listOf(
                "1. Sites & Network: DNS or filter mode changed",
                "2. Night Curfew: schedule or status changed"
            ),
            lines
        )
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
                "1. Sites & Network: DNS or filter mode changed",
                "2. App Management: 1 app added to freeze",
                "3. Fortresses: 1 fortress changed",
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
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("blocked_secret_word"))
        )

        val domains = GuardianPolicyDiffSummarizer.detectChangedDomains(base, current)
        assertEquals(
            listOf(DiffDomain.PAGE_SHIELD, DiffDomain.WORD_SHIELD, DiffDomain.AI_SHIELD),
            domains
        )
        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(
            listOf(
                "1. Page Shield: status or settings changed",
                "2. Word Shield: 1 word added, status changed",
                "3. AI Visual Shield: status or sensitivity changed"
            ),
            lines
        )
        assertTrue(lines.none { it.contains("blocked_secret_word") })
    }

    @Test
    fun summarizeDiffLines_arabicQuantitativeWordShield_neverLeaksRawWords() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("secret_old"))
        )
        val addedOne = base.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("secret_old", "secret_new"))
        )
        val linesAddOne = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, addedOne, arabicDiffStrings)
        assertEquals(listOf("1. درع الكلمات: أُضيفت كلمة واحدة"), linesAddOne)
        assertTrue(linesAddOne.none { it.contains("secret_") })

        val addedTwo = base.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("secret_old", "s1", "s2"))
        )
        val linesAddTwo = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, addedTwo, arabicDiffStrings)
        assertEquals(listOf("1. درع الكلمات: أُضيفت كلمتان"), linesAddTwo)

        val removedOne = base.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = emptyList())
        )
        val linesRemoveOne = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, removedOne, arabicDiffStrings)
        assertEquals(listOf("1. درع الكلمات: أُزيلت كلمة واحدة"), linesRemoveOne)
        assertTrue(linesRemoveOne.none { it.contains("secret_old") })
    }

    @Test
    fun summarizeDiffLines_webAndApps_neverLeakDomainsOrPackages() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            customBlockedUrls = setOf("private-domain.example")
        )
        val current = base.copy(
            customBlockedUrls = setOf("new-secret.example"),
            customBlacklistPackages = setOf("com.secret.app"),
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.waqfa.secret"))
        )
        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(
            listOf(
                "1. Sites & Network: 1 site added, 1 site removed",
                "2. App Management: 1 app added to freeze",
                "3. Waqfa System: 1 app added"
            ),
            lines
        )
        val joined = lines.joinToString("\n")
        assertTrue(!joined.contains("private-domain.example"))
        assertTrue(!joined.contains("new-secret.example"))
        assertTrue(!joined.contains("com.secret.app"))
        assertTrue(!joined.contains("com.waqfa.secret"))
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
    fun summarizeDiffLines_webMoveFromBlockedToAllowed_reportsDelta() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            customBlockedUrls = setOf("example.com")
        )
        val current = base.copy(
            customBlockedUrls = emptySet(),
            customAllowedUrls = setOf("EXAMPLE.COM")
        )
        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(
            listOf("1. Sites & Network: 1 site added, 1 site removed"),
            lines
        )
    }

    @Test
    fun summarizeDiffLines_wordShieldTargetPackagesOnly_usesToggledFallback() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, targetPackages = listOf("com.a"))
        )
        val current = base.copy(
            wordShieldConfig = WordShieldConfig(isEnabled = true, targetPackages = listOf("com.a", "com.b"))
        )
        val lines = GuardianPolicyDiffSummarizer.summarizeDiffLines(base, current, diffStrings)
        assertEquals(
            listOf("1. Word Shield: status or settings changed"),
            lines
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

    @Test
    fun detectChangedDomains_screenAiProtectionLevelChange_detectedAsAiShieldDiff() {
        val base = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
        )
        val upgraded = base.copy(
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT
        )
        assertEquals(
            listOf(DiffDomain.AI_SHIELD),
            GuardianPolicyDiffSummarizer.detectChangedDomains(base, upgraded)
        )

        val unknownA = base.copy(screenAiProtectionLevel = "FUTURE_V9")
        val unknownB = base.copy(screenAiProtectionLevel = "  FUTURE_V9 ")
        assertTrue(GuardianPolicyDiffSummarizer.detectChangedDomains(unknownA, unknownB).isEmpty())
    }

    @Test
    fun buildGuardianHubSummaries_combinedArabicProfileSummary_matchesUnifiedFormat() {
        val arabicProfileStrings = GuardianPolicyDiffSummarizer.GuardianHubSummaryStrings(
            selfControlStrings = SelfControlViewModel.HubSummaryStrings(
                enabled = "مفعّل",
                disabled = "متوقف",
                sensitivityStrict = "صارمة",
                sensitivityBalanced = "متوازنة",
                sensitivityQuiet = "هادئة",
                protectionBalanced = "متوازنة",
                protectionStrict = "صارمة",
                protectionMaximum = "قصوى",
                webActive = { dns, count -> "$dns • $count قاعدة" },
                appsCounts = { frozen, timed -> "$frozen مجمّد • $timed محدّد وقت" },
                fortressesCounts = { total, active -> "$total حصون • $active نشط" },
                curfewActive = { start, end -> "مفعّل • $start – $end" },
                waqfaActive = { count -> "مفعّل على $count تطبيق" },
                pageShieldActive = { count -> "مفعّل على $count صفحة" },
                wordShieldActive = { count -> "$count كلمة محظورة" },
                aiShieldActive = { sens -> "مفعّل • حساسية $sens" },
                aiShieldProfile = { level, sens -> "حماية $level • حساسية $sens" }
            ),
            permsAll = "مفعّل",
            permsOff = "متوقف",
            permsRestricted = { "$it" }
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
        )
        val snapshot = GuardianPolicyDiffSummarizer.activeModesSnapshotFromTelemetry(
            wardActiveFortressId = null,
            wardActiveFortressName = null,
            wardActiveFortressIsEmergency = false,
            wardActiveFortressEndsAtWall = 0L,
            wardIsCurfewActiveNow = false,
            nowWallMs = 1_000L
        )
        val summaries = GuardianPolicyDiffSummarizer.buildGuardianHubSummaries(
            policy,
            snapshot,
            arabicProfileStrings
        )
        assertEquals("حماية صارمة • حساسية هادئة", summaries.aiShieldSummary)
    }
}
