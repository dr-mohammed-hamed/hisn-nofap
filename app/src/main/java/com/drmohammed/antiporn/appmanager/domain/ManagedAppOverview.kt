package com.drmohammed.antiporn.appmanager.domain

import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore

/**
 * Filter chips available in the unified App Manager ("إدارة التطبيقات").
 */
enum class ManagedAppFilter {
    ALL,
    FROZEN_NOW,
    DAILY_TIMER,
    SCHEDULED,
    FROZEN_247,
    PROTECTED_SHIELDS,
    CURFEW_ALLOWED,
    NEW_PENDING
}

/**
 * Dominant enforcement source currently holding an app suspended or restricted.
 */
enum class ActiveFreezeReason {
    BLACKLIST_247,
    APP_TIMER,
    SESSION_LIMIT,
    APP_SCHEDULE,
    WAQFA,
    PAGE_SHIELD,
    WORD_SHIELD,
    HIDDEN_BROWSER_SHIELD,
    CURFEW,
    APPROVAL_LOCK,
    UNKNOWN_EXTERNAL;

    companion object {
        fun fromOwnerShieldId(ownerShieldId: String): ActiveFreezeReason? = when (ownerShieldId) {
            FreezeLeaseStore.SHIELD_APP_TIMER -> APP_TIMER
            FreezeLeaseStore.SHIELD_SESSION_LIMIT -> SESSION_LIMIT
            FreezeLeaseStore.SHIELD_APP_SCHEDULE -> APP_SCHEDULE
            FreezeLeaseStore.SHIELD_WAQFA -> WAQFA
            FreezeLeaseStore.SHIELD_PAGE_SHIELD -> PAGE_SHIELD
            FreezeLeaseStore.SHIELD_WORD_SHIELD -> WORD_SHIELD
            FreezeLeaseStore.SHIELD_HIDDEN_BROWSER -> HIDDEN_BROWSER_SHIELD
            else -> null
        }
    }
}

/**
 * Badge counters displayed inside the App Manager filter chips.
 */
data class ManagedAppCounts(
    val all: Int = 0,
    val frozenNow: Int = 0,
    val dailyTimer: Int = 0,
    val scheduled: Int = 0,
    val frozen247: Int = 0,
    val protectedShields: Int = 0,
    val curfewAllowed: Int = 0,
    val newPending: Int = 0
)

/**
 * Unified, UI-ready domain projection of a single managed application combining
 * inventory metadata, DPM suspension state, freeze leases, daily quota usage,
 * curfew rules, AI scan status, Waqfa, Page Shield, Word Shield, and Zero-Trust approval state.
 */
data class ManagedAppOverview(
    val packageName: String,
    val appName: String,
    val isSystem: Boolean,
    val isHighRisk: Boolean,
    val isPhysicallySuspended: Boolean,
    val isFrozen247: Boolean,
    val activeFreezeOwners: List<String>,
    val activeFreezeReason: ActiveFreezeReason?,
    val freezeUntilEpochMs: Long?,
    val canQuickUnsuspend: Boolean,
    val dailyLimitMinutes: Int?,
    val guardianFloorLimitMinutes: Int?,
    val isDailyLimitLockedByGuardian: Boolean,
    val dailyUsedSeconds: Int,
    val dailyRemainingSeconds: Int?,
    val isDailyTimerExhausted: Boolean,
    val isCurfewWhitelisted: Boolean,
    val isCurfewVpnBypassed: Boolean,
    val isProtected: Boolean,
    val isAiScanConfigured: Boolean,
    val isAiScanActive: Boolean,
    val isWaqfaTargeted: Boolean,
    val hasPageShieldRules: Boolean,
    val pageShieldEnabledCount: Int,
    val isWordShieldFrozen: Boolean,
    val isHiddenBrowserFrozen: Boolean = false,
    val isHiddenBrowserTargeted: Boolean = false,
    val enabledPageShieldIds: Set<String> = emptySet(),
    val isApprovalPending: Boolean,
    val isApprovalRejected: Boolean,
    val scheduleWindows: List<com.drmohammed.antiporn.core.model.AppScheduleWindow> = emptyList(),
    val guardianLockedScheduleWindows: List<com.drmohammed.antiporn.core.model.AppScheduleWindow> = emptyList(),
    val isScheduleLockedByGuardian: Boolean = false,
    val isHiddenAsFreezeFallback: Boolean = false
) {
    val isFrozenNow: Boolean
        get() = isPhysicallySuspended || isHiddenAsFreezeFallback || isFrozen247 || activeFreezeOwners.isNotEmpty()

    val hasActiveSchedule: Boolean
        get() = scheduleWindows.any { it.isEnabled && it.isValid() }

    val hasAnyShieldProtection: Boolean
        get() = isProtected || isWaqfaTargeted || hasPageShieldRules || isAiScanActive ||
            isWordShieldFrozen || isHiddenBrowserFrozen || isHiddenBrowserTargeted

    fun matchesFilter(filter: ManagedAppFilter): Boolean = when (filter) {
        ManagedAppFilter.ALL -> true
        ManagedAppFilter.FROZEN_NOW -> isFrozenNow
        ManagedAppFilter.DAILY_TIMER -> dailyLimitMinutes != null
        ManagedAppFilter.SCHEDULED -> hasActiveSchedule
        ManagedAppFilter.FROZEN_247 -> isFrozen247
        ManagedAppFilter.PROTECTED_SHIELDS -> hasAnyShieldProtection
        ManagedAppFilter.CURFEW_ALLOWED -> isCurfewWhitelisted
        ManagedAppFilter.NEW_PENDING -> isApprovalPending || isApprovalRejected
    }
}
