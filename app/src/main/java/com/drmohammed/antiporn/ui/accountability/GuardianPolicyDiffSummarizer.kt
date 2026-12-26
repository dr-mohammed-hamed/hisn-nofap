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
        val fallback: String
    ) {
        companion object {
            fun fromContext(context: Context): DiffStrings {
                val localized = context.withAppLocale()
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
                        localized.resources.getQuantityString(
                            R.plurals.guardian_self_control_diff_more,
                            count,
                            count
                        )
                    },
                    fallback = localized.getString(R.string.guardian_self_control_diff_fallback)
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
     * Formats changed domains into up to 3 bullet lines plus a remainder line if `> 3`.
     * - When [baseline] is `null`, returns `listOf(strings.fallback)`.
     * - When [baseline] is non-null and no domain changed, returns `emptyList()`.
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
        return if (changed.size <= MAX_VISIBLE_DIFF_DOMAINS) {
            changed.map { "• ${strings.domainLabel(it)}" }
        } else {
            val remaining = changed.size - MAX_VISIBLE_DIFF_DOMAINS
            changed.take(MAX_VISIBLE_DIFF_DOMAINS).map { "• ${strings.domainLabel(it)}" } +
                "• ${strings.moreChanges(remaining)}"
        }
    }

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
