package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.view.View
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppCounts
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.databinding.ActivityRemoteAppManagerBinding
import com.drmohammed.antiporn.ui.common.HisnChipBarMath
import com.google.android.material.chip.Chip

/**
 * Renders filter chips and resolves localized filter labels for [RemoteAppManagerActivity].
 */
internal object RemoteAppManagerFilterChipsBinder {

    fun resolveFilterLabelRes(filter: ManagedAppFilter): Int = when (filter) {
        ManagedAppFilter.ALL -> R.string.app_manager_filter_all
        ManagedAppFilter.FROZEN_NOW -> R.string.app_manager_filter_frozen_now
        ManagedAppFilter.DAILY_TIMER -> R.string.app_manager_filter_daily_timer
        ManagedAppFilter.SCHEDULED -> R.string.app_manager_filter_scheduled
        ManagedAppFilter.FROZEN_247 -> R.string.app_manager_filter_frozen_247
        ManagedAppFilter.PROTECTED_SHIELDS -> R.string.app_manager_filter_shields
        ManagedAppFilter.CURFEW_ALLOWED -> R.string.app_manager_filter_curfew
        ManagedAppFilter.NEW_PENDING -> R.string.app_manager_filter_pending
    }

    fun render(
        context: Context,
        binding: ActivityRemoteAppManagerBinding,
        selected: ManagedAppFilter,
        counts: ManagedAppCounts,
        localMode: Boolean
    ) {
        updateChip(context, binding.chipFilterAll, R.string.app_manager_filter_all, counts.all, selected == ManagedAppFilter.ALL, isAllFilter = true)
        updateChip(context, binding.chipFilterFrozenNow, R.string.app_manager_filter_frozen_now, counts.frozenNow, selected == ManagedAppFilter.FROZEN_NOW)
        updateChip(context, binding.chipFilterDailyTimer, R.string.app_manager_filter_daily_timer, counts.dailyTimer, selected == ManagedAppFilter.DAILY_TIMER)
        updateChip(context, binding.chipFilterScheduled, R.string.app_manager_filter_scheduled, counts.scheduled, selected == ManagedAppFilter.SCHEDULED)
        updateChip(context, binding.chipFilterFrozen247, R.string.app_manager_filter_frozen_247, counts.frozen247, selected == ManagedAppFilter.FROZEN_247)
        updateChip(context, binding.chipFilterShields, R.string.app_manager_filter_shields, counts.protectedShields, selected == ManagedAppFilter.PROTECTED_SHIELDS)
        updateChip(context, binding.chipFilterCurfewAllowed, R.string.app_manager_filter_curfew, counts.curfewAllowed, selected == ManagedAppFilter.CURFEW_ALLOWED)

        val showPending = localMode && (counts.newPending > 0 || selected == ManagedAppFilter.NEW_PENDING)
        binding.chipFilterPending.visibility = if (showPending) View.VISIBLE else View.GONE
        if (showPending) {
            updateChip(context, binding.chipFilterPending, R.string.app_manager_filter_pending, counts.newPending, selected == ManagedAppFilter.NEW_PENDING)
        }
    }

    private fun updateChip(
        context: Context,
        chip: Chip,
        labelRes: Int,
        count: Int,
        checked: Boolean,
        isAllFilter: Boolean = false
    ) {
        val baseLabel = context.getString(labelRes)
        val label = if (count > 0 || isAllFilter) {
            context.getString(R.string.app_manager_filter_count_format, baseLabel, count)
        } else {
            baseLabel
        }
        if (chip.text?.toString() != label) chip.text = label
        if (chip.isChecked != checked) chip.isChecked = checked
        chip.alpha = HisnChipBarMath.filterChipAlpha(count = count, isChecked = checked, isAllFilter = isAllFilter)
    }
}
