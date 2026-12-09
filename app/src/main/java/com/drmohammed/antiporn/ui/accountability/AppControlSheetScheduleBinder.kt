package com.drmohammed.antiporn.ui.accountability

import android.text.format.DateFormat
import android.view.View
import android.widget.Toast
import androidx.fragment.app.FragmentManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Locale

/**
 * Binds Section 2B (Per-App Daily Lock Schedule) for [AppControlBottomSheet].
 */
internal class AppControlSheetScheduleBinder(
    private val viewModel: RemoteAppManagerViewModel,
    private val fragmentManager: FragmentManager
) {

    fun bindSchedule(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val ctx = binding.root.context
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val isLocked = overview.isScheduleLockedByGuardian || overview.guardianLockedScheduleWindows.isNotEmpty()
        val enabled = isEditable && !isLocked && !overview.isFrozen247

        if (overview.isScheduleLockedByGuardian) {
            binding.tvSheetSchedulePolicyHint.visibility = View.VISIBLE
            binding.tvSheetSchedulePolicyHint.text = ctx.getString(R.string.app_schedule_locked_by_guardian)
        } else if (overview.guardianLockedScheduleWindows.isNotEmpty()) {
            binding.tvSheetSchedulePolicyHint.visibility = View.VISIBLE
            binding.tvSheetSchedulePolicyHint.text = ctx.getString(R.string.app_schedule_guardian_protected_toast)
        } else {
            binding.tvSheetSchedulePolicyHint.visibility = View.GONE
        }

        val activeWindow = overview.scheduleWindows.firstOrNull()
        if (activeWindow == null) {
            binding.tvSheetScheduleSummary.text = ctx.getString(R.string.app_schedule_summary_off)
            binding.layoutScheduleTimeRow.visibility = View.GONE
        } else {
            val startStr = formatMinute(activeWindow.startMinuteOfDay)
            val endStr = formatMinute(activeWindow.endMinuteOfDay)
            binding.tvSheetScheduleSummary.text = ctx.getString(R.string.app_schedule_summary_window, startStr, endStr)
            binding.layoutScheduleTimeRow.visibility = View.VISIBLE
            binding.btnScheduleStartTime.text = ctx.getString(R.string.app_schedule_btn_start, startStr)
            binding.btnScheduleEndTime.text = ctx.getString(R.string.app_schedule_btn_end, endStr)
        }

        val checkedId = when {
            activeWindow == null -> R.id.chipScheduleOff
            activeWindow.startMinuteOfDay == AppScheduleWindow.DEFAULT_NIGHT_START_MIN &&
                activeWindow.endMinuteOfDay == AppScheduleWindow.DEFAULT_NIGHT_END_MIN -> R.id.chipScheduleNight
            activeWindow.startMinuteOfDay == AppScheduleWindow.DEFAULT_WORK_START_MIN &&
                activeWindow.endMinuteOfDay == AppScheduleWindow.DEFAULT_WORK_END_MIN -> R.id.chipScheduleWork
            else -> R.id.chipScheduleCustom
        }
        binding.chipGroupAppSchedule.check(checkedId)

        listOf(
            binding.chipScheduleOff,
            binding.chipScheduleNight,
            binding.chipScheduleWork,
            binding.chipScheduleCustom,
            binding.btnScheduleStartTime,
            binding.btnScheduleEndTime
        ).forEach { it.isEnabled = enabled }

        val pkg = overview.packageName
        binding.chipScheduleOff.setOnClickListener { viewModel.setAppSchedule(pkg, null) }
        binding.chipScheduleNight.setOnClickListener {
            viewModel.setAppSchedule(pkg, AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN))
        }
        binding.chipScheduleWork.setOnClickListener {
            viewModel.setAppSchedule(pkg, AppScheduleWindow(AppScheduleWindow.DEFAULT_WORK_START_MIN, AppScheduleWindow.DEFAULT_WORK_END_MIN))
        }
        binding.chipScheduleCustom.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, seed, isPickingStart = true, chainEndIfNew = activeWindow == null)
        }
        binding.btnScheduleStartTime.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, seed, isPickingStart = true, chainEndIfNew = false)
        }
        binding.btnScheduleEndTime.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, seed, isPickingStart = false, chainEndIfNew = false)
        }
    }

    private fun openTimePicker(
        binding: BottomSheetAppControlBinding,
        packageName: String,
        seed: AppScheduleWindow,
        isPickingStart: Boolean,
        chainEndIfNew: Boolean
    ) {
        val ctx = binding.root.context
        val initialMin = if (isPickingStart) seed.startMinuteOfDay else seed.endMinuteOfDay
        val timeFormat = if (DateFormat.is24HourFormat(ctx)) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(timeFormat)
            .setHour(initialMin / 60)
            .setMinute(initialMin % 60)
            .build()

        picker.addOnPositiveButtonClickListener {
            val pickedMin = picker.hour * 60 + picker.minute
            val updated = if (isPickingStart) {
                seed.copy(startMinuteOfDay = pickedMin)
            } else {
                seed.copy(endMinuteOfDay = pickedMin)
            }
            if (chainEndIfNew && isPickingStart) {
                openTimePicker(binding, packageName, updated, isPickingStart = false, chainEndIfNew = false)
            } else if (updated.startMinuteOfDay == updated.endMinuteOfDay) {
                Toast.makeText(ctx, R.string.app_schedule_invalid_same_time, Toast.LENGTH_SHORT).show()
                bindSchedule(binding, viewModel.uiState.value.allOverviews.firstOrNull { it.packageName == packageName } ?: return@addOnPositiveButtonClickListener, viewModel.uiState.value)
            } else {
                viewModel.setAppSchedule(packageName, updated)
            }
        }
        val resyncUi = {
            val latest = viewModel.uiState.value
            if (binding.root.isAttachedToWindow) {
                latest.allOverviews.firstOrNull { it.packageName == packageName }?.let { bindSchedule(binding, it, latest) }
            }
        }
        picker.addOnNegativeButtonClickListener { resyncUi() }
        picker.addOnCancelListener { resyncUi() }
        val tag = if (isPickingStart) "AppSchedStartPicker" else "AppSchedEndPicker"
        if (fragmentManager.isStateSaved || fragmentManager.isDestroyed || fragmentManager.findFragmentByTag(tag) != null) return
        picker.show(fragmentManager, tag)
    }

    private fun formatMinute(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, AppScheduleWindow.MAX_MINUTE_OF_DAY)
        return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
    }
}
