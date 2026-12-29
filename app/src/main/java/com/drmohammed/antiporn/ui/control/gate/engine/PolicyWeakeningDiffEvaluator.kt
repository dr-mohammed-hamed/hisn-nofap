package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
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
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaDhikrPaceGuard
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import java.util.Locale

/**
 * Pure stateless evaluator determining which [LockTargetIds] are weakened when transitioning
 * from an [initial] policy state to a [draft] policy state.
 *
 * Strengthening changes (e.g. enabling a shield, adding blocked sites, tightening schedules,
 * lowering daily app quotas) return an empty set so users can always increase protection freely.
 */
object PolicyWeakeningDiffEvaluator {

    private const val MINUTES_PER_DAY = 24 * 60

    fun weakenedTargets(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val weakened = linkedSetOf<String>()
        weakened += evaluateWebFilter(initial, draft)
        weakened += evaluateCurfew(initial, draft)
        weakened += evaluateOtherSettings(initial, draft)
        weakened += evaluateFortresses(initial.fortressesConfig, draft.fortressesConfig)
        weakened += evaluateAppControls(initial, draft)
        weakened += evaluateWaqfa(initial.waqfaConfig, draft.waqfaConfig)
        weakened += evaluateHiddenBrowser(initial.hiddenBrowserShieldConfig, draft.hiddenBrowserShieldConfig)
        weakened += evaluateWordShield(initial.wordShieldConfig, draft.wordShieldConfig)
        return weakened
    }

    /**
     * Symmetric check: returns targets that were strengthened (tightened) when moving
     * from [initial] to [draft]. Defined cleanly as targets weakened in the reverse direction
     * (draft -> initial) that are not also weakened in the forward direction.
     */
    fun strengthenedTargets(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val forwardWeakened = weakenedTargets(initial, draft)
        val reverseWeakened = weakenedTargets(draft, initial)
        return reverseWeakened - forwardWeakened
    }

    fun evaluateWebFilter(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val out = linkedSetOf<String>()
        val initDns = normalizeHost(initial.dnsHost)
        val draftDns = normalizeHost(draft.dnsHost)
        if (initDns != draftDns) {
            out += LockTargetIds.WEB_DNS
        }

        // Mode weakening: Whitelist (2) -> Blocklist (1) or Off (0), Blocklist (1) -> Off (0)
        if (draft.browserFilterMode < initial.browserFilterMode) {
            out += LockTargetIds.WEB_SITE_MODE
        }

        val initBlocked = normalizeDomainSet(initial.customBlockedUrls)
        val draftBlocked = normalizeDomainSet(draft.customBlockedUrls)
        val initAllowed = normalizeDomainSet(initial.customAllowedUrls)
        val draftAllowed = normalizeDomainSet(draft.customAllowedUrls)
        if (!draftBlocked.containsAll(initBlocked) || !initAllowed.containsAll(draftAllowed)) {
            out += LockTargetIds.WEB_SITE_RULES
        }

        if (initial.isBlockExternalVpnEnabled && !draft.isBlockExternalVpnEnabled) {
            out += LockTargetIds.WEB_EXTERNAL_VPN
        }
        if (initial.isIncognitoBlocked && !draft.isIncognitoBlocked) {
            out += LockTargetIds.WEB_INCOGNITO
        }
        if (initial.isYouTubeRestrictedModeEnabled && !draft.isYouTubeRestrictedModeEnabled) {
            out += LockTargetIds.WEB_YOUTUBE_RESTRICTED
        }
        if (initial.isForceGoogleSearchEnabled && !draft.isForceGoogleSearchEnabled) {
            out += LockTargetIds.WEB_FORCE_GOOGLE
        }
        if (initial.isFullSystemFilteringEnabled && !draft.isFullSystemFilteringEnabled) {
            out += LockTargetIds.WEB_FULL_SYSTEM
        }
        if (initial.isAdBlockingEnabled && !draft.isAdBlockingEnabled) {
            out += LockTargetIds.WEB_BLOCK_ADS
        }
        if (initial.isLocalVpnFallbackEnabled && !draft.isLocalVpnFallbackEnabled) {
            out += LockTargetIds.WEB_LOCAL_VPN_FALLBACK
        }
        if (isUnmanagedBrowserGuardWeakened(initial.unmanagedBrowserGuardConfig, draft.unmanagedBrowserGuardConfig)) {
            out += LockTargetIds.WEB_SITE_RULES
        }
        if (com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(
                initial.effectiveNewInstallFreezeConfig(),
                draft.effectiveNewInstallFreezeConfig()
            )
        ) {
            out += LockTargetIds.APP_NEW_INSTALLS
        }
        return out
    }

    private fun isUnmanagedBrowserGuardWeakened(
        initial: com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig,
        draft: com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
    ): Boolean {
        val initNorm = initial.normalized()
        val draftNorm = draft.normalized()
        if (initNorm.isEnabled && !draftNorm.isEnabled) return true
        if (!initNorm.isEnabled) return false
        if (unmanagedReactionStrength(draftNorm.defaultReaction) < unmanagedReactionStrength(initNorm.defaultReaction)) {
            return true
        }
        val allPkgs = initNorm.perBrowserReactions.keys + draftNorm.perBrowserReactions.keys
        for (pkg in allPkgs) {
            if (unmanagedReactionStrength(draftNorm.reactionFor(pkg)) < unmanagedReactionStrength(initNorm.reactionFor(pkg))) {
                return true
            }
        }
        return false
    }

    private fun unmanagedReactionStrength(
        reaction: com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
    ): Int = when (reaction) {
        com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction.ALLOW_UNRESTRICTED -> 0
        com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction.BACK_THEN_HOME -> 1
        com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction.EXIT_HOME -> 2
        com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction.SUSPEND_BROWSER -> 3
    }

    fun evaluateCurfew(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isCurfewEnabled && !draft.isCurfewEnabled) {
            out += LockTargetIds.CURFEW_MASTER
        }
        if (initial.isWeekendCurfewEnabled && !draft.isWeekendCurfewEnabled) {
            out += LockTargetIds.CURFEW_WEEKEND
        }
        if (initial.isCurfewEnabled && !coversDailyWindow(
                initial.curfewStartHour, initial.curfewStartMinute,
                initial.curfewEndHour, initial.curfewEndMinute,
                draft.curfewStartHour, draft.curfewStartMinute,
                draft.curfewEndHour, draft.curfewEndMinute
            )
        ) {
            out += LockTargetIds.CURFEW_SCHEDULE
        }
        if (initial.isWeekendCurfewEnabled && !coversDailyWindow(
                initial.weekendCurfewStartHour, initial.weekendCurfewStartMinute,
                initial.weekendCurfewEndHour, initial.weekendCurfewEndMinute,
                draft.weekendCurfewStartHour, draft.weekendCurfewStartMinute,
                draft.weekendCurfewEndHour, draft.weekendCurfewEndMinute
            )
        ) {
            out += LockTargetIds.CURFEW_WEEKEND
        }
        if (initial.curfewAppMode == FortressAppMode.ALLOW_LIST &&
            draft.curfewAppMode == FortressAppMode.BLOCK_LIST
        ) {
            out += LockTargetIds.CURFEW_APP_MODE
        }
        val initInternetKill = initial.curfewAppMode == FortressAppMode.ALLOW_LIST && initial.isVpnBlackholeEnabled
        val draftInternetKill = draft.curfewAppMode == FortressAppMode.ALLOW_LIST && draft.isVpnBlackholeEnabled
        if (initInternetKill && !draftInternetKill) {
            out += LockTargetIds.CURFEW_INTERNET_KILL
        }

        val addedAllowed = draft.customCurfewWhitelistPackages - initial.customCurfewWhitelistPackages
        val addedBypass = draft.curfewVpnBypassPackages - initial.curfewVpnBypassPackages
        val removedBlocked = initial.customCurfewBlacklistPackages - draft.customCurfewBlacklistPackages
        if (addedAllowed.isNotEmpty() || addedBypass.isNotEmpty() || removedBlocked.isNotEmpty()) {
            out += LockTargetIds.CURFEW_APPS
        }
        for (pkg in addedAllowed + addedBypass + removedBlocked) {
            if (pkg.isNotBlank()) {
                out += LockTargetIds.appCurfewAllow(pkg)
            }
        }
        return out
    }

    fun evaluateOtherSettings(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isDateTimeLocked && !draft.isDateTimeLocked) {
            out += LockTargetIds.OTHER_DATETIME
        }
        if (initial.timeZoneId.trim() != draft.timeZoneId.trim()) {
            out += LockTargetIds.OTHER_TIMEZONE
        }
        if (!initial.isClearAppDataAllowed && draft.isClearAppDataAllowed) {
            out += LockTargetIds.OTHER_CLEAR_DATA
        }
        if (!initial.isDualAppsAllowed && draft.isDualAppsAllowed) {
            out += LockTargetIds.OTHER_DUAL_APPS
        }
        if (initial.isTetheringBlocked && !draft.isTetheringBlocked) {
            out += LockTargetIds.OTHER_TETHERING
        }
        if (initial.isBackgroundKeepAliveEnabled && !draft.isBackgroundKeepAliveEnabled) {
            out += LockTargetIds.OTHER_KEEP_ALIVE
        }
        if (initial.isRecentsLockGuardEnabled && !draft.isRecentsLockGuardEnabled) {
            out += LockTargetIds.OTHER_RECENTS_GUARD
        }
        return out
    }

    fun evaluateFortresses(initial: FortressesConfig, draft: FortressesConfig): Set<String> {
        val out = linkedSetOf<String>()
        val initMap = initial.getAllOrdered().associateBy { it.id }
        val draftMap = draft.getAllOrdered().associateBy { it.id }
        for ((id, initProfile) in initMap) {
            val targetId = if (initProfile.isEmergency || id == FortressProfile.EMERGENCY_FORTRESS_ID) {
                LockTargetIds.FORTRESS_EMERGENCY
            } else {
                LockTargetIds.fortress(id)
            }
            val draftProfile = draftMap[id]
            if (draftProfile == null || isFortressWeakened(initProfile, draftProfile)) {
                out += targetId
            }
        }
        return out
    }

    private fun isFortressWeakened(initial: FortressProfile, draft: FortressProfile): Boolean {
        val initNorm = initial.normalized()
        val draftNorm = draft.normalized()
        if (draftNorm.durationMinutes < initNorm.durationMinutes) return true
        if (initNorm.appMode == FortressAppMode.ALLOW_LIST && draftNorm.appMode == FortressAppMode.BLOCK_LIST) {
            return true
        }
        if (initNorm.appMode == FortressAppMode.BLOCK_LIST && draftNorm.appMode == FortressAppMode.ALLOW_LIST) {
            if (initNorm.blockedPackages.any { it in draftNorm.allowedPackages }) return true
            return initNorm.isStrictNoEarlyUnlock && !draftNorm.isStrictNoEarlyUnlock
        }
        if (initNorm.isInternetCutEnabled && !draftNorm.isInternetCutEnabled) return true
        if (initNorm.isKioskModeEnabled && !draftNorm.isKioskModeEnabled) return true
        if (initNorm.isStrictNoEarlyUnlock && !draftNorm.isStrictNoEarlyUnlock) return true
        if (draftNorm.allowedPackages.any { it !in initNorm.allowedPackages }) return true
        if (draftNorm.vpnBypassPackages.any { it !in initNorm.vpnBypassPackages }) return true
        if (initNorm.blockedPackages.any { it !in draftNorm.blockedPackages }) return true
        return false
    }

    fun evaluateAppControls(initial: DevicePolicyBundle, draft: DevicePolicyBundle): Set<String> {
        val out = linkedSetOf<String>()
        if (com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(
                initial.effectiveNewInstallFreezeConfig(),
                draft.effectiveNewInstallFreezeConfig()
            )
        ) {
            out += LockTargetIds.APP_NEW_INSTALLS
        }

        // Removed 24/7 app freeze
        for (pkg in initial.customBlacklistPackages - draft.customBlacklistPackages) {
            out += LockTargetIds.appFreeze247(pkg)
        }
        // Removed app protection (anti-uninstall / anti-stop)
        for (pkg in initial.protectedAppPackages - draft.protectedAppPackages) {
            out += LockTargetIds.appProtect(pkg)
        }

        // App timer config
        val initTimer = initial.appTimerConfig
        val draftTimer = draft.appTimerConfig
        if (draftTimer.sessionCooldownMinutes < initTimer.sessionCooldownMinutes) {
            out += LockTargetIds.APP_SESSION_COOLDOWN
        }
        if (initTimer.isEnabled && !draftTimer.isEnabled) {
            initTimer.dailyLimitsMinutes.keys.forEach { out += LockTargetIds.appDailyTimer(it) }
            initTimer.maxSessionMinutes.keys.forEach { out += LockTargetIds.appSessionLimit(it) }
            initTimer.appGroups.filter { it.isEnabled }.forEach { out += LockTargetIds.appGroup(it.id) }
            out += LockTargetIds.APP_SESSION_COOLDOWN
        } else {
            for ((pkg, initLimit) in initTimer.dailyLimitsMinutes) {
                val draftLimit = draftTimer.dailyLimitsMinutes[pkg]
                if (draftLimit == null || draftLimit > initLimit) {
                    out += LockTargetIds.appDailyTimer(pkg)
                }
            }
            for ((pkg, initSession) in initTimer.maxSessionMinutes) {
                val draftSession = draftTimer.maxSessionMinutes[pkg]
                if (draftSession == null || draftSession > initSession) {
                    out += LockTargetIds.appSessionLimit(pkg)
                }
            }
            val draftGroups = draftTimer.appGroups.associateBy { it.id }
            for (initGroup in initTimer.appGroups) {
                if (!initGroup.isEnabled) continue
                val draftGroup = draftGroups[initGroup.id]
                if (draftGroup == null || isAppGroupWeakened(initGroup, draftGroup)) {
                    out += LockTargetIds.appGroup(initGroup.id)
                }
            }
        }

        // App schedules
        out += evaluateAppSchedules(initial.appScheduleConfig, draft.appScheduleConfig)
        val hasAnyAppRestrictionWeakening = out.any { id ->
            id.startsWith("opt:app:") ||
                id.startsWith("opt:app_group:") ||
                id == LockTargetIds.APP_SESSION_COOLDOWN
        }
        if (hasAnyAppRestrictionWeakening) {
            out += LockTargetIds.APP_UNFREEZE_GLOBAL
        }
        return out
    }

    private fun isAppGroupWeakened(initial: AppTimerGroup, draft: AppTimerGroup): Boolean {
        if (initial.isEnabled && !draft.isEnabled) return true
        if (draft.dailyLimitMinutes > initial.dailyLimitMinutes) return true
        if (initial.packages.any { it !in draft.packages }) return true
        return false
    }

    private fun evaluateAppSchedules(initial: AppScheduleConfig, draft: AppScheduleConfig): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isEnabled && !draft.isEnabled) {
            initial.appSchedules.forEach { (pkg, windows) ->
                if (windows.any { it.isEnabled && it.isValid() }) {
                    out += LockTargetIds.appSchedule(pkg)
                }
            }
            return out
        }
        for ((pkg, initWindows) in initial.appSchedules) {
            val activeInit = initWindows.filter { it.isEnabled && it.isValid() }
            if (activeInit.isEmpty()) continue
            val activeDraft = draft.appSchedules[pkg].orEmpty().filter { it.isEnabled && it.isValid() }
            if (!coversScheduleWindows(activeInit, activeDraft)) {
                out += LockTargetIds.appSchedule(pkg)
            }
        }
        return out
    }

    fun evaluateWaqfa(initial: WaqfaConfig, draft: WaqfaConfig): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isEnabled && !draft.isEnabled) {
            out += LockTargetIds.WAQFA_MASTER
        }
        if (initial.targetPackages.any { it !in draft.targetPackages }) {
            out += LockTargetIds.WAQFA_APPS
        }
        val initialMinPaceMs = WaqfaDhikrPaceGuard.recommendedMinIntervalForConfig(initial)
        val draftMinPaceMs = WaqfaDhikrPaceGuard.recommendedMinIntervalForConfig(draft)
        if (initial.pauseMode != draft.pauseMode ||
            draft.dhikrTargetCount < initial.dhikrTargetCount ||
            draft.dhikrRapidTapAction.strictnessRank < initial.dhikrRapidTapAction.strictnessRank ||
            (initial.pauseMode == WaqfaPauseMode.DHIKR_COUNTER && draftMinPaceMs < initialMinPaceMs)
        ) {
            out += LockTargetIds.WAQFA_PAUSE_MODE
        }
        if (initial.isProgressiveDelayEnabled && !draft.isProgressiveDelayEnabled) {
            out += LockTargetIds.WAQFA_PROGRESSIVE_DELAY
        }
        if (initial.isReasonRequired && !draft.isReasonRequired) {
            out += LockTargetIds.WAQFA_REASON_REQUIRED
        }
        if (!initial.allowCustomDuration && draft.allowCustomDuration) {
            out += LockTargetIds.WAQFA_CUSTOM_DURATION
        }
        if (!initial.allowOpenSession && draft.allowOpenSession) {
            out += LockTargetIds.WAQFA_OPEN_SESSION
        }
        val reactionWeakened = waqfaReactionRank(draft.timeoutReactionType) <
            waqfaReactionRank(initial.timeoutReactionType)
        val cooldownWeakened = initial.timeoutReactionType == WaqfaTimeoutReactionType.EXIT_AND_FREEZE &&
            draft.timeoutReactionType == WaqfaTimeoutReactionType.EXIT_AND_FREEZE &&
            draft.cooldownMinutes < initial.cooldownMinutes
        val initMaxDur = initial.quickDurationsMinutes.maxOrNull() ?: 0
        val draftMaxDur = draft.quickDurationsMinutes.maxOrNull() ?: 0
        if (reactionWeakened || cooldownWeakened || draftMaxDur > initMaxDur) {
            out += LockTargetIds.WAQFA_REACTION_COOLDOWN
        }
        return out
    }

    fun evaluateHiddenBrowser(
        initial: HiddenBrowserShieldConfig,
        draft: HiddenBrowserShieldConfig
    ): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isEnabled && !draft.isEnabled) {
            out += LockTargetIds.HB_MASTER
        }
        val appsWeakened = initial.appRules.any { (pkg, initMode) ->
            val draftMode = draft.appRules[pkg]
            draftMode == null || isHiddenBrowserModeWeakened(initMode, draftMode)
        }
        if (appsWeakened) {
            out += LockTargetIds.HB_APPS
        }
        val reactionWeakened = hbReactionRank(draft.reaction) < hbReactionRank(initial.reaction)
        val freezeShortened = draft.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE &&
            initial.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE &&
            draft.freezeDurationMinutes < initial.freezeDurationMinutes
        val fortressTargetChanged = initial.reaction == HiddenBrowserReaction.APPLY_FORTRESS &&
            draft.reaction == HiddenBrowserReaction.APPLY_FORTRESS &&
            normalizeTargetFortressId(initial.targetFortressId) !=
            normalizeTargetFortressId(draft.targetFortressId)
        if (reactionWeakened || freezeShortened || fortressTargetChanged) {
            out += LockTargetIds.HB_REACTION
        }
        return out
    }

    fun evaluateWordShield(initial: WordShieldConfig, draft: WordShieldConfig): Set<String> {
        val out = linkedSetOf<String>()
        if (initial.isEnabled && !draft.isEnabled) {
            out += LockTargetIds.WS_MASTER
        }
        val initWords = initial.blockedWords
            .map { WordShieldConfig.canonicalWordKey(it) }
            .filter { it.length >= WordShieldConfig.MIN_NORMALIZED_WORD_LENGTH }
            .toSet()
        val draftWords = draft.blockedWords
            .map { WordShieldConfig.canonicalWordKey(it) }
            .filter { it.length >= WordShieldConfig.MIN_NORMALIZED_WORD_LENGTH }
            .toSet()
        if (!draftWords.containsAll(initWords)) {
            out += LockTargetIds.WS_WORDS
        }
        val reactionWeakened = wsReactionRank(draft.reaction) < wsReactionRank(initial.reaction)
        val freezeShortened = draft.reaction == WordShieldReaction.EXIT_AND_FREEZE &&
            initial.reaction == WordShieldReaction.EXIT_AND_FREEZE &&
            draft.freezeDurationMinutes < initial.freezeDurationMinutes
        val fortressTargetChanged = initial.reaction == WordShieldReaction.APPLY_FORTRESS &&
            draft.reaction == WordShieldReaction.APPLY_FORTRESS &&
            normalizeTargetFortressId(initial.targetFortressId) !=
            normalizeTargetFortressId(draft.targetFortressId)
        if (reactionWeakened || freezeShortened || fortressTargetChanged) {
            out += LockTargetIds.WS_REACTION
        }
        val scopeModeWeakened = initial.scopeMode == WordShieldScopeMode.ALL_APPS &&
            draft.scopeMode == WordShieldScopeMode.SMART_AUTO
        val targetsRemoved = initial.targetPackages.any { it !in draft.targetPackages }
        val exclusionsAdded = if (
            initial.scopeMode == WordShieldScopeMode.SMART_AUTO &&
            draft.scopeMode == WordShieldScopeMode.ALL_APPS
        ) {
            draft.excludedPackages.any {
                it !in initial.excludedPackages &&
                    (it in initial.targetPackages ||
                        it in com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver.DEFAULT_SMART_SCOPE_PACKAGES)
            }
        } else {
            draft.excludedPackages.any { it !in initial.excludedPackages }
        }
        if (scopeModeWeakened || targetsRemoved || exclusionsAdded) {
            out += LockTargetIds.WS_SCOPE
        }
        return out
    }

    private fun waqfaReactionRank(type: WaqfaTimeoutReactionType): Int = when (type) {
        WaqfaTimeoutReactionType.NOTIFY_ONLY -> 0
        WaqfaTimeoutReactionType.EXIT_ONLY -> 1
        WaqfaTimeoutReactionType.EXIT_AND_FREEZE -> 2
    }

    private fun hbReactionRank(type: HiddenBrowserReaction): Int = when (type) {
        HiddenBrowserReaction.CLOSE_ONLY -> 0
        HiddenBrowserReaction.EXIT_AND_FREEZE -> 1
        HiddenBrowserReaction.APPLY_FORTRESS -> 2
    }

    private fun wsReactionRank(type: WordShieldReaction): Int = when (type) {
        WordShieldReaction.ERASE_ONLY -> 0
        WordShieldReaction.EXIT_ONLY -> 1
        WordShieldReaction.EXIT_AND_FREEZE -> 2
        WordShieldReaction.APPLY_FORTRESS -> 3
    }

    private fun isHiddenBrowserModeWeakened(
        initial: HiddenBrowserBlockMode,
        draft: HiddenBrowserBlockMode
    ): Boolean = initial == HiddenBrowserBlockMode.BOTH && draft != HiddenBrowserBlockMode.BOTH ||
        (initial != draft && draft != HiddenBrowserBlockMode.BOTH)

    private fun normalizeHost(host: String): String = host.trim().lowercase(Locale.ROOT)

    private fun normalizeTargetFortressId(targetFortressId: String?): String =
        targetFortressId?.trim()?.ifEmpty { null } ?: FortressProfile.EMERGENCY_FORTRESS_ID

    private fun normalizeDomainSet(values: Set<String>): Set<String> =
        values.mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf { d -> d.isNotEmpty() } }.toSet()

    /**
     * Exact minute-level coverage check supporting cross-midnight windows (e.g. 23:00 -> 07:00).
     * Returns true iff every minute covered by the initial window is still covered by the draft window.
     */
    internal fun coversDailyWindow(
        initStartHour: Int,
        initStartMin: Int,
        initEndHour: Int,
        initEndMin: Int,
        draftStartHour: Int,
        draftStartMin: Int,
        draftEndHour: Int,
        draftEndMin: Int
    ): Boolean {
        val initMask = buildMinuteMask(
            initStartHour.coerceIn(0, 23) * 60 + initStartMin.coerceIn(0, 59),
            initEndHour.coerceIn(0, 23) * 60 + initEndMin.coerceIn(0, 59)
        )
        val draftMask = buildMinuteMask(
            draftStartHour.coerceIn(0, 23) * 60 + draftStartMin.coerceIn(0, 59),
            draftEndHour.coerceIn(0, 23) * 60 + draftEndMin.coerceIn(0, 59)
        )
        for (m in 0 until MINUTES_PER_DAY) {
            if (initMask[m] && !draftMask[m]) return false
        }
        return true
    }

    internal fun windowDurationMinutes(
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int
    ): Int {
        val start = startHour.coerceIn(0, 23) * 60 + startMinute.coerceIn(0, 59)
        val end = endHour.coerceIn(0, 23) * 60 + endMinute.coerceIn(0, 59)
        if (start == end) return 0
        return if (end > start) end - start else (MINUTES_PER_DAY - start) + end
    }

    private fun buildMinuteMask(startMin: Int, endMin: Int): BooleanArray {
        val mask = BooleanArray(MINUTES_PER_DAY)
        if (startMin == endMin) return mask
        if (endMin > startMin) {
            for (m in startMin until endMin) mask[m] = true
        } else {
            for (m in startMin until MINUTES_PER_DAY) mask[m] = true
            for (m in 0 until endMin) mask[m] = true
        }
        return mask
    }

    private fun coversScheduleWindows(
        initial: List<AppScheduleWindow>,
        draft: List<AppScheduleWindow>
    ): Boolean {
        val initWeek = Array(7) { BooleanArray(MINUTES_PER_DAY) }
        val draftWeek = Array(7) { BooleanArray(MINUTES_PER_DAY) }
        markWeek(initWeek, initial)
        markWeek(draftWeek, draft)
        for (day in 0 until 7) {
            for (m in 0 until MINUTES_PER_DAY) {
                if (initWeek[day][m] && !draftWeek[day][m]) return false
            }
        }
        return true
    }

    private fun markWeek(week: Array<BooleanArray>, windows: List<AppScheduleWindow>) {
        for (w in windows) {
            val s = w.startMinuteOfDay
            val e = w.endMinuteOfDay
            for (day in 0 until 7) {
                if ((w.daysOfWeekMask and (1 shl day)) == 0) continue
                if (e > s) {
                    for (m in s until e) week[day][m] = true
                } else {
                    for (m in s until MINUTES_PER_DAY) week[day][m] = true
                    val nextDay = (day + 1) % 7
                    for (m in 0 until e) week[nextDay][m] = true
                }
            }
        }
    }
}
