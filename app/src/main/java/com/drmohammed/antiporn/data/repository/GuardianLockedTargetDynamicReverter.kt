package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Dynamic-target field reverters (`opt:fortress:*`, `opt:app_group:*`, `opt:app:*`)
 * extracted from [GuardianLockedTargetSanitizer] to stay well under the 400-line file ceiling.
 */
internal object GuardianLockedTargetDynamicReverter {

    private const val SUFFIX_FREEZE_247 = ":freeze_247"
    private const val SUFFIX_DAILY_TIMER = ":daily_timer"
    private const val SUFFIX_SESSION_LIMIT = ":session_limit"
    private const val SUFFIX_SCHEDULE = ":schedule"
    private const val SUFFIX_PROTECT = ":protect"

    fun revert(
        targetId: String,
        target: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): DevicePolicyBundle {
        if (targetId.startsWith(GuardianLockedTargetSanitizer.PREFIX_FORTRESS)) {
            val id = targetId.removePrefix(GuardianLockedTargetSanitizer.PREFIX_FORTRESS)
            return GuardianLockedTargetSanitizer.revertFortressProfile(id, target, current)
        }
        if (targetId.startsWith(GuardianLockedTargetSanitizer.PREFIX_APP_GROUP)) {
            val groupId = targetId.removePrefix(GuardianLockedTargetSanitizer.PREFIX_APP_GROUP)
            val origGroup = current.appTimerConfig.appGroups.firstOrNull { it.id == groupId } ?: return target
            val updatedGroups = target.appTimerConfig.appGroups.filterNot { it.id == groupId } + origGroup
            return target.copy(
                appTimerConfig = target.appTimerConfig.copy(
                    isEnabled = if (current.appTimerConfig.isEnabled) true else target.appTimerConfig.isEnabled,
                    appGroups = updatedGroups
                )
            )
        }
        if (!targetId.startsWith(GuardianLockedTargetSanitizer.PREFIX_APP)) return target
        val rest = targetId.removePrefix(GuardianLockedTargetSanitizer.PREFIX_APP)
        return when {
            rest.endsWith(SUFFIX_FREEZE_247) -> {
                val pkg = rest.removeSuffix(SUFFIX_FREEZE_247)
                if (pkg in current.customBlacklistPackages) {
                    target.copy(customBlacklistPackages = target.customBlacklistPackages + pkg)
                } else target
            }
            rest.endsWith(SUFFIX_PROTECT) -> {
                val pkg = rest.removeSuffix(SUFFIX_PROTECT)
                if (pkg in current.protectedAppPackages) {
                    target.copy(protectedAppPackages = target.protectedAppPackages + pkg)
                } else target
            }
            rest.endsWith(SUFFIX_DAILY_TIMER) -> {
                val pkg = rest.removeSuffix(SUFFIX_DAILY_TIMER)
                val limit = current.appTimerConfig.dailyLimitsMinutes[pkg] ?: return target
                target.copy(
                    appTimerConfig = target.appTimerConfig.copy(
                        isEnabled = if (current.appTimerConfig.isEnabled) true else target.appTimerConfig.isEnabled,
                        dailyLimitsMinutes = target.appTimerConfig.dailyLimitsMinutes + (pkg to limit)
                    )
                )
            }
            rest.endsWith(SUFFIX_SESSION_LIMIT) -> {
                val pkg = rest.removeSuffix(SUFFIX_SESSION_LIMIT)
                val limit = current.appTimerConfig.maxSessionMinutes[pkg] ?: return target
                target.copy(
                    appTimerConfig = target.appTimerConfig.copy(
                        isEnabled = if (current.appTimerConfig.isEnabled) true else target.appTimerConfig.isEnabled,
                        maxSessionMinutes = target.appTimerConfig.maxSessionMinutes + (pkg to limit)
                    )
                )
            }
            rest.endsWith(SUFFIX_SCHEDULE) -> {
                val pkg = rest.removeSuffix(SUFFIX_SCHEDULE)
                val windows = current.appScheduleConfig.appSchedules[pkg] ?: return target
                target.copy(
                    appScheduleConfig = target.appScheduleConfig.copy(
                        isEnabled = if (current.appScheduleConfig.isEnabled) true else target.appScheduleConfig.isEnabled,
                        appSchedules = target.appScheduleConfig.appSchedules + (pkg to windows)
                    )
                )
            }
            rest.endsWith(GuardianLockedTargetSanitizer.SUFFIX_CURFEW_ALLOW) -> {
                val pkg = rest.removeSuffix(GuardianLockedTargetSanitizer.SUFFIX_CURFEW_ALLOW)
                val wl = if (pkg !in current.customCurfewWhitelistPackages) {
                    target.customCurfewWhitelistPackages - pkg
                } else target.customCurfewWhitelistPackages
                val bypass = if (pkg !in current.curfewVpnBypassPackages) {
                    target.curfewVpnBypassPackages - pkg
                } else target.curfewVpnBypassPackages
                val bl = if (pkg in current.customCurfewBlacklistPackages) {
                    target.customCurfewBlacklistPackages + pkg
                } else target.customCurfewBlacklistPackages
                target.copy(
                    customCurfewWhitelistPackages = wl,
                    curfewVpnBypassPackages = bypass,
                    customCurfewBlacklistPackages = bl
                )
            }
            else -> target
        }
    }
}
