package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.ActiveFortressSession
import com.drmohammed.antiporn.fortress.model.ActiveModesSnapshot
import com.drmohammed.antiporn.ui.control.SelfControlViewModel

/**
 * Pure, stateless, JVM-testable helper that:
 * 1. Detects which protection domains changed between a guardian baseline snapshot and the
 *    ward's current [DevicePolicyBundle] (for the Self-Control Alert Banner diff summary).
 * 2. Formats concise localized bullet lines capped at 3 domains + remainder count.
 * 3. Builds [GuardianHubSummaries] mirroring [SelfControlViewModel.buildHubSummaries] with an
 *    additional summary for self-control permissions.
 */
internal object GuardianPolicyDiffSummarizer {

    const val MAX_VISIBLE_DIFF_DOMAINS = 3

    enum class DiffDomain {
        WEB_FILTER,
        APP_MANAGER,
        FORTRESSES,
        CURFEW,
        WAQFA,
        PAGE_SHIELD,
        WORD_SHIELD,
        AI_SHIELD,
        OTHER_SETTINGS
    }

    data class GuardianHubSummaryStrings(
        val selfControlStrings: SelfControlViewModel.HubSummaryStrings,
        val permsAll: String,
        val permsOff: String,
        val permsRestricted: (allowedCount: Int) -> String
    ) {
        companion object {
            fun fromContext(context: Context): GuardianHubSummaryStrings {
                val localized = context.withAppLocale()
                return GuardianHubSummaryStrings(
                    selfControlStrings = SelfControlViewModel.HubSummaryStrings.fromContext(localized),
                    permsAll = localized.getString(R.string.guardian_tile_self_control_perms_summary_all),
                    permsOff = localized.getString(R.string.guardian_tile_self_control_perms_summary_off),
                    permsRestricted = { count ->
                        localized.resources.getQuantityString(
                            R.plurals.guardian_tile_self_control_perms_summary_restricted,
                            count,
                            count
                        )
                    }
                )
            }
        }
    }

    data class DiffStrings(
        val domainLabel: (DiffDomain) -> String,
        val moreChanges: (remainingCount: Int) -> String,
        val fallback: String,
        val joinSeparator: String = ", ",
        val wordShieldAdded: (count: Int) -> String = { "+$it" },
        val wordShieldRemoved: (count: Int) -> String = { "-$it" },
        val wordShieldEnabledChanged: String = "",
        val wordShieldReactionChanged: String = "",
        val webSitesAdded: (count: Int) -> String = { "+$it" },
        val webSitesRemoved: (count: Int) -> String = { "-$it" },
        val webDnsOrModeChanged: String = "",
        val appsFreezeAdded: (count: Int) -> String = { "+$it" },
        val appsFreezeRemoved: (count: Int) -> String = { "-$it" },
        val appsTimerChanged: (count: Int) -> String = { "$it" },
        val appsRulesChanged: String = "",
        val waqfaAppsAdded: (count: Int) -> String = { "+$it" },
        val waqfaAppsRemoved: (count: Int) -> String = { "-$it" },
        val pageShieldChanged: (count: Int) -> String = { "$it" },
        val fortressesChanged: (count: Int) -> String = { "$it" },
        val curfewChanged: String = "",
        val aiShieldChanged: String = "",
        val otherSettingsChanged: String = "",
        val toggledFallback: String = ""
    ) {
        companion object {
            fun fromContext(context: Context): DiffStrings {
                val localized = context.withAppLocale()
                val res = localized.resources
                return DiffStrings(
                    domainLabel = { domain ->
                        val resId = when (domain) {
                            DiffDomain.WEB_FILTER -> R.string.hub_title_web_filter
                            DiffDomain.APP_MANAGER -> R.string.hub_title_app_manager
                            DiffDomain.FORTRESSES -> R.string.hub_title_fortresses
                            DiffDomain.CURFEW -> R.string.hub_title_curfew
                            DiffDomain.WAQFA -> R.string.hub_title_waqfa
                            DiffDomain.PAGE_SHIELD -> R.string.self_control_tile_page_shield_title
                            DiffDomain.WORD_SHIELD -> R.string.self_control_tile_word_shield_title
                            DiffDomain.AI_SHIELD -> R.string.self_control_tile_ai_shield_title
                            DiffDomain.OTHER_SETTINGS -> R.string.hub_title_other_settings
                        }
                        localized.getString(resId)
                    },
                    moreChanges = { count ->
                        res.getQuantityString(R.plurals.guardian_self_control_diff_more, count, count)
                    },
                    fallback = localized.getString(R.string.guardian_self_control_diff_fallback),
                    joinSeparator = localized.getString(R.string.guardian_diff_list_sep),
                    wordShieldAdded = { c -> res.getQuantityString(R.plurals.guardian_diff_word_added, c, c) },
                    wordShieldRemoved = { c -> res.getQuantityString(R.plurals.guardian_diff_word_removed, c, c) },
                    wordShieldEnabledChanged = localized.getString(R.string.guardian_diff_word_enabled_changed),
                    wordShieldReactionChanged = localized.getString(R.string.guardian_diff_word_reaction_changed),
                    webSitesAdded = { c -> res.getQuantityString(R.plurals.guardian_diff_web_sites_added, c, c) },
                    webSitesRemoved = { c -> res.getQuantityString(R.plurals.guardian_diff_web_sites_removed, c, c) },
                    webDnsOrModeChanged = localized.getString(R.string.guardian_diff_web_dns_or_mode_changed),
                    appsFreezeAdded = { c -> res.getQuantityString(R.plurals.guardian_diff_apps_freeze_added, c, c) },
                    appsFreezeRemoved = { c -> res.getQuantityString(R.plurals.guardian_diff_apps_freeze_removed, c, c) },
                    appsTimerChanged = { c -> res.getQuantityString(R.plurals.guardian_diff_apps_timer_changed, c, c) },
                    appsRulesChanged = localized.getString(R.string.guardian_diff_apps_rules_changed),
                    waqfaAppsAdded = { c -> res.getQuantityString(R.plurals.guardian_diff_waqfa_apps_added, c, c) },
                    waqfaAppsRemoved = { c -> res.getQuantityString(R.plurals.guardian_diff_waqfa_apps_removed, c, c) },
                    pageShieldChanged = { c -> res.getQuantityString(R.plurals.guardian_diff_page_shield_changed, c, c) },
                    fortressesChanged = { c -> res.getQuantityString(R.plurals.guardian_diff_fortresses_changed, c, c) },
                    curfewChanged = localized.getString(R.string.guardian_diff_curfew_changed),
                    aiShieldChanged = localized.getString(R.string.guardian_diff_ai_changed),
                    otherSettingsChanged = localized.getString(R.string.guardian_diff_other_changed),
                    toggledFallback = localized.getString(R.string.guardian_diff_toggled)
                )
            }
        }
    }

    /**
     * Compares all 9 protection domains between [baseline] and [current].
     */
    fun detectChangedDomains(
        baseline: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): List<DiffDomain> {
        val changed = mutableListOf<DiffDomain>()

        if (hasWebFilterDiff(baseline, current)) changed.add(DiffDomain.WEB_FILTER)
        if (hasAppManagerDiff(baseline, current)) changed.add(DiffDomain.APP_MANAGER)
        if (baseline.fortressesConfig != current.fortressesConfig) changed.add(DiffDomain.FORTRESSES)
        if (hasCurfewDiff(baseline, current)) changed.add(DiffDomain.CURFEW)
        if (baseline.waqfaConfig != current.waqfaConfig) changed.add(DiffDomain.WAQFA)
        if (baseline.pageShieldConfig != current.pageShieldConfig) changed.add(DiffDomain.PAGE_SHIELD)
        if (baseline.wordShieldConfig != current.wordShieldConfig) changed.add(DiffDomain.WORD_SHIELD)
        if (hasAiShieldDiff(baseline, current)) changed.add(DiffDomain.AI_SHIELD)
        if (hasOtherSettingsDiff(baseline, current)) changed.add(DiffDomain.OTHER_SETTINGS)

        return changed
    }

    /**
     * Formats changed domains into up to 3 numbered quantitative, privacy-safe lines
     * plus a remainder line if `> 3`. Raw banned words, domains, and package names are
     * NEVER included in the output.
     */
    fun summarizeDiffLines(
        baseline: DevicePolicyBundle?,
        current: DevicePolicyBundle,
        strings: DiffStrings
    ): List<String> {
        if (baseline == null) {
            return listOf(strings.fallback)
        }
        val changed = detectChangedDomains(baseline, current)
        if (changed.isEmpty()) {
            return emptyList()
        }
        val formattedVisible = changed.take(MAX_VISIBLE_DIFF_DOMAINS).mapIndexed { index, domain ->
            val label = strings.domainLabel(domain)
            val detail = buildQuantitativeDetail(domain, baseline, current, strings)
            if (detail.isNotBlank()) "${index + 1}. $label: $detail" else "${index + 1}. $label"
        }
        return if (changed.size <= MAX_VISIBLE_DIFF_DOMAINS) {
            formattedVisible
        } else {
            val remaining = changed.size - MAX_VISIBLE_DIFF_DOMAINS
            formattedVisible + "• ${strings.moreChanges(remaining)}"
        }
    }

    private fun buildQuantitativeDetail(
        domain: DiffDomain,
        baseline: DevicePolicyBundle,
        current: DevicePolicyBundle,
        strings: DiffStrings
    ): String {
        val parts = mutableListOf<String>()
        when (domain) {
            DiffDomain.WORD_SHIELD -> {
                val baseWords = baseline.wordShieldConfig.blockedWords
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val curWords = current.wordShieldConfig.blockedWords
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val added = (curWords - baseWords).size
                val removed = (baseWords - curWords).size
                if (added > 0) parts += strings.wordShieldAdded(added)
                if (removed > 0) parts += strings.wordShieldRemoved(removed)
                if (baseline.wordShieldConfig.isEnabled != current.wordShieldConfig.isEnabled &&
                    strings.wordShieldEnabledChanged.isNotBlank()
                ) {
                    parts += strings.wordShieldEnabledChanged
                }
                if ((baseline.wordShieldConfig.reaction != current.wordShieldConfig.reaction ||
                        baseline.wordShieldConfig.freezeDurationMinutes != current.wordShieldConfig.freezeDurationMinutes ||
                        baseline.wordShieldConfig.scopeMode != current.wordShieldConfig.scopeMode) &&
                    strings.wordShieldReactionChanged.isNotBlank()
                ) {
                    parts += strings.wordShieldReactionChanged
                }
                if (parts.isEmpty() && strings.toggledFallback.isNotBlank()) {
                    parts += strings.toggledFallback
                }
            }
            DiffDomain.WEB_FILTER -> {
                val baseBlocked = baseline.customBlockedUrls
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val curBlocked = current.customBlockedUrls
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val baseAllowed = baseline.customAllowedUrls
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val curAllowed = current.customAllowedUrls
                    .map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val added = (curBlocked - baseBlocked).size + (curAllowed - baseAllowed).size
                val removed = (baseBlocked - curBlocked).size + (baseAllowed - curAllowed).size
                if (added > 0) parts += strings.webSitesAdded(added)
                if (removed > 0) parts += strings.webSitesRemoved(removed)
                val dnsOrModeChanged = baseline.dnsHost.trim() != current.dnsHost.trim() ||
                    baseline.browserFilterMode != current.browserFilterMode ||
                    baseline.isFullSystemFilteringEnabled != current.isFullSystemFilteringEnabled ||
                    baseline.isAdBlockingEnabled != current.isAdBlockingEnabled ||
                    baseline.isLocalVpnFallbackEnabled != current.isLocalVpnFallbackEnabled ||
                    baseline.isIncognitoBlocked != current.isIncognitoBlocked ||
                    baseline.isYouTubeRestrictedModeEnabled != current.isYouTubeRestrictedModeEnabled ||
                    baseline.isForceGoogleSearchEnabled != current.isForceGoogleSearchEnabled ||
                    baseline.isTelegramWebBlocked != current.isTelegramWebBlocked ||
                    baseline.isBlockExternalVpnEnabled != current.isBlockExternalVpnEnabled ||
                    baseline.hiddenBrowserShieldConfig != current.hiddenBrowserShieldConfig ||
                    baseline.unmanagedBrowserGuardConfig != current.unmanagedBrowserGuardConfig
                if (dnsOrModeChanged && strings.webDnsOrModeChanged.isNotBlank()) {
                    parts += strings.webDnsOrModeChanged
                }
                if (parts.isEmpty() && strings.toggledFallback.isNotBlank()) {
                    parts += strings.toggledFallback
                }
            }
            DiffDomain.APP_MANAGER -> {
                val addedFreeze = (current.customBlacklistPackages - baseline.customBlacklistPackages).size
                val removedFreeze = (baseline.customBlacklistPackages - current.customBlacklistPackages).size
                if (addedFreeze > 0) parts += strings.appsFreezeAdded(addedFreeze)
                if (removedFreeze > 0) parts += strings.appsFreezeRemoved(removedFreeze)
                val changedDailyPkgs = (baseline.appTimerConfig.dailyLimitsMinutes.keys +
                    current.appTimerConfig.dailyLimitsMinutes.keys)
                    .filter { baseline.appTimerConfig.dailyLimitsMinutes[it] != current.appTimerConfig.dailyLimitsMinutes[it] }
                val changedSessionPkgs = (baseline.appTimerConfig.maxSessionMinutes.keys +
                    current.appTimerConfig.maxSessionMinutes.keys)
                    .filter { baseline.appTimerConfig.maxSessionMinutes[it] != current.appTimerConfig.maxSessionMinutes[it] }
                val timerDelta = (changedDailyPkgs + changedSessionPkgs).toSet().size
                if (timerDelta > 0) parts += strings.appsTimerChanged(timerDelta)
                if (parts.isEmpty() && strings.appsRulesChanged.isNotBlank()) {
                    parts += strings.appsRulesChanged
                }
            }
            DiffDomain.WAQFA -> {
                val added = (current.waqfaConfig.targetPackages - baseline.waqfaConfig.targetPackages).size
                val removed = (baseline.waqfaConfig.targetPackages - current.waqfaConfig.targetPackages).size
                if (added > 0) parts += strings.waqfaAppsAdded(added)
                if (removed > 0) parts += strings.waqfaAppsRemoved(removed)
                if (parts.isEmpty() && strings.toggledFallback.isNotBlank()) {
                    parts += strings.toggledFallback
                }
            }
            DiffDomain.PAGE_SHIELD -> {
                val changedApps = countChangedMapEntries(
                    baseline.pageShieldConfig.appPolicies,
                    current.pageShieldConfig.appPolicies
                )
                if (changedApps > 0) {
                    parts += strings.pageShieldChanged(changedApps)
                } else if (strings.toggledFallback.isNotBlank()) {
                    parts += strings.toggledFallback
                }
            }
            DiffDomain.FORTRESSES -> {
                val baseById = baseline.fortressesConfig.profiles.associateBy { it.id }
                val curById = current.fortressesConfig.profiles.associateBy { it.id }
                val delta = countChangedMapEntries(baseById, curById)
                if (delta > 0) {
                    parts += strings.fortressesChanged(delta)
                } else if (strings.toggledFallback.isNotBlank()) {
                    parts += strings.toggledFallback
                }
            }
            DiffDomain.CURFEW -> {
                if (strings.curfewChanged.isNotBlank()) parts += strings.curfewChanged
            }
            DiffDomain.AI_SHIELD -> {
                if (strings.aiShieldChanged.isNotBlank()) parts += strings.aiShieldChanged
            }
            DiffDomain.OTHER_SETTINGS -> {
                if (strings.otherSettingsChanged.isNotBlank()) parts += strings.otherSettingsChanged
            }
        }
        return parts.joinToString(strings.joinSeparator)
    }

    private fun <K, V> countChangedMapEntries(a: Map<K, V>, b: Map<K, V>): Int =
        (a.keys + b.keys).count { a[it] != b[it] }

    /**
     * Builds [GuardianHubSummaries] off the main thread, reusing [SelfControlViewModel.buildHubSummaries]
     * for 1:1 parity across all 4 groups plus the guardian-only self-control permissions row.
     */
    fun buildGuardianHubSummaries(
        policy: DevicePolicyBundle,
        activeModesSnapshot: ActiveModesSnapshot,
        strings: GuardianHubSummaryStrings
    ): GuardianHubSummaries {
        val base = SelfControlViewModel.buildHubSummaries(
            policy = policy,
            activeModesSnapshot = activeModesSnapshot,
            strings = strings.selfControlStrings
        )
        val permsSummary = when {
            !policy.isSelfControlAllowed -> strings.permsOff
            policy.hasAllSelfControlPermissionsEnabled() -> strings.permsAll
            else -> strings.permsRestricted(countAllowedGranularSections(policy))
        }
        return GuardianHubSummaries(
            webFilterSummary = base.webFilterSummary,
            appManagerSummary = base.appManagerSummary,
            fortressesSummary = base.fortressesSummary,
            curfewSummary = base.curfewSummary,
            waqfaSummary = base.waqfaSummary,
            aiShieldSummary = base.aiShieldSummary,
            pageShieldSummary = base.pageShieldSummary,
            wordShieldSummary = base.wordShieldSummary,
            otherSettingsSummary = base.otherSettingsSummary,
            selfControlPermissionsSummary = permsSummary
        )
    }

    /**
     * Constructs a lightweight [ActiveModesSnapshot] from ward telemetry fields on [GuardianControlUiState].
     */
    fun activeModesSnapshotFromTelemetry(
        wardActiveFortressId: String?,
        wardActiveFortressName: String?,
        wardActiveFortressIsEmergency: Boolean,
        wardActiveFortressEndsAtWall: Long,
        wardIsCurfewActiveNow: Boolean,
        nowWallMs: Long
    ): ActiveModesSnapshot {
        val remainingMs = (wardActiveFortressEndsAtWall - nowWallMs).coerceAtLeast(0L)
        val activeFortress = if (!wardActiveFortressId.isNullOrBlank() && remainingMs > 0L) {
            ActiveFortressSession(
                fortressId = wardActiveFortressId,
                fortressName = wardActiveFortressName.orEmpty(),
                isEmergency = wardActiveFortressIsEmergency,
                durationMinutes = 0,
                startElapsedMs = 0L,
                endElapsedMs = 0L,
                endWallMs = wardActiveFortressEndsAtWall,
                remainingMs = remainingMs,
                isKioskModeEnabled = false,
                isStrictNoEarlyUnlock = false
            )
        } else {
            null
        }
        return ActiveModesSnapshot(
            isNightCurfewActive = wardIsCurfewActiveNow,
            isNightCurfewWindowActiveNow = wardIsCurfewActiveNow,
            isNightCurfewOverriddenForWindow = false,
            nightCurfewWindowEndWallMs = 0L,
            activeFortress = activeFortress
        )
    }

    internal fun countAllowedGranularSections(policy: DevicePolicyBundle): Int = listOf(
        policy.selfControlCurfewAllowed,
        policy.selfControlWebAllowed,
        policy.selfControlAppsAllowed,
        policy.selfControlWaqfaAllowed,
        policy.selfControlNewAppsAllowed,
        policy.selfControlPageShieldAllowed,
        policy.selfControlWordShieldAllowed,
        policy.selfControlHiddenBrowserAllowed,
        policy.selfControlFortressesAllowed,
        policy.selfControlFortressUnlockAllowed,
        policy.selfControlOtherSettingsAllowed,
        policy.selfControlLockSettingsAllowed
    ).count { it }

    private fun hasWebFilterDiff(a: DevicePolicyBundle, b: DevicePolicyBundle): Boolean =
        a.dnsHost.trim() != b.dnsHost.trim() ||
            a.customBlockedUrls != b.customBlockedUrls ||
            a.customAllowedUrls != b.customAllowedUrls ||
            a.browserFilterMode != b.browserFilterMode ||
            a.isFullSystemFilteringEnabled != b.isFullSystemFilteringEnabled ||
            a.isAdBlockingEnabled != b.isAdBlockingEnabled ||
            a.isLocalVpnFallbackEnabled != b.isLocalVpnFallbackEnabled ||
            a.isIncognitoBlocked != b.isIncognitoBlocked ||
            a.isYouTubeRestrictedModeEnabled != b.isYouTubeRestrictedModeEnabled ||
            a.isForceGoogleSearchEnabled != b.isForceGoogleSearchEnabled ||
            a.isTelegramWebBlocked != b.isTelegramWebBlocked ||
            a.isBlockExternalVpnEnabled != b.isBlockExternalVpnEnabled ||
            a.hiddenBrowserShieldConfig != b.hiddenBrowserShieldConfig ||
            a.unmanagedBrowserGuardConfig != b.unmanagedBrowserGuardConfig

    private fun hasAppManagerDiff(a: DevicePolicyBundle, b: DevicePolicyBundle): Boolean =
        a.customBlacklistPackages != b.customBlacklistPackages ||
            a.appTimerConfig != b.appTimerConfig ||
            a.appScheduleConfig != b.appScheduleConfig ||
            a.effectiveNewInstallFreezeConfig() != b.effectiveNewInstallFreezeConfig() ||
            a.protectedAppPackages != b.protectedAppPackages

    private fun hasCurfewDiff(a: DevicePolicyBundle, b: DevicePolicyBundle): Boolean =
        a.isCurfewEnabled != b.isCurfewEnabled ||
            a.curfewStartHour != b.curfewStartHour ||
            a.curfewStartMinute != b.curfewStartMinute ||
            a.curfewEndHour != b.curfewEndHour ||
            a.curfewEndMinute != b.curfewEndMinute ||
            a.isWeekendCurfewEnabled != b.isWeekendCurfewEnabled ||
            a.weekendCurfewStartHour != b.weekendCurfewStartHour ||
            a.weekendCurfewStartMinute != b.weekendCurfewStartMinute ||
            a.weekendCurfewEndHour != b.weekendCurfewEndHour ||
            a.weekendCurfewEndMinute != b.weekendCurfewEndMinute ||
            a.curfewAppMode != b.curfewAppMode ||
            a.customCurfewWhitelistPackages != b.customCurfewWhitelistPackages ||
            a.customCurfewBlacklistPackages != b.customCurfewBlacklistPackages ||
            a.curfewVpnBypassPackages != b.curfewVpnBypassPackages ||
            a.isVpnBlackholeEnabled != b.isVpnBlackholeEnabled

    private fun hasAiShieldDiff(a: DevicePolicyBundle, b: DevicePolicyBundle): Boolean =
        a.isScreenAiEnabledGlobally != b.isScreenAiEnabledGlobally ||
            DevicePolicyBundle.normalizeScreenAiSensitivity(a.screenAiSensitivity) !=
            DevicePolicyBundle.normalizeScreenAiSensitivity(b.screenAiSensitivity) ||
            com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.normalizeForRoundTrip(a.screenAiProtectionLevel) !=
            com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.normalizeForRoundTrip(b.screenAiProtectionLevel) ||
            a.customAiScanPackages != b.customAiScanPackages ||
            a.excludedAiScanPackages != b.excludedAiScanPackages

    private fun hasOtherSettingsDiff(a: DevicePolicyBundle, b: DevicePolicyBundle): Boolean =
        a.isDateTimeLocked != b.isDateTimeLocked ||
            a.isClearAppDataAllowed != b.isClearAppDataAllowed ||
            a.isDualAppsAllowed != b.isDualAppsAllowed ||
            a.isGalaxyStoreVisible != b.isGalaxyStoreVisible ||
            a.isBackgroundKeepAliveEnabled != b.isBackgroundKeepAliveEnabled ||
            a.isRecentsLockGuardEnabled != b.isRecentsLockGuardEnabled ||
            a.isTetheringBlocked != b.isTetheringBlocked ||
            a.timeZoneId != b.timeZoneId
}
