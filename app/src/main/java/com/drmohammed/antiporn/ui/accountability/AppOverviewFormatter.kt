package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ActiveFreezeReason
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared presentation helpers for [RemoteAppsAdapter] and [AppControlBottomSheet],
 * preventing duplicate status/timer string formatting across UI layers.
 */
internal object AppOverviewFormatter {

    fun formatFreezeReason(context: Context, reason: ActiveFreezeReason?): String = when (reason) {
        ActiveFreezeReason.BLACKLIST_247 -> context.getString(R.string.app_status_frozen_247)
        ActiveFreezeReason.APP_TIMER -> context.getString(R.string.app_status_frozen_app_timer)
        ActiveFreezeReason.SESSION_LIMIT -> context.getString(R.string.app_timer_notif_session_frozen_title)
        ActiveFreezeReason.APP_SCHEDULE -> context.getString(R.string.app_status_frozen_app_schedule)
        ActiveFreezeReason.WAQFA -> context.getString(R.string.app_status_frozen_waqfa)
        ActiveFreezeReason.PAGE_SHIELD -> context.getString(R.string.app_status_frozen_page_shield)
        ActiveFreezeReason.WORD_SHIELD -> context.getString(R.string.app_status_frozen_word_shield)
        ActiveFreezeReason.HIDDEN_BROWSER_SHIELD -> context.getString(R.string.app_status_frozen_hidden_browser)
        ActiveFreezeReason.CURFEW -> context.getString(R.string.app_status_frozen_curfew)
        ActiveFreezeReason.APPROVAL_LOCK -> context.getString(R.string.app_status_frozen_approval)
        ActiveFreezeReason.UNKNOWN_EXTERNAL -> context.getString(R.string.app_status_frozen_external)
        null -> context.getString(R.string.app_status_active_normal)
    }

    fun formatFreezeUntil(context: Context, overview: ManagedAppOverview): String? {
        if (overview.isFrozen247) return null
        if (overview.activeFreezeReason == ActiveFreezeReason.APP_TIMER) {
            return context.getString(R.string.app_badge_freeze_until_midnight)
        }
        val endMs = overview.freezeUntilEpochMs ?: return null
        val formattedTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(endMs))
        return context.getString(R.string.app_badge_freeze_until_time, formattedTime)
    }

    fun formatShieldOwnerNames(context: Context, ownerIds: List<String>): String {
        val labels = ownerIds.mapNotNull { owner ->
            when (owner) {
                FreezeLeaseStore.SHIELD_APP_TIMER -> context.getString(R.string.feature_name_app_timer)
                FreezeLeaseStore.SHIELD_SESSION_LIMIT -> context.getString(R.string.app_session_limit_section_label)
                FreezeLeaseStore.SHIELD_APP_SCHEDULE -> context.getString(R.string.feature_name_app_schedule)
                FreezeLeaseStore.SHIELD_WAQFA -> context.getString(R.string.app_badge_shield_waqfa)
                FreezeLeaseStore.SHIELD_PAGE_SHIELD -> context.getString(R.string.feature_name_page_shield)
                FreezeLeaseStore.SHIELD_WORD_SHIELD -> context.getString(R.string.feature_name_word_shield)
                FreezeLeaseStore.SHIELD_HIDDEN_BROWSER -> context.getString(R.string.feature_name_hidden_browser)
                else -> null
            }
        }
        return labels.joinToString(" • ")
    }

    fun formatCompactTimerBadge(context: Context, overview: ManagedAppOverview): String? {
        val limit = overview.dailyLimitMinutes ?: return null
        val remainingSec = overview.dailyRemainingSeconds ?: (limit * 60)
        return if (remainingSec <= 0) {
            context.getString(R.string.app_badge_timer_exhausted, limit)
        } else {
            val remMin = (remainingSec + 59) / 60
            context.getString(R.string.app_badge_timer_remaining, remMin, limit)
        }
    }

    fun formatCompactShieldsBadge(context: Context, overview: ManagedAppOverview): String? {
        val parts = mutableListOf<String>()
        overview.scheduleWindows.firstOrNull()?.let { w ->
            val start = String.format(Locale.US, "%02d:%02d", w.startMinuteOfDay / 60, w.startMinuteOfDay % 60)
            val end = String.format(Locale.US, "%02d:%02d", w.endMinuteOfDay / 60, w.endMinuteOfDay % 60)
            parts.add(context.getString(R.string.app_schedule_badge_compact, start, end))
        }
        if (overview.isWaqfaTargeted) parts.add(context.getString(R.string.app_badge_shield_waqfa))
        if (overview.hasPageShieldRules) {
            parts.add(context.getString(R.string.app_badge_shield_pages, overview.pageShieldEnabledCount))
        }
        if (overview.isProtected) parts.add(context.getString(R.string.app_badge_shield_protect))
        if (overview.isAiScanActive) parts.add(context.getString(R.string.app_badge_shield_ai))
        if (overview.isCurfewWhitelisted) parts.add(context.getString(R.string.app_badge_curfew_allowed))
        if (overview.isApprovalRejected) {
            parts.add(context.getString(R.string.app_badge_rejected_approval))
        } else if (overview.isApprovalPending) {
            parts.add(context.getString(R.string.app_badge_pending_approval))
        }
        return if (parts.isEmpty()) null else parts.joinToString(" • ")
    }

    fun formatUsageStatsLine(context: Context, overview: ManagedAppOverview): String {
        val usedMin = overview.dailyUsedSeconds / 60
        val limit = overview.dailyLimitMinutes
            ?: return context.getString(R.string.app_timer_usage_no_limit, usedMin)
        val remainingSec = overview.dailyRemainingSeconds ?: (limit * 60)
        return if (remainingSec <= 0) {
            context.getString(R.string.app_timer_usage_exhausted_note)
        } else {
            val remMin = (remainingSec + 59) / 60
            context.getString(R.string.app_timer_usage_progress_text, usedMin, limit, remMin)
        }
    }
}
