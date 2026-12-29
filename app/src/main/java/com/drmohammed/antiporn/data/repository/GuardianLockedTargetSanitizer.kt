package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds

/**
 * Result of enforcing [DevicePolicyBundle.guardianLockedTargets] against a Ward's draft policy.
 */
data class SanitizationResult(
    val policy: DevicePolicyBundle,
    val blockedTargetIds: Set<String>
)

/**
 * Pure second-line defense reverting any weakening to targets protected by
 * [DevicePolicyBundle.guardianLockedTargets] unless authorized by an active ready grant.
 *
 * Strengthening changes are never reverted. `HARD_LOCKED` targets always revert.
 */
object GuardianLockedTargetSanitizer {

    internal const val PREFIX_FORTRESS = "opt:fortress:"
    internal const val PREFIX_APP_GROUP = "opt:app_group:"
    internal const val PREFIX_APP = "opt:app:"
    internal const val SUFFIX_CURFEW_ALLOW = ":curfew_allow"

    fun sanitize(
        sanitized: DevicePolicyBundle,
        current: DevicePolicyBundle,
        hasValidReadyGrant: (targetId: String) -> Boolean
    ): SanitizationResult {
        if (!current.isEffectivelySupervised || current.guardianLockedTargets.isEmpty()) {
            return SanitizationResult(sanitized, emptySet())
        }

        val weakened = PolicyWeakeningDiffEvaluator.weakenedTargets(current, sanitized)
        val blocked = linkedSetOf<String>()
        var result = sanitized

        val orderedEntries = current.guardianLockedTargets.entries.sortedWith(
            compareBy({ if (it.key.startsWith("page:")) 0 else 1 }, { it.key })
        )

        for ((targetId, modeWire) in orderedEntries) {
            val mode = GuardianTargetLockMode.fromWireValue(modeWire) ?: continue
            if (!isTargetWeakened(targetId, weakened, current, sanitized)) continue
            if (mode == GuardianTargetLockMode.APPROVAL_REQUIRED && hasValidReadyGrant(targetId)) continue

            blocked += targetId
            result = revertTarget(targetId, result, current)
        }

        return SanitizationResult(result, blocked)
    }

    /**
     * Identifies weakened targets whose active ready Guardian approval grant must be consumed
     * immediately after a self-control policy save is committed.
     */
    internal fun findTargetsToConsumeAfterSave(
        previous: DevicePolicyBundle,
        updated: DevicePolicyBundle,
        candidateTargetIds: Set<String> = emptySet(),
        hasValidReadyGrant: (targetId: String) -> Boolean
    ): Set<String> {
        if (!previous.isEffectivelySupervised) return emptySet()
        val weakened = PolicyWeakeningDiffEvaluator.weakenedTargets(previous, updated)
        val candidates = linkedSetOf<String>().apply {
            addAll(weakened)
            addAll(previous.guardianLockedTargets.keys)
            addAll(candidateTargetIds)
        }
        return candidates.filterTo(linkedSetOf()) { targetId ->
            isTargetWeakened(targetId, weakened, previous, updated) && hasValidReadyGrant(targetId)
        }
    }

    private fun isTargetWeakened(
        targetId: String,
        weakened: Set<String>,
        current: DevicePolicyBundle,
        draft: DevicePolicyBundle
    ): Boolean {
        if (targetId in weakened) return true
        return when (targetId) {
            LockTargetIds.PAGE_WEB_FILTER ->
                weakened.any { it in WEB_FILTER_TARGETS } ||
                    (current.isTelegramWebBlocked && !draft.isTelegramWebBlocked)
            LockTargetIds.PAGE_HIDDEN_BROWSER -> weakened.any { it in HIDDEN_BROWSER_TARGETS }
            LockTargetIds.PAGE_CURFEW ->
                weakened.any { it in CURFEW_TARGETS || (it.startsWith(PREFIX_APP) && it.endsWith(SUFFIX_CURFEW_ALLOW)) }
            LockTargetIds.PAGE_FORTRESSES ->
                weakened.any { it == LockTargetIds.FORTRESS_EMERGENCY || it.startsWith(PREFIX_FORTRESS) }
            LockTargetIds.APP_UNFREEZE_GLOBAL ->
                weakened.any {
                    it == LockTargetIds.APP_SESSION_COOLDOWN ||
                        it.startsWith(PREFIX_APP_GROUP) ||
                        it.startsWith(PREFIX_APP)
                }
            LockTargetIds.PAGE_APP_MANAGER ->
                weakened.any {
                    it == LockTargetIds.APP_NEW_INSTALLS ||
                        it == LockTargetIds.APP_SESSION_COOLDOWN ||
                        it.startsWith(PREFIX_APP_GROUP) ||
                        (it.startsWith(PREFIX_APP) && !it.endsWith(SUFFIX_CURFEW_ALLOW))
                } ||
                    (current.isScreenAiEnabledGlobally && !draft.isScreenAiEnabledGlobally) ||
                    isScreenAiProtectionLevelWeakened(current.screenAiProtectionLevel, draft.screenAiProtectionLevel) ||
                    isScreenAiSensitivityWeakened(current.screenAiSensitivity, draft.screenAiSensitivity) ||
                    !draft.customAiScanPackages.containsAll(current.customAiScanPackages) ||
                    draft.excludedAiScanPackages.any { it !in current.excludedAiScanPackages }
            LockTargetIds.PAGE_APP_GROUPS -> weakened.any { it.startsWith(PREFIX_APP_GROUP) }
            LockTargetIds.PAGE_WAQFA -> weakened.any { it in WAQFA_TARGETS }
            LockTargetIds.PAGE_WORD_SHIELD -> weakened.any { it in WORD_SHIELD_TARGETS }
            LockTargetIds.PAGE_PAGE_SHIELD -> isPageShieldWeakened(current.pageShieldConfig, draft.pageShieldConfig)
            LockTargetIds.PAGE_OTHER_SETTINGS -> weakened.any { it in OTHER_SETTINGS_TARGETS }
            else -> false
        }
    }

    private fun isScreenAiProtectionLevelWeakened(currentRaw: String, draftRaw: String): Boolean {
        val currentNorm = AiProtectionLevel.normalizeForRoundTrip(currentRaw)
        val draftNorm = AiProtectionLevel.normalizeForRoundTrip(draftRaw)
        if (currentNorm == draftNorm) return false
        val currentLevel = AiProtectionLevel.parseStrictOrNull(currentNorm)
        val draftLevel = AiProtectionLevel.parseStrictOrNull(draftNorm)
        if (currentLevel == null || draftLevel == null) return true
        return protectionLevelRank(draftLevel) < protectionLevelRank(currentLevel)
    }

    private fun protectionLevelRank(level: AiProtectionLevel): Int = when (level) {
        AiProtectionLevel.BALANCED -> 0
        AiProtectionLevel.STRICT -> 1
        AiProtectionLevel.MAXIMUM -> 2
    }

    private fun isScreenAiSensitivityWeakened(currentRaw: String, draftRaw: String): Boolean {
        val currentTrimmed = currentRaw.trim()
        val draftTrimmed = draftRaw.trim()
        if (currentTrimmed.equals(draftTrimmed, ignoreCase = true)) return false
        val currentSensitivity = if (currentTrimmed.isEmpty()) {
            AiSensitivity.BALANCED
        } else {
            AiSensitivity.parseStrictOrNull(currentTrimmed)
        }
        val draftSensitivity = if (draftTrimmed.isEmpty()) {
            AiSensitivity.BALANCED
        } else {
            AiSensitivity.parseStrictOrNull(draftTrimmed)
        }
        if (currentSensitivity == null || draftSensitivity == null) return true
        return sensitivityRank(draftSensitivity) < sensitivityRank(currentSensitivity)
    }

    private fun sensitivityRank(sensitivity: AiSensitivity): Int = when (sensitivity) {
        AiSensitivity.QUIET -> 0
        AiSensitivity.BALANCED -> 1
        AiSensitivity.STRICT -> 2
    }

    private fun isPageShieldWeakened(initial: PageShieldConfig, draft: PageShieldConfig): Boolean {
        if (initial.isEnabled && !draft.isEnabled) return true
        for ((pkg, initPolicy) in initial.appPolicies) {
            if (initPolicy.enabledPageIds.isEmpty()) continue
            val draftPolicy = draft.appPolicies[pkg] ?: return true
            if (!draftPolicy.enabledPageIds.containsAll(initPolicy.enabledPageIds)) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_ONLY
            ) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.freezeDurationMinutes < initPolicy.freezeDurationMinutes
            ) return true
        }
        return false
    }

    private fun revertTarget(
        targetId: String,
        target: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): DevicePolicyBundle = when (targetId) {
        LockTargetIds.PAGE_WEB_FILTER -> target.copy(
            dnsHost = current.dnsHost,
            browserFilterMode = current.browserFilterMode,
            customBlockedUrls = current.customBlockedUrls,
            customAllowedUrls = current.customAllowedUrls,
            isBlockExternalVpnEnabled = current.isBlockExternalVpnEnabled,
            isIncognitoBlocked = current.isIncognitoBlocked,
            isYouTubeRestrictedModeEnabled = current.isYouTubeRestrictedModeEnabled,
            isForceGoogleSearchEnabled = current.isForceGoogleSearchEnabled,
            isFullSystemFilteringEnabled = current.isFullSystemFilteringEnabled,
            isAdBlockingEnabled = current.isAdBlockingEnabled,
            isLocalVpnFallbackEnabled = current.isLocalVpnFallbackEnabled,
            isTelegramWebBlocked = current.isTelegramWebBlocked,
            unmanagedBrowserGuardConfig = current.unmanagedBrowserGuardConfig,
            newInstallFreezeConfig = if (
                com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(
                    current.effectiveNewInstallFreezeConfig(),
                    target.effectiveNewInstallFreezeConfig()
                )
            ) current.newInstallFreezeConfig else target.newInstallFreezeConfig
        )
        LockTargetIds.PAGE_HIDDEN_BROWSER -> target.copy(hiddenBrowserShieldConfig = current.hiddenBrowserShieldConfig)
        LockTargetIds.PAGE_CURFEW -> target.copy(
            isCurfewEnabled = current.isCurfewEnabled,
            curfewStartHour = current.curfewStartHour,
            curfewStartMinute = current.curfewStartMinute,
            curfewEndHour = current.curfewEndHour,
            curfewEndMinute = current.curfewEndMinute,
            isWeekendCurfewEnabled = current.isWeekendCurfewEnabled,
            weekendCurfewStartHour = current.weekendCurfewStartHour,
            weekendCurfewStartMinute = current.weekendCurfewStartMinute,
            weekendCurfewEndHour = current.weekendCurfewEndHour,
            weekendCurfewEndMinute = current.weekendCurfewEndMinute,
            curfewAppMode = current.curfewAppMode,
            isVpnBlackholeEnabled = current.isVpnBlackholeEnabled,
            customCurfewWhitelistPackages = current.customCurfewWhitelistPackages,
            curfewVpnBypassPackages = current.curfewVpnBypassPackages,
            customCurfewBlacklistPackages = current.customCurfewBlacklistPackages
        )
        LockTargetIds.PAGE_FORTRESSES -> target.copy(fortressesConfig = current.fortressesConfig)
        LockTargetIds.PAGE_APP_MANAGER -> target.copy(
            lockNewInstallsUntilApproved = current.lockNewInstallsUntilApproved,
            newInstallFreezeConfig = current.newInstallFreezeConfig,
            customBlacklistPackages = current.customBlacklistPackages,
            protectedAppPackages = current.protectedAppPackages,
            appTimerConfig = current.appTimerConfig,
            appScheduleConfig = current.appScheduleConfig,
            isScreenAiEnabledGlobally = current.isScreenAiEnabledGlobally,
            screenAiProtectionLevel = current.screenAiProtectionLevel,
            screenAiSensitivity = current.screenAiSensitivity,
            customAiScanPackages = current.customAiScanPackages,
            excludedAiScanPackages = current.excludedAiScanPackages
        )
        LockTargetIds.PAGE_APP_GROUPS -> target.copy(
            appTimerConfig = target.appTimerConfig.copy(
                isEnabled = if (current.appTimerConfig.isEnabled) true else target.appTimerConfig.isEnabled,
                appGroups = current.appTimerConfig.appGroups
            )
        )
        LockTargetIds.PAGE_WAQFA -> target.copy(waqfaConfig = current.waqfaConfig)
        LockTargetIds.PAGE_WORD_SHIELD -> target.copy(wordShieldConfig = current.wordShieldConfig)
        LockTargetIds.PAGE_PAGE_SHIELD -> target.copy(pageShieldConfig = current.pageShieldConfig)
        LockTargetIds.PAGE_OTHER_SETTINGS -> target.copy(
            isDateTimeLocked = current.isDateTimeLocked,
            timeZoneId = current.timeZoneId,
            isClearAppDataAllowed = current.isClearAppDataAllowed,
            isDualAppsAllowed = current.isDualAppsAllowed,
            isTetheringBlocked = current.isTetheringBlocked,
            isBackgroundKeepAliveEnabled = current.isBackgroundKeepAliveEnabled,
            isRecentsLockGuardEnabled = current.isRecentsLockGuardEnabled
        )
        LockTargetIds.WEB_DNS -> target.copy(dnsHost = current.dnsHost)
        LockTargetIds.WEB_SITE_MODE -> target.copy(browserFilterMode = current.browserFilterMode)
        LockTargetIds.WEB_SITE_RULES -> target.copy(
            customBlockedUrls = current.customBlockedUrls,
            customAllowedUrls = current.customAllowedUrls,
            unmanagedBrowserGuardConfig = current.unmanagedBrowserGuardConfig
        )
        LockTargetIds.WEB_EXTERNAL_VPN -> target.copy(isBlockExternalVpnEnabled = current.isBlockExternalVpnEnabled)
        LockTargetIds.WEB_INCOGNITO -> target.copy(isIncognitoBlocked = current.isIncognitoBlocked)
        LockTargetIds.WEB_YOUTUBE_RESTRICTED -> target.copy(isYouTubeRestrictedModeEnabled = current.isYouTubeRestrictedModeEnabled)
        LockTargetIds.WEB_FORCE_GOOGLE -> target.copy(isForceGoogleSearchEnabled = current.isForceGoogleSearchEnabled)
        LockTargetIds.WEB_FULL_SYSTEM -> target.copy(isFullSystemFilteringEnabled = current.isFullSystemFilteringEnabled)
        LockTargetIds.WEB_BLOCK_ADS -> target.copy(isAdBlockingEnabled = current.isAdBlockingEnabled)
        LockTargetIds.WEB_LOCAL_VPN_FALLBACK -> target.copy(isLocalVpnFallbackEnabled = current.isLocalVpnFallbackEnabled)
        LockTargetIds.CURFEW_MASTER -> target.copy(isCurfewEnabled = current.isCurfewEnabled)
        LockTargetIds.CURFEW_SCHEDULE -> target.copy(
            curfewStartHour = current.curfewStartHour,
            curfewStartMinute = current.curfewStartMinute,
            curfewEndHour = current.curfewEndHour,
            curfewEndMinute = current.curfewEndMinute
        )
        LockTargetIds.CURFEW_WEEKEND -> target.copy(
            isWeekendCurfewEnabled = current.isWeekendCurfewEnabled,
            weekendCurfewStartHour = current.weekendCurfewStartHour,
            weekendCurfewStartMinute = current.weekendCurfewStartMinute,
            weekendCurfewEndHour = current.weekendCurfewEndHour,
            weekendCurfewEndMinute = current.weekendCurfewEndMinute
        )
        LockTargetIds.CURFEW_APP_MODE -> target.copy(curfewAppMode = current.curfewAppMode)
        LockTargetIds.CURFEW_INTERNET_KILL -> target.copy(
            isVpnBlackholeEnabled = current.isVpnBlackholeEnabled,
            curfewAppMode = if (current.curfewAppMode == FortressAppMode.ALLOW_LIST) FortressAppMode.ALLOW_LIST else target.curfewAppMode
        )
        LockTargetIds.CURFEW_APPS -> target.copy(
            customCurfewWhitelistPackages = current.customCurfewWhitelistPackages,
            curfewVpnBypassPackages = current.curfewVpnBypassPackages,
            customCurfewBlacklistPackages = current.customCurfewBlacklistPackages
        )
        LockTargetIds.FORTRESS_EMERGENCY -> revertFortressProfile(FortressProfile.EMERGENCY_FORTRESS_ID, target, current)
        LockTargetIds.APP_NEW_INSTALLS -> target.copy(
            lockNewInstallsUntilApproved = current.lockNewInstallsUntilApproved,
            newInstallFreezeConfig = if (
                com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(
                    current.effectiveNewInstallFreezeConfig(),
                    target.effectiveNewInstallFreezeConfig()
                )
            ) current.newInstallFreezeConfig else target.newInstallFreezeConfig
        )
        LockTargetIds.APP_UNFREEZE_GLOBAL -> target.copy(
            customBlacklistPackages = current.customBlacklistPackages + target.customBlacklistPackages,
            protectedAppPackages = current.protectedAppPackages + target.protectedAppPackages,
            customCurfewWhitelistPackages = current.customCurfewWhitelistPackages.intersect(target.customCurfewWhitelistPackages),
            curfewVpnBypassPackages = current.curfewVpnBypassPackages.intersect(target.curfewVpnBypassPackages),
            appTimerConfig = if (
                PolicyWeakeningDiffEvaluator.evaluateAppControls(current, target).any {
                    it.endsWith(":daily_timer") || it.endsWith(":session_limit") ||
                        it.startsWith(PREFIX_APP_GROUP) || it == LockTargetIds.APP_SESSION_COOLDOWN
                }
            ) current.appTimerConfig else target.appTimerConfig,
            appScheduleConfig = if (
                PolicyWeakeningDiffEvaluator.evaluateAppControls(current, target).any { it.endsWith(":schedule") }
            ) current.appScheduleConfig else target.appScheduleConfig
        )
        LockTargetIds.APP_SESSION_COOLDOWN -> target.copy(
            appTimerConfig = target.appTimerConfig.copy(
                isEnabled = if (current.appTimerConfig.isEnabled) true else target.appTimerConfig.isEnabled,
                sessionCooldownMinutes = current.appTimerConfig.sessionCooldownMinutes
            )
        )
        LockTargetIds.WAQFA_MASTER -> target.copy(waqfaConfig = target.waqfaConfig.copy(isEnabled = current.waqfaConfig.isEnabled))
        LockTargetIds.WAQFA_APPS -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(targetPackages = target.waqfaConfig.targetPackages + current.waqfaConfig.targetPackages)
        )
        LockTargetIds.WAQFA_PAUSE_MODE -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(
                pauseMode = current.waqfaConfig.pauseMode,
                dhikrTargetCount = current.waqfaConfig.dhikrTargetCount,
                dhikrRapidTapAction = current.waqfaConfig.dhikrRapidTapAction
            )
        )
        LockTargetIds.WAQFA_PROGRESSIVE_DELAY -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(isProgressiveDelayEnabled = current.waqfaConfig.isProgressiveDelayEnabled)
        )
        LockTargetIds.WAQFA_REASON_REQUIRED -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(isReasonRequired = current.waqfaConfig.isReasonRequired)
        )
        LockTargetIds.WAQFA_CUSTOM_DURATION -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(allowCustomDuration = current.waqfaConfig.allowCustomDuration)
        )
        LockTargetIds.WAQFA_OPEN_SESSION -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(allowOpenSession = current.waqfaConfig.allowOpenSession)
        )
        LockTargetIds.WAQFA_REACTION_COOLDOWN -> target.copy(
            waqfaConfig = target.waqfaConfig.copy(
                timeoutReactionType = current.waqfaConfig.timeoutReactionType,
                cooldownMinutes = current.waqfaConfig.cooldownMinutes,
                quickDurationsMinutes = current.waqfaConfig.quickDurationsMinutes
            )
        )
        LockTargetIds.HB_MASTER -> target.copy(
            hiddenBrowserShieldConfig = target.hiddenBrowserShieldConfig.copy(isEnabled = current.hiddenBrowserShieldConfig.isEnabled)
        )
        LockTargetIds.HB_APPS -> target.copy(
            hiddenBrowserShieldConfig = target.hiddenBrowserShieldConfig.copy(appRules = current.hiddenBrowserShieldConfig.appRules)
        )
        LockTargetIds.HB_REACTION -> target.copy(
            hiddenBrowserShieldConfig = target.hiddenBrowserShieldConfig.copy(
                reaction = current.hiddenBrowserShieldConfig.reaction,
                freezeDurationMinutes = current.hiddenBrowserShieldConfig.freezeDurationMinutes,
                targetFortressId = current.hiddenBrowserShieldConfig.targetFortressId
            )
        )
        LockTargetIds.WS_MASTER -> target.copy(
            wordShieldConfig = target.wordShieldConfig.copy(isEnabled = current.wordShieldConfig.isEnabled)
        )
        LockTargetIds.WS_WORDS -> target.copy(
            wordShieldConfig = target.wordShieldConfig.copy(
                blockedWords = (target.wordShieldConfig.blockedWords + current.wordShieldConfig.blockedWords).distinct()
            )
        )
        LockTargetIds.WS_REACTION -> target.copy(
            wordShieldConfig = target.wordShieldConfig.copy(
                reaction = current.wordShieldConfig.reaction,
                freezeDurationMinutes = current.wordShieldConfig.freezeDurationMinutes,
                targetFortressId = current.wordShieldConfig.targetFortressId
            )
        )
        LockTargetIds.WS_SCOPE -> target.copy(
            wordShieldConfig = target.wordShieldConfig.copy(
                scopeMode = current.wordShieldConfig.scopeMode,
                targetPackages = current.wordShieldConfig.targetPackages,
                excludedPackages = current.wordShieldConfig.excludedPackages
            )
        )
        LockTargetIds.OTHER_DATETIME -> target.copy(isDateTimeLocked = current.isDateTimeLocked)
        LockTargetIds.OTHER_TIMEZONE -> target.copy(timeZoneId = current.timeZoneId)
        LockTargetIds.OTHER_CLEAR_DATA -> target.copy(isClearAppDataAllowed = current.isClearAppDataAllowed)
        LockTargetIds.OTHER_DUAL_APPS -> target.copy(isDualAppsAllowed = current.isDualAppsAllowed)
        LockTargetIds.OTHER_TETHERING -> target.copy(isTetheringBlocked = current.isTetheringBlocked)
        LockTargetIds.OTHER_KEEP_ALIVE -> target.copy(isBackgroundKeepAliveEnabled = current.isBackgroundKeepAliveEnabled)
        LockTargetIds.OTHER_RECENTS_GUARD -> target.copy(isRecentsLockGuardEnabled = current.isRecentsLockGuardEnabled)
        LockTargetIds.CURFEW_EARLY_UNLOCK,
        LockTargetIds.FORTRESS_EARLY_UNLOCK -> target
        else -> GuardianLockedTargetDynamicReverter.revert(targetId, target, current)
    }

    internal fun revertFortressProfile(
        fortressId: String,
        target: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): DevicePolicyBundle {
        val original = current.fortressesConfig.getAllOrdered().firstOrNull { it.id == fortressId } ?: return target
        val updatedProfiles = target.fortressesConfig.getAllOrdered().filterNot { it.id == fortressId } + original
        return target.copy(fortressesConfig = FortressesConfig(profiles = updatedProfiles).normalized())
    }

    private val WEB_FILTER_TARGETS = setOf(
        LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_MODE, LockTargetIds.WEB_SITE_RULES,
        LockTargetIds.WEB_EXTERNAL_VPN, LockTargetIds.WEB_INCOGNITO, LockTargetIds.WEB_YOUTUBE_RESTRICTED,
        LockTargetIds.WEB_FORCE_GOOGLE, LockTargetIds.WEB_FULL_SYSTEM, LockTargetIds.WEB_BLOCK_ADS,
        LockTargetIds.WEB_LOCAL_VPN_FALLBACK, LockTargetIds.APP_NEW_INSTALLS
    )
    private val CURFEW_TARGETS = setOf(
        LockTargetIds.CURFEW_MASTER, LockTargetIds.CURFEW_SCHEDULE, LockTargetIds.CURFEW_WEEKEND,
        LockTargetIds.CURFEW_APP_MODE, LockTargetIds.CURFEW_INTERNET_KILL, LockTargetIds.CURFEW_APPS
    )
    private val WAQFA_TARGETS = setOf(
        LockTargetIds.WAQFA_MASTER, LockTargetIds.WAQFA_APPS, LockTargetIds.WAQFA_PAUSE_MODE,
        LockTargetIds.WAQFA_PROGRESSIVE_DELAY, LockTargetIds.WAQFA_REASON_REQUIRED,
        LockTargetIds.WAQFA_CUSTOM_DURATION, LockTargetIds.WAQFA_OPEN_SESSION, LockTargetIds.WAQFA_REACTION_COOLDOWN
    )
    private val HIDDEN_BROWSER_TARGETS = setOf(
        LockTargetIds.HB_MASTER, LockTargetIds.HB_APPS, LockTargetIds.HB_REACTION
    )
    private val WORD_SHIELD_TARGETS = setOf(
        LockTargetIds.WS_MASTER, LockTargetIds.WS_WORDS, LockTargetIds.WS_REACTION, LockTargetIds.WS_SCOPE
    )
    private val OTHER_SETTINGS_TARGETS = setOf(
        LockTargetIds.OTHER_DATETIME, LockTargetIds.OTHER_TIMEZONE, LockTargetIds.OTHER_CLEAR_DATA,
        LockTargetIds.OTHER_DUAL_APPS, LockTargetIds.OTHER_TETHERING, LockTargetIds.OTHER_KEEP_ALIVE,
        LockTargetIds.OTHER_RECENTS_GUARD
    )
}
