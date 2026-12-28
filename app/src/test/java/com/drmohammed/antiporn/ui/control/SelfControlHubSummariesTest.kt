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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SelfControlHubSummariesTest {

    private val arabicStrings = SelfControlViewModel.HubSummaryStrings(
        enabled = "مفعّل",
        disabled = "متوقف",
        screenTimeReady = "عرض إحصائيات الاستخدام",
        screenTimeNeedsPermission = "يتطلب إذن الاستخدام",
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
        screenTimeReady = "View usage stats",
        screenTimeNeedsPermission = "Usage access required",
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
        assertEquals("عرض إحصائيات الاستخدام", summaries.screenTimeSummary)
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
        assertEquals("عرض إحصائيات الاستخدام", summaries.screenTimeSummary)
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
        assertEquals("View usage stats", summaries.screenTimeSummary)
    }

    @Test
    fun screenTimeSummary_reflectsUsageStatsPermissionRegardlessOfTimersOrDeviceOwner() {
        val readyWithoutDo = SelfControlViewModel.buildHubSummaries(
            policy = DevicePolicyBundle.defaultPolicy(),
            activeModesSnapshot = emptySnapshot(),
            strings = arabicStrings,
            isDeviceOwner = false,
            hasUsageStats = true
        )
        assertEquals("عرض إحصائيات الاستخدام", readyWithoutDo.screenTimeSummary)
        assertTrue(readyWithoutDo.screenTimeSummary.length <= 40)

        val missingPermWithActiveTimers = SelfControlViewModel.buildHubSummaries(
            policy = DevicePolicyBundle.defaultPolicy().copy(
                appTimerConfig = AppTimerConfig(
                    isEnabled = true,
                    dailyLimitsMinutes = mapOf("com.social.one" to 30)
                )
            ),
            activeModesSnapshot = emptySnapshot(),
            strings = arabicStrings,
            isDeviceOwner = true,
            hasUsageStats = false
        )
        assertEquals("يتطلب إذن الاستخدام", missingPermWithActiveTimers.screenTimeSummary)
        assertTrue(missingPermWithActiveTimers.screenTimeSummary.length <= 40)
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

    private fun parseStringsXml(path: String): Pair<Map<String, String>, Map<String, Map<String, String>>> {
        val file = File(path).takeIf { it.exists() }
            ?: File("../$path").takeIf { it.exists() }
            ?: error("Could not locate $path from ${File(".").absolutePath}")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val strings = mutableMapOf<String, String>()
        val plurals = mutableMapOf<String, Map<String, String>>()

        val stringNodes = doc.getElementsByTagName("string")
        for (i in 0 until stringNodes.length) {
            val el = stringNodes.item(i) as Element
            strings[el.getAttribute("name")] = el.textContent
        }
        val pluralNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pluralNodes.length) {
            val el = pluralNodes.item(i) as Element
            val items = mutableMapOf<String, String>()
            val itemNodes = el.getElementsByTagName("item")
            for (j in 0 until itemNodes.length) {
                val item = itemNodes.item(j) as Element
                items[item.getAttribute("quantity")] = item.textContent
            }
            plurals[el.getAttribute("name")] = items
        }
        return strings to plurals
    }

    private fun cldrCategory(locale: String, count: Int): String = if (locale == "ar") {
        when {
            count == 0 -> "zero"
            count == 1 -> "one"
            count == 2 -> "two"
            count % 100 in 3..10 -> "few"
            count % 100 in 11..99 -> "many"
            else -> "other"
        }
    } else {
        // Android/CLDR English only selects "one" and "other"; "zero" is ignored at runtime.
        if (count == 1) "one" else "other"
    }

    private fun formatQuantity(
        locale: String,
        plurals: Map<String, Map<String, String>>,
        name: String,
        count: Int,
        vararg args: Any
    ): String {
        val items = plurals[name] ?: error("Missing plural '$name' for locale=$locale")
        val quantity = cldrCategory(locale, count)
        val template = items[quantity] ?: items["other"]
            ?: error("Missing quantity='$quantity' or 'other' in plural '$name' for locale=$locale")
        return String.format(java.util.Locale.ROOT, template, *args)
    }

    @Test
    fun pluralSummaries_formatActualXmlResourcesForArabicAndEnglish() {
        val (arStrings, arPlurals) = parseStringsXml("src/main/res/values-ar/strings.xml")
        val (defaultStrings, defaultPlurals) = parseStringsXml("src/main/res/values/strings.xml")
        val (enStrings, enPlurals) = parseStringsXml("src/main/res/values-en/strings.xml")

        val pluralNames = listOf(
            "self_control_summary_web_active_plural",
            "self_control_summary_waqfa_active_plural",
            "self_control_summary_page_shield_active_plural",
            "self_control_summary_word_shield_active_plural",
            "self_control_summary_fortresses_counts_plural"
        )
        val requiredArQuantities = setOf("zero", "one", "two", "few", "many", "other")
        pluralNames.forEach { name ->
            assertEquals("Default and AR mismatch for $name", defaultPlurals[name], arPlurals[name])
            assertEquals("Incomplete AR CLDR quantities for $name", requiredArQuantities, arPlurals[name]?.keys)
            assertNotNull("Missing EN plural $name", enPlurals[name])
            assertNull("Dead quantity='zero' in EN plural $name", enPlurals[name]?.get("zero"))
        }
        assertEquals(
            "Default and AR mismatch for self_control_summary_web_active_none",
            defaultStrings["self_control_summary_web_active_none"],
            arStrings["self_control_summary_web_active_none"]
        )

        val arHub = arabicStrings.copy(
            webActive = { dns, count ->
                if (count == 0) {
                    String.format(java.util.Locale.ROOT, arStrings.getValue("self_control_summary_web_active_none"), dns)
                } else {
                    formatQuantity("ar", arPlurals, "self_control_summary_web_active_plural", count, dns, count)
                }
            },
            waqfaActive = { count ->
                formatQuantity("ar", arPlurals, "self_control_summary_waqfa_active_plural", count, count)
            },
            pageShieldActive = { count ->
                formatQuantity("ar", arPlurals, "self_control_summary_page_shield_active_plural", count, count)
            },
            wordShieldActive = { count ->
                formatQuantity("ar", arPlurals, "self_control_summary_word_shield_active_plural", count, count)
            },
            fortressesCounts = { total, active ->
                formatQuantity("ar", arPlurals, "self_control_summary_fortresses_counts_plural", total, total, active)
            }
        )
        val enHub = englishStrings.copy(
            webActive = { dns, count ->
                if (count == 0) {
                    String.format(java.util.Locale.ROOT, enStrings.getValue("self_control_summary_web_active_none"), dns)
                } else {
                    formatQuantity("en", enPlurals, "self_control_summary_web_active_plural", count, dns, count)
                }
            },
            waqfaActive = { count ->
                formatQuantity("en", enPlurals, "self_control_summary_waqfa_active_plural", count, count)
            },
            pageShieldActive = { count ->
                formatQuantity("en", enPlurals, "self_control_summary_page_shield_active_plural", count, count)
            },
            wordShieldActive = { count ->
                formatQuantity("en", enPlurals, "self_control_summary_word_shield_active_plural", count, count)
            },
            fortressesCounts = { total, active ->
                formatQuantity("en", enPlurals, "self_control_summary_fortresses_counts_plural", total, total, active)
            }
        )

        val expectedArWeb = mapOf(
            0 to "AdGuard • بلا قواعد مخصصة",
            1 to "AdGuard • قاعدة واحدة",
            2 to "AdGuard • قاعدتان",
            3 to "AdGuard • 3 قواعد",
            11 to "AdGuard • 11 قاعدة",
            56 to "AdGuard • 56 قاعدة"
        )
        expectedArWeb.forEach { (count, expected) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
                dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
                customBlockedUrls = (1..count).map { "site$it.com" }.toSet()
            )
            assertEquals("Arabic web plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), arHub).webFilterSummary)
        }

        val expectedEnWeb = mapOf(
            0 to "AdGuard • No custom rules",
            1 to "AdGuard • 1 rule",
            2 to "AdGuard • 2 rules",
            3 to "AdGuard • 3 rules",
            11 to "AdGuard • 11 rules",
            56 to "AdGuard • 56 rules"
        )
        expectedEnWeb.forEach { (count, expected) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
                dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST,
                customBlockedUrls = (1..count).map { "site$it.com" }.toSet()
            )
            assertEquals("English web plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), enHub).webFilterSummary)
        }

        mapOf(
            1 to "مفعّل على تطبيق واحد",
            2 to "مفعّل على تطبيقين",
            3 to "مفعّل على 3 تطبيقات",
            11 to "مفعّل على 11 تطبيقاً",
            56 to "مفعّل على 56 تطبيقاً"
        ).forEach { (count, expected) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = (1..count).map { "com.app.$it" }.toSet())
            )
            assertEquals("Arabic waqfa plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), arHub).waqfaSummary)
        }

        mapOf(
            1 to "Active on 1 app",
            2 to "Active on 2 apps",
            11 to "Active on 11 apps"
        ).forEach { (count, expected) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = (1..count).map { "com.app.$it" }.toSet())
            )
            assertEquals("English waqfa plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), enHub).waqfaSummary)
        }

        mapOf(
            1 to "مفعّل على صفحة واحدة",
            2 to "مفعّل على صفحتين",
            3 to "مفعّل على 3 صفحات",
            11 to "مفعّل على 11 صفحة"
        ).forEach { (count, expected) ->
            val pages = mapOf(
                "com.example.app" to AppPageShieldPolicy(
                    packageName = "com.example.app",
                    enabledPageIds = (1..count).map { "page_$it" }.toSet()
                )
            )
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                pageShieldConfig = PageShieldConfig(isEnabled = true, appPolicies = pages)
            )
            assertEquals("Arabic page shield plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), arHub).pageShieldSummary)
        }

        mapOf(
            1 to "كلمة محظورة واحدة",
            2 to "كلمتان محظورتان",
            3 to "3 كلمات محظورة",
            11 to "11 كلمة محظورة"
        ).forEach { (count, expected) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                wordShieldConfig = WordShieldConfig(isEnabled = true, blockedWords = (1..count).map { "word$it" })
            )
            assertEquals("Arabic word shield plural failed for count=$count", expected, SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), arHub).wordShieldSummary)
        }

        mapOf(
            1 to "حصن واحد • 1 نشط",
            2 to "حصنان • 1 نشط",
            3 to "3 حصون • 1 نشط",
            11 to "11 حصناً • 1 نشط"
        ).forEach { (total, expected) ->
            assertEquals("Arabic fortresses plural failed for total=$total", expected, arHub.fortressesCounts(total, 1))
        }
        val fortressPolicy = DevicePolicyBundle.defaultPolicy().copy(
            fortressesConfig = FortressesConfig.default().upsert(FortressProfile(id = "f_custom", name = "Custom"))
        )
        val fortressSnapshot = emptySnapshot().copy(
            activeFortress = ActiveFortressSession(
                fortressId = "f_custom",
                fortressName = "Custom",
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
        val totalOrdered = fortressPolicy.fortressesConfig.getAllOrdered().size
        assertEquals(
            arHub.fortressesCounts(totalOrdered, 1),
            SelfControlViewModel.buildHubSummaries(fortressPolicy, fortressSnapshot, arHub).fortressesSummary
        )
        assertEquals("1 fortress • 1 active", enHub.fortressesCounts(1, 1))
        assertEquals("3 fortresses • 2 active", enHub.fortressesCounts(3, 2))
    }

    @Test
    fun buildHubSummaries_withAiProfileFormatter_formatsUnifiedArabicSummaryAcrossAllCombinations() {
        val profileStrings = arabicStrings.copy(
            sensitivityStrict = "صارمة",
            sensitivityBalanced = "متوازنة",
            sensitivityQuiet = "هادئة",
            protectionBalanced = "متوازنة",
            protectionStrict = "صارمة",
            protectionMaximum = "قصوى",
            aiShieldProfile = { level, sens -> "حماية $level • حساسية $sens" }
        )
        val expected = listOf(
            Triple(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED, DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED, "حماية متوازنة • حساسية متوازنة"),
            Triple(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT, DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, "حماية صارمة • حساسية هادئة"),
            Triple(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, "حماية قصوى • حساسية صارمة")
        )
        expected.forEach { (level, sens, label) ->
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = level,
                screenAiSensitivity = sens
            )
            val summary = SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), profileStrings).aiShieldSummary
            assertEquals(label, summary)
            assertTrue(summary.length <= 40)
        }
    }

    @Test
    fun buildHubSummaries_englishAiProfileSummaryFitsWithinMaxLengthForAll9Combinations() {
        val (enStrings, _) = parseStringsXml("src/main/res/values-en/strings.xml")
        val template = enStrings.getValue("self_control_summary_ai_shield_profile")
        assertEquals("%1\$s shield • %2\$s sensitivity", template)

        val enProfileStrings = englishStrings.copy(
            sensitivityQuiet = enStrings.getValue("ai_sensitivity_quiet_short"),
            sensitivityBalanced = enStrings.getValue("ai_sensitivity_balanced_short"),
            sensitivityStrict = enStrings.getValue("ai_sensitivity_strict_short"),
            protectionBalanced = enStrings.getValue("ai_protection_level_balanced"),
            protectionStrict = enStrings.getValue("ai_protection_level_strict"),
            protectionMaximum = enStrings.getValue("ai_protection_level_maximum"),
            aiShieldProfile = { level, sens -> String.format(java.util.Locale.ROOT, template, level, sens) }
        )

        val levels = listOf(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
        )
        val sensitivities = listOf(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
        )
        for (level in levels) {
            for (sens in sensitivities) {
                val policy = DevicePolicyBundle.defaultPolicy().copy(
                    isScreenAiEnabledGlobally = true,
                    screenAiProtectionLevel = level,
                    screenAiSensitivity = sens
                )
                val summary = SelfControlViewModel.buildHubSummaries(policy, emptySnapshot(), enProfileStrings).aiShieldSummary
                assertTrue("English AI profile summary exceeds 40 chars: '$summary'", summary.length <= 40)
                assertFalse("English AI profile summary must not truncate: '$summary'", summary.contains("…"))
            }
        }
    }

    @Test
    fun applyDiffOntoLatest_preservesAndMergesAiProtectionLevelSensitivityAndMonotonicSchemaVersion() {
        val baseline = DevicePolicyBundle.defaultPolicy().copy(
            isCurfewEnabled = false,
            screenAiSchemaVersion = 2,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
        )
        val latest = baseline.copy(
            screenAiSchemaVersion = 3,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
        )

        // Unrelated curfew edit in draft must preserve concurrent AI profile & schema v3 on latest
        val curfewDraft = baseline.copy(isCurfewEnabled = true)
        val mergedCurfew = SelfControlViewModel.applyDiffOntoLatest(latest, baseline, curfewDraft)
        assertTrue(mergedCurfew.isCurfewEnabled)
        assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, mergedCurfew.screenAiProtectionLevel)
        assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, mergedCurfew.screenAiSensitivity)
        assertEquals(3, mergedCurfew.screenAiSchemaVersion)

        // Explicit AI profile edit in draft applies onto latest without downgrading schema version
        val aiDraft = baseline.copy(
            screenAiSchemaVersion = 2,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET
        )
        val mergedAi = SelfControlViewModel.applyDiffOntoLatest(latest, baseline, aiDraft)
        assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT, mergedAi.screenAiProtectionLevel)
        assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, mergedAi.screenAiSensitivity)
        assertEquals(3, mergedAi.screenAiSchemaVersion)
    }
}
