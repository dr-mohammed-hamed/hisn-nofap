package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyWeakeningDiffEvaluatorTest {

    @Test
    fun webFilterDetectsDnsChangeAndRuleWeakeningWhileAllowingStrengthening() {
        val base = DevicePolicyBundle(
            dnsHost = "family.cloudflare-dns.com",
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY,
            customBlockedUrls = setOf("bad.com"),
            customAllowedUrls = setOf("good.com"),
            isIncognitoBlocked = true,
            isBlockExternalVpnEnabled = true
        )

        // Strengthening changes must return empty set
        val stronger = base.copy(
            dnsHost = "FAMILY.CLOUDFLARE-DNS.COM ",
            customBlockedUrls = setOf("bad.com", "worse.com"),
            customAllowedUrls = setOf("good.com"),
            isYouTubeRestrictedModeEnabled = true,
            isAdBlockingEnabled = true
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWebFilter(base, stronger).isEmpty())

        // Weakening changes must pinpoint each affected target (including adding allowed exception domain)
        val weaker = base.copy(
            dnsHost = "dns.google",
            browserFilterMode = DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST,
            customBlockedUrls = emptySet(),
            customAllowedUrls = setOf("good.com", "edu.org"),
            isIncognitoBlocked = false,
            isBlockExternalVpnEnabled = false
        )
        val result = PolicyWeakeningDiffEvaluator.evaluateWebFilter(base, weaker)
        assertEquals(
            setOf(
                LockTargetIds.WEB_DNS,
                LockTargetIds.WEB_SITE_MODE,
                LockTargetIds.WEB_SITE_RULES,
                LockTargetIds.WEB_INCOGNITO,
                LockTargetIds.WEB_EXTERNAL_VPN
            ),
            result
        )
    }

    @Test
    fun curfewMidnightCrossingWindowAllowsExpansionAndDetectsShorteningOrShift() {
        val base = DevicePolicyBundle(
            isCurfewEnabled = true,
            curfewStartHour = 23, curfewStartMinute = 0,
            curfewEndHour = 7, curfewEndMinute = 0,
            isWeekendCurfewEnabled = true,
            weekendCurfewStartHour = 22, weekendCurfewStartMinute = 0,
            weekendCurfewEndHour = 8, weekendCurfewEndMinute = 0,
            curfewAppMode = FortressAppMode.ALLOW_LIST,
            isVpnBlackholeEnabled = true
        )

        // Expanding 23:00-07:00 -> 22:00-08:00 is strictly stronger
        val expanded = base.copy(curfewStartHour = 22, curfewEndHour = 8)
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateCurfew(base, expanded).isEmpty())

        // Shortening 23:00-07:00 -> 00:00-06:00 weakens schedule
        val shortened = base.copy(curfewStartHour = 0, curfewEndHour = 6)
        assertTrue(LockTargetIds.CURFEW_SCHEDULE in PolicyWeakeningDiffEvaluator.evaluateCurfew(base, shortened))

        // Shifting 23:00-07:00 -> 01:00-09:00 leaves 23:00-01:00 uncovered -> weakened
        val shifted = base.copy(curfewStartHour = 1, curfewEndHour = 9)
        assertTrue(LockTargetIds.CURFEW_SCHEDULE in PolicyWeakeningDiffEvaluator.evaluateCurfew(base, shifted))

        // Mode & internet kill weakening + adding allowed app
        val weaker = base.copy(
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            isVpnBlackholeEnabled = false,
            customCurfewWhitelistPackages = setOf("com.example.game")
        )
        val weakened = PolicyWeakeningDiffEvaluator.evaluateCurfew(base, weaker)
        assertTrue(LockTargetIds.CURFEW_APP_MODE in weakened)
        assertTrue(LockTargetIds.CURFEW_INTERNET_KILL in weakened)
        assertTrue(LockTargetIds.CURFEW_APPS in weakened)
        assertTrue(LockTargetIds.appCurfewAllow("com.example.game") in weakened)
    }

    @Test
    fun otherSettingsDetectsEveryWeakeningTransition() {
        val base = DevicePolicyBundle(
            isDateTimeLocked = true,
            timeZoneId = "Asia/Riyadh",
            isClearAppDataAllowed = false,
            isDualAppsAllowed = false,
            isTetheringBlocked = true,
            isBackgroundKeepAliveEnabled = true,
            isRecentsLockGuardEnabled = true
        )
        val weaker = base.copy(
            isDateTimeLocked = false,
            timeZoneId = "UTC",
            isClearAppDataAllowed = true,
            isDualAppsAllowed = true,
            isTetheringBlocked = false,
            isBackgroundKeepAliveEnabled = false,
            isRecentsLockGuardEnabled = false
        )
        assertEquals(
            setOf(
                LockTargetIds.OTHER_DATETIME,
                LockTargetIds.OTHER_TIMEZONE,
                LockTargetIds.OTHER_CLEAR_DATA,
                LockTargetIds.OTHER_DUAL_APPS,
                LockTargetIds.OTHER_TETHERING,
                LockTargetIds.OTHER_KEEP_ALIVE,
                LockTargetIds.OTHER_RECENTS_GUARD
            ),
            PolicyWeakeningDiffEvaluator.evaluateOtherSettings(base, weaker)
        )
    }

    @Test
    fun fortressesAppsWaqfaHiddenBrowserAndWordShieldEvaluatorsWork() {
        val customFortress = FortressProfile(id = "study", name = "Study", durationMinutes = 90, isInternetCutEnabled = true)
        val fBase = FortressesConfig(listOf(FortressProfile.defaultEmergency(), customFortress))
        val fWeaker = fBase.deleteCustom("study")
        assertEquals(setOf(LockTargetIds.fortress("study")), PolicyWeakeningDiffEvaluator.evaluateFortresses(fBase, fWeaker))

        val appBase = DevicePolicyBundle(
            lockNewInstallsUntilApproved = true,
            customBlacklistPackages = setOf("com.a"),
            protectedAppPackages = setOf("com.prot"),
            appTimerConfig = AppTimerConfig(
                dailyLimitsMinutes = mapOf("com.b" to 30),
                maxSessionMinutes = mapOf("com.b" to 15),
                sessionCooldownMinutes = 10,
                appGroups = listOf(AppTimerGroup("social", "Social", setOf("com.b"), 60))
            ),
            appScheduleConfig = AppScheduleConfig(
                appSchedules = mapOf("com.c" to listOf(AppScheduleWindow(20 * 60, 6 * 60)))
            )
        )
        val appWeaker = appBase.copy(
            lockNewInstallsUntilApproved = false,
            customBlacklistPackages = emptySet(),
            protectedAppPackages = emptySet(),
            appTimerConfig = AppTimerConfig(
                dailyLimitsMinutes = mapOf("com.b" to 45),
                maxSessionMinutes = emptyMap(),
                sessionCooldownMinutes = 5,
                appGroups = listOf(AppTimerGroup("social", "Social", setOf("com.b"), 90))
            ),
            appScheduleConfig = AppScheduleConfig(
                appSchedules = mapOf("com.c" to listOf(AppScheduleWindow(22 * 60, 6 * 60)))
            )
        )
        val appWeakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(appBase, appWeaker)
        assertTrue(LockTargetIds.APP_NEW_INSTALLS in appWeakened)
        assertTrue(LockTargetIds.appFreeze247("com.a") in appWeakened)
        assertTrue(LockTargetIds.appProtect("com.prot") in appWeakened)
        assertTrue(LockTargetIds.appDailyTimer("com.b") in appWeakened)
        assertTrue(LockTargetIds.appSessionLimit("com.b") in appWeakened)
        assertTrue(LockTargetIds.APP_SESSION_COOLDOWN in appWeakened)
        assertTrue(LockTargetIds.appGroup("social") in appWeakened)
        assertTrue(LockTargetIds.appSchedule("com.c") in appWeakened)

        val wBase = WaqfaConfig(
            isEnabled = true,
            targetPackages = setOf("com.social"),
            isProgressiveDelayEnabled = true,
            isReasonRequired = true,
            allowCustomDuration = false,
            allowOpenSession = false,
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
            cooldownMinutes = 5
        )
        val wWeak = wBase.copy(
            isEnabled = false,
            targetPackages = emptySet(),
            isProgressiveDelayEnabled = false,
            isReasonRequired = false,
            allowCustomDuration = true,
            allowOpenSession = true,
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_ONLY,
            cooldownMinutes = 2
        )
        assertEquals(
            setOf(
                LockTargetIds.WAQFA_MASTER,
                LockTargetIds.WAQFA_APPS,
                LockTargetIds.WAQFA_PROGRESSIVE_DELAY,
                LockTargetIds.WAQFA_REASON_REQUIRED,
                LockTargetIds.WAQFA_CUSTOM_DURATION,
                LockTargetIds.WAQFA_OPEN_SESSION,
                LockTargetIds.WAQFA_REACTION_COOLDOWN
            ),
            PolicyWeakeningDiffEvaluator.evaluateWaqfa(wBase, wWeak)
        )

        val hbBase = HiddenBrowserShieldConfig(
            isEnabled = true,
            appRules = mapOf("com.chat" to HiddenBrowserBlockMode.BOTH),
            reaction = HiddenBrowserReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 10
        )
        val hbWeak = hbBase.copy(
            isEnabled = false,
            appRules = mapOf("com.chat" to HiddenBrowserBlockMode.WEBVIEW_ONLY),
            freezeDurationMinutes = 5
        )
        assertEquals(
            setOf(LockTargetIds.HB_MASTER, LockTargetIds.HB_APPS, LockTargetIds.HB_REACTION),
            PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(hbBase, hbWeak)
        )

        val wsBase = WordShieldConfig(
            isEnabled = true,
            blockedWords = listOf("bad"),
            reaction = WordShieldReaction.APPLY_FORTRESS,
            scopeMode = WordShieldScopeMode.ALL_APPS,
            targetPackages = listOf("com.browser")
        )
        val wsWeak = wsBase.copy(
            isEnabled = false,
            blockedWords = emptyList(),
            reaction = WordShieldReaction.EXIT_ONLY,
            scopeMode = WordShieldScopeMode.SMART_AUTO,
            targetPackages = emptyList()
        )
        assertEquals(
            setOf(LockTargetIds.WS_MASTER, LockTargetIds.WS_WORDS, LockTargetIds.WS_REACTION, LockTargetIds.WS_SCOPE),
            PolicyWeakeningDiffEvaluator.evaluateWordShield(wsBase, wsWeak)
        )
    }

    @Test
    fun curfewSwitchToBlockListDetectsEffectiveInternetKillWeakening() {
        val base = DevicePolicyBundle(
            isCurfewEnabled = true,
            curfewAppMode = FortressAppMode.ALLOW_LIST,
            isVpnBlackholeEnabled = true
        )
        // Switching ALLOW_LIST -> BLOCK_LIST disables effective internet kill even when flag stays true
        val switchedToBlockList = base.copy(curfewAppMode = FortressAppMode.BLOCK_LIST)
        val weakened = PolicyWeakeningDiffEvaluator.evaluateCurfew(base, switchedToBlockList)
        assertTrue(LockTargetIds.CURFEW_APP_MODE in weakened)
        assertTrue(LockTargetIds.CURFEW_INTERNET_KILL in weakened)

        // When already in BLOCK_LIST mode, toggling the inactive blackhole flag must not false-positive
        val blockListBase = base.copy(curfewAppMode = FortressAppMode.BLOCK_LIST, isVpnBlackholeEnabled = true)
        val blockListFlagOff = blockListBase.copy(isVpnBlackholeEnabled = false)
        assertTrue(LockTargetIds.CURFEW_INTERNET_KILL !in PolicyWeakeningDiffEvaluator.evaluateCurfew(blockListBase, blockListFlagOff))
    }

    @Test
    fun curfewBlockListRemovalEmitsPerAppCurfewAllowTarget() {
        val base = DevicePolicyBundle(
            isCurfewEnabled = true,
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = setOf("com.example.video", "com.example.social")
        )
        val draft = base.copy(
            customCurfewBlacklistPackages = setOf("com.example.social")
        )
        val weakened = PolicyWeakeningDiffEvaluator.evaluateCurfew(base, draft)
        assertTrue(LockTargetIds.CURFEW_APPS in weakened)
        assertTrue(LockTargetIds.appCurfewAllow("com.example.video") in weakened)
        assertTrue(LockTargetIds.appCurfewAllow("com.example.social") !in weakened)
    }

    @Test
    fun hiddenBrowserAndWordShieldDetectApplyFortressTargetChanges() {
        val hbBase = HiddenBrowserShieldConfig(
            isEnabled = true,
            reaction = HiddenBrowserReaction.APPLY_FORTRESS,
            targetFortressId = null
        )
        // Equivalent emergency fortress representations must not false-positive
        val hbEquivalent = hbBase.copy(targetFortressId = " ${FortressProfile.EMERGENCY_FORTRESS_ID} ")
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(hbBase, hbEquivalent).isEmpty())

        // Changing target fortress to another profile must emit HB_REACTION
        val hbChanged = hbBase.copy(targetFortressId = "custom_weak")
        assertEquals(
            setOf(LockTargetIds.HB_REACTION),
            PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(hbBase, hbChanged)
        )

        val wsBase = WordShieldConfig(
            isEnabled = true,
            reaction = WordShieldReaction.APPLY_FORTRESS,
            targetFortressId = "  "
        )
        val wsEquivalent = wsBase.copy(targetFortressId = FortressProfile.EMERGENCY_FORTRESS_ID)
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWordShield(wsBase, wsEquivalent).isEmpty())

        val wsChanged = wsBase.copy(targetFortressId = "custom_weak")
        assertEquals(
            setOf(LockTargetIds.WS_REACTION),
            PolicyWeakeningDiffEvaluator.evaluateWordShield(wsBase, wsChanged)
        )
    }

    @Test
    fun wordShieldCanonicalEquivalenceAndLegacyShortWordFiltering() {
        val base = WordShieldConfig(isEnabled = true, blockedWords = listOf("إباحة", "a", "---"))
        val equivalentDraft = base.copy(blockedWords = listOf("اباحه"))
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWordShield(base, equivalentDraft).isEmpty())

        val removedDraft = base.copy(blockedWords = listOf("كلمة"))
        assertEquals(
            setOf(LockTargetIds.WS_WORDS),
            PolicyWeakeningDiffEvaluator.evaluateWordShield(base, removedDraft)
        )
    }

    @Test
    fun wordShieldSmartAutoToAllApps_excludesUnmonitoredAppWithoutFalsePositive() {
        val base = WordShieldConfig(
            isEnabled = true,
            scopeMode = com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode.SMART_AUTO,
            targetPackages = listOf("com.example.monitored")
        )
        val expandedWithOtherExclusion = base.copy(
            scopeMode = com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode.ALL_APPS,
            excludedPackages = listOf("com.example.notes")
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWordShield(base, expandedWithOtherExclusion).isEmpty())

        val excludesPreviouslyMonitored = base.copy(
            scopeMode = com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode.ALL_APPS,
            excludedPackages = listOf("com.example.monitored")
        )
        assertEquals(
            setOf(LockTargetIds.WS_SCOPE),
            PolicyWeakeningDiffEvaluator.evaluateWordShield(base, excludesPreviouslyMonitored)
        )
    }

    @Test
    fun waqfaCooldownDoesNotFalsePositiveOutsideExitAndFreezeMode() {
        val notifyBase = WaqfaConfig(
            isEnabled = true,
            timeoutReactionType = WaqfaTimeoutReactionType.NOTIFY_ONLY,
            cooldownMinutes = 10
        )
        // Strengthening reaction from NOTIFY_ONLY -> EXIT_AND_FREEZE with lower hidden cooldown must not flag
        val strengthened = notifyBase.copy(
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
            cooldownMinutes = 2
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWaqfa(notifyBase, strengthened).isEmpty())

        // Lowering hidden cooldown while staying in EXIT_ONLY must not flag
        val exitOnlyBase = notifyBase.copy(timeoutReactionType = WaqfaTimeoutReactionType.EXIT_ONLY)
        val exitOnlyLowerCooldown = exitOnlyBase.copy(cooldownMinutes = 1)
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWaqfa(exitOnlyBase, exitOnlyLowerCooldown).isEmpty())

        // Lowering cooldown when both initial and draft are EXIT_AND_FREEZE must flag WAQFA_REACTION_COOLDOWN
        val freezeBase = notifyBase.copy(
            timeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
            cooldownMinutes = 10
        )
        val freezeLowerCooldown = freezeBase.copy(cooldownMinutes = 5)
        assertEquals(
            setOf(LockTargetIds.WAQFA_REACTION_COOLDOWN),
            PolicyWeakeningDiffEvaluator.evaluateWaqfa(freezeBase, freezeLowerCooldown)
        )
    }

    @Test
    fun waqfaDetectsRapidTapActionAndShorterDhikrPhrasePaceWeakening() {
        val base = WaqfaConfig(
            isEnabled = true,
            pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
            dhikrOptionId = WaqfaDhikrOption.CUSTOM.id,
            dhikrCustomPhrase = "سبحان الله وبحمده سبحان الله العظيم",
            dhikrRapidTapAction = WaqfaRapidTapAction.RESET_COUNT
        )

        val weakerAction = base.copy(dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY)
        assertEquals(
            setOf(LockTargetIds.WAQFA_PAUSE_MODE),
            PolicyWeakeningDiffEvaluator.evaluateWaqfa(base, weakerAction)
        )

        val shorterPhrase = base.copy(
            dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
            dhikrCustomPhrase = ""
        )
        assertEquals(
            setOf(LockTargetIds.WAQFA_PAUSE_MODE),
            PolicyWeakeningDiffEvaluator.evaluateWaqfa(base, shorterPhrase)
        )

        val equivalentLongerPhrase = base.copy(dhikrCustomPhrase = "سبحان الله العظيم وبحمده عدد خلقه")
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateWaqfa(base, equivalentLongerPhrase).isEmpty())
    }

    @Test
    fun fortressBlockListToAllowListAllowsStrictTighteningAndDetectsPreviouslyBlockedAppAllowed() {
        val blockListProfile = FortressProfile(
            id = "study",
            name = "Study",
            durationMinutes = 60,
            appMode = FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.example.distraction")
        )
        val base = FortressesConfig(listOf(FortressProfile.defaultEmergency(), blockListProfile))

        // Switching BLOCK_LIST -> ALLOW_LIST with empty allowedPackages is strictly stronger (no false positive)
        val strictlyStrongerEmpty = FortressesConfig(
            listOf(
                FortressProfile.defaultEmergency(),
                blockListProfile.copy(
                    appMode = FortressAppMode.ALLOW_LIST,
                    allowedPackages = emptySet(),
                    blockedPackages = emptySet()
                )
            )
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateFortresses(base, strictlyStrongerEmpty).isEmpty())

        // Switching BLOCK_LIST -> ALLOW_LIST allowing a non-blocked app is also strictly stronger
        val strictlyStrongerSubset = FortressesConfig(
            listOf(
                FortressProfile.defaultEmergency(),
                blockListProfile.copy(
                    appMode = FortressAppMode.ALLOW_LIST,
                    allowedPackages = setOf("com.example.notes"),
                    blockedPackages = emptySet()
                )
            )
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateFortresses(base, strictlyStrongerSubset).isEmpty())

        // Switching BLOCK_LIST -> ALLOW_LIST that allows a previously blocked app must be flagged as weakened
        val leakedBlockedApp = FortressesConfig(
            listOf(
                FortressProfile.defaultEmergency(),
                blockListProfile.copy(
                    appMode = FortressAppMode.ALLOW_LIST,
                    allowedPackages = setOf("com.example.distraction"),
                    blockedPackages = emptySet()
                )
            )
        )
        assertEquals(
            setOf(LockTargetIds.fortress("study")),
            PolicyWeakeningDiffEvaluator.evaluateFortresses(base, leakedBlockedApp)
        )
    }

    @Test
    fun evaluateAppControls_flagsAppNewInstallsWhenChangingAllToCustom() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            lockNewInstallsUntilApproved = true,
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
            )
        )
        val draft = initial.copy(
            lockNewInstallsUntilApproved = false,
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                frozenCategories = setOf(com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_VPN)
            )
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, draft).contains(LockTargetIds.APP_NEW_INSTALLS))
    }

    @Test
    fun evaluateAppControls_flagsAppNewInstallsWhenRemovingCategoryOrPackageInCustomMode() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                frozenCategories = setOf(com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_VPN),
                customPackages = setOf("com.discord")
            )
        )
        val removedCat = initial.copy(
            newInstallFreezeConfig = initial.newInstallFreezeConfig.copy(frozenCategories = emptySet())
        )
        val removedPkg = initial.copy(
            newInstallFreezeConfig = initial.newInstallFreezeConfig.copy(customPackages = emptySet())
        )
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, removedCat).contains(LockTargetIds.APP_NEW_INSTALLS))
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, removedPkg).contains(LockTargetIds.APP_NEW_INSTALLS))
    }

    @Test
    fun evaluateAppControls_doesNotFlagAppNewInstallsWhenAddingCategoryOrSwitchingCustomToAll() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                frozenCategories = setOf(com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_VPN)
            )
        )
        val addedCat = initial.copy(
            newInstallFreezeConfig = initial.newInstallFreezeConfig.copy(
                frozenCategories = setOf(
                    com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_VPN,
                    com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_PROXY_BROWSERS
                )
            )
        )
        val switchedToAll = initial.copy(
            lockNewInstallsUntilApproved = true,
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
            )
        )
        org.junit.Assert.assertFalse(PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, addedCat).contains(LockTargetIds.APP_NEW_INSTALLS))
        org.junit.Assert.assertFalse(PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, switchedToAll).contains(LockTargetIds.APP_NEW_INSTALLS))
    }

    @Test
    fun evaluateFortresses_disablingKioskOrStrictNoEarlyUnlock_flaggedAsWeakening() {
        val baseProfile = FortressProfile(
            id = "deep_kiosk",
            name = "Deep Kiosk",
            durationMinutes = 60,
            isEmergency = false,
            isInternetCutEnabled = true,
            allowedPackages = setOf("com.xodo.pdf.reader"),
            isKioskModeEnabled = true,
            isStrictNoEarlyUnlock = true
        )
        val initial = FortressesConfig.default().upsert(baseProfile)

        val kioskDisabled = FortressesConfig.default().upsert(baseProfile.copy(isKioskModeEnabled = false))
        assertTrue(LockTargetIds.fortress("deep_kiosk") in PolicyWeakeningDiffEvaluator.evaluateFortresses(initial, kioskDisabled))

        val strictDisabled = FortressesConfig.default().upsert(baseProfile.copy(isStrictNoEarlyUnlock = false))
        assertTrue(LockTargetIds.fortress("deep_kiosk") in PolicyWeakeningDiffEvaluator.evaluateFortresses(initial, strictDisabled))
    }

    @Test
    fun evaluateAppControls_unfreezingAnyApp_emitsGlobalAppUnfreezeTarget() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            customBlacklistPackages = setOf("com.example.distracting")
        )
        val draft = initial.copy(customBlacklistPackages = emptySet())
        val weakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, draft)
        assertTrue(LockTargetIds.appFreeze247("com.example.distracting") in weakened)
        assertTrue(LockTargetIds.APP_UNFREEZE_GLOBAL in weakened)
    }

    @Test
    fun evaluateAppControls_freezingNewApp_doesNotEmitGlobalAppUnfreezeTarget() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(customBlacklistPackages = emptySet())
        val draft = initial.copy(customBlacklistPackages = setOf("com.example.newfreeze"))
        val weakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, draft)
        org.junit.Assert.assertFalse(LockTargetIds.APP_UNFREEZE_GLOBAL in weakened)
    }

    @Test
    fun evaluateAppControls_looseningDailyTimer_emitsGlobalAppUnfreezeTarget() {
        val initial = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.example.social" to 30)
            )
        )
        val draft = initial.copy(
            appTimerConfig = initial.appTimerConfig.copy(
                dailyLimitsMinutes = mapOf("com.example.social" to 60)
            )
        )
        val weakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initial, draft)
        assertTrue(LockTargetIds.appDailyTimer("com.example.social") in weakened)
        assertTrue(LockTargetIds.APP_UNFREEZE_GLOBAL in weakened)
    }

    @Test
    fun evaluateFortresses_blockListToAllowListDisablingStrictTimer_flaggedAsWeakening() {
        val blockStrict = FortressProfile(
            id = "focus_block",
            name = "Focus Block",
            durationMinutes = 30,
            isEmergency = false,
            isInternetCutEnabled = false,
            appMode = com.drmohammed.antiporn.fortress.model.FortressAppMode.BLOCK_LIST,
            blockedPackages = setOf("com.social.bad"),
            isStrictNoEarlyUnlock = true
        )
        val allowNonStrict = blockStrict.copy(
            appMode = com.drmohammed.antiporn.fortress.model.FortressAppMode.ALLOW_LIST,
            allowedPackages = setOf("com.reader.good"),
            blockedPackages = emptySet(),
            isStrictNoEarlyUnlock = false
        )
        val initial = FortressesConfig.default().upsert(blockStrict)
        val draft = FortressesConfig.default().upsert(allowNonStrict)
        assertTrue(LockTargetIds.fortress("focus_block") in PolicyWeakeningDiffEvaluator.evaluateFortresses(initial, draft))
    }

    @Test
    fun otherSettingsUiPolarityInversion_preventOffMapsToAllowTrueAndTriggersWeakening() {
        // Stored protected state: allow=false -> UI "Prevent" switch is ON (true)
        assertTrue(com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toPreventSwitchChecked(false))
        org.junit.Assert.assertFalse(com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toPreventSwitchChecked(true))

        val protectedBase = DevicePolicyBundle(
            isClearAppDataAllowed = com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toStoredAllowFlag(true),
            isDualAppsAllowed = com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toStoredAllowFlag(true)
        )
        // Turning "Prevent" OFF (preventChecked=false) -> stored allowFlag=true -> weakening detected!
        val weakenedDraft = protectedBase.copy(
            isClearAppDataAllowed = com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toStoredAllowFlag(false),
            isDualAppsAllowed = com.drmohammed.antiporn.ui.control.other.OtherSettingsUiPolarity.toStoredAllowFlag(false)
        )
        assertEquals(
            setOf(LockTargetIds.OTHER_CLEAR_DATA, LockTargetIds.OTHER_DUAL_APPS),
            PolicyWeakeningDiffEvaluator.evaluateOtherSettings(protectedBase, weakenedDraft)
        )

        // Turning "Prevent" ON (preventChecked=true) -> stored allowFlag=false -> strengthening (no weakening)
        assertTrue(PolicyWeakeningDiffEvaluator.evaluateOtherSettings(weakenedDraft, protectedBase).isEmpty())
    }

    @Test
    fun strengthenedTargetsDetectsFortressDurationIncreaseAndIgnoresWeakening() {
        val baseEmergency = FortressProfile.defaultEmergency().copy(durationMinutes = 60)
        val longerEmergency = baseEmergency.copy(durationMinutes = 240)
        val basePolicy = DevicePolicyBundle(fortressesConfig = FortressesConfig.default().upsert(baseEmergency))
        val strongerPolicy = DevicePolicyBundle(fortressesConfig = FortressesConfig.default().upsert(longerEmergency))

        assertEquals(
            setOf(LockTargetIds.FORTRESS_EMERGENCY),
            PolicyWeakeningDiffEvaluator.strengthenedTargets(basePolicy, strongerPolicy)
        )
        assertTrue(PolicyWeakeningDiffEvaluator.strengthenedTargets(strongerPolicy, basePolicy).isEmpty())
    }
}
