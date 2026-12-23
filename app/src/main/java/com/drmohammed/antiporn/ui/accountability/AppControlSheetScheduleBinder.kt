package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.graphics.Typeface
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.google.android.material.color.MaterialColors
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Locale

/**
 * Binds Section 2B (Per-App Daily Lock Schedule with up to 4 windows & weekday masks)
 * for [AppControlBottomSheet].
 */
internal class AppControlSheetScheduleBinder(
    private val viewModel: RemoteAppManagerViewModel,
    private val fragmentManager: FragmentManager,
    private val onApplyScheduleWindows: (
        packageName: String,
        updatedWindows: List<AppScheduleWindow>,
        onRevert: () -> Unit,
        onAccepted: () -> Unit
    ) -> Unit = { pkg, windows, _, onAccepted ->
        viewModel.setAppScheduleWindows(pkg, windows)
        onAccepted()
    }
) {
    private var selectedWindowIndex: Int = 0

    fun bindSchedule(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val ctx = binding.root.context
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val canEditSchedule = isEditable && !overview.isScheduleLockedByGuardian && !overview.isFrozen247
        val lockedSet = overview.guardianLockedScheduleWindows.toSet()

        if (overview.isScheduleLockedByGuardian) {
            binding.tvSheetSchedulePolicyHint.visibility = View.VISIBLE
            binding.tvSheetSchedulePolicyHint.text = ctx.getString(R.string.app_schedule_locked_by_guardian)
        } else if (lockedSet.isNotEmpty()) {
            binding.tvSheetSchedulePolicyHint.visibility = View.VISIBLE
            binding.tvSheetSchedulePolicyHint.text = ctx.getString(R.string.app_schedule_guardian_protected_toast)
        } else {
            binding.tvSheetSchedulePolicyHint.visibility = View.GONE
        }

        val windows = overview.scheduleWindows
        if (windows.isEmpty()) {
            selectedWindowIndex = 0
        } else {
            selectedWindowIndex = selectedWindowIndex.coerceIn(0, windows.lastIndex)
        }
        val activeWindow = windows.getOrNull(selectedWindowIndex)
        val isSelectedLocked = activeWindow != null && activeWindow in lockedSet
        val canModifySelected = canEditSchedule && !isSelectedLocked

        if (activeWindow == null) {
            binding.tvSheetScheduleSummary.text = ctx.getString(R.string.app_schedule_summary_off)
            binding.layoutScheduleTimeRow.visibility = View.GONE
            binding.chipGroupScheduleDays.visibility = View.GONE
        } else {
            val startStr = formatMinute(activeWindow.startMinuteOfDay)
            val endStr = formatMinute(activeWindow.endMinuteOfDay)
            binding.tvSheetScheduleSummary.text = if (windows.size > 1) {
                ctx.getString(R.string.app_schedule_summary_multi, windows.size)
            } else {
                ctx.getString(R.string.app_schedule_summary_window, startStr, endStr)
            }
            binding.layoutScheduleTimeRow.visibility = View.VISIBLE
            binding.chipGroupScheduleDays.visibility = View.VISIBLE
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

        binding.chipScheduleOff.isEnabled = canEditSchedule && lockedSet.isEmpty()
        listOf(
            binding.chipScheduleNight, binding.chipScheduleWork, binding.chipScheduleCustom,
            binding.btnScheduleStartTime, binding.btnScheduleEndTime
        ).forEach { it.isEnabled = canModifySelected || (windows.isEmpty() && canEditSchedule) }

        val pkg = overview.packageName
        val resyncSchedule = {
            val latest = viewModel.uiState.value
            if (binding.root.isAttachedToWindow) {
                latest.allOverviews.firstOrNull { it.packageName == pkg }?.let { bindSchedule(binding, it, latest) }
            }
        }
        binding.chipScheduleOff.setOnClickListener {
            onApplyScheduleWindows(pkg, emptyList(), resyncSchedule) {}
        }
        binding.chipScheduleNight.setOnClickListener {
            applyPresetToSelected(pkg, windows, AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN, resyncSchedule)
        }
        binding.chipScheduleWork.setOnClickListener {
            applyPresetToSelected(pkg, windows, AppScheduleWindow.DEFAULT_WORK_START_MIN, AppScheduleWindow.DEFAULT_WORK_END_MIN, resyncSchedule)
        }
        binding.chipScheduleCustom.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, windows, seed, isPickingStart = true, chainEndIfNew = activeWindow == null, appendNew = false)
        }
        binding.btnScheduleStartTime.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, windows, seed, isPickingStart = true, chainEndIfNew = false, appendNew = false)
        }
        binding.btnScheduleEndTime.setOnClickListener {
            val seed = activeWindow ?: AppScheduleWindow(AppScheduleWindow.DEFAULT_NIGHT_START_MIN, AppScheduleWindow.DEFAULT_NIGHT_END_MIN)
            openTimePicker(binding, pkg, windows, seed, isPickingStart = false, chainEndIfNew = false, appendNew = false)
        }

        bindDayChips(binding, pkg, windows, activeWindow, canModifySelected)
        bindWindowsList(binding, overview, state, windows, lockedSet, canEditSchedule)

        val showAdd = windows.isNotEmpty() && windows.size < AppScheduleConfig.MAX_WINDOWS_PER_APP && canEditSchedule
        binding.btnAddScheduleWindow.visibility = if (showAdd) View.VISIBLE else View.GONE
        binding.btnAddScheduleWindow.setOnClickListener {
            if (windows.size >= AppScheduleConfig.MAX_WINDOWS_PER_APP) {
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    message = ctx.getString(R.string.app_schedule_max_windows_reached, AppScheduleConfig.MAX_WINDOWS_PER_APP),
                    severity = HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardSheetFooter
                )
                return@setOnClickListener
            }
            val seed = AppScheduleWindow(AppScheduleWindow.DEFAULT_WORK_START_MIN, AppScheduleWindow.DEFAULT_WORK_END_MIN)
            openTimePicker(binding, pkg, windows, seed, isPickingStart = true, chainEndIfNew = true, appendNew = true)
        }
    }

    private fun applyPresetToSelected(
        packageName: String,
        windows: List<AppScheduleWindow>,
        startMin: Int,
        endMin: Int,
        onRevert: () -> Unit
    ) {
        val currentMask = windows.getOrNull(selectedWindowIndex)?.daysOfWeekMask ?: AppScheduleWindow.ALL_DAYS_MASK
        val replacement = AppScheduleWindow(startMin, endMin, daysOfWeekMask = currentMask)
        val updated = if (windows.isEmpty()) {
            listOf(replacement)
        } else {
            windows.toMutableList().apply { set(selectedWindowIndex.coerceIn(0, lastIndex), replacement) }
        }
        onApplyScheduleWindows(packageName, updated, onRevert) {}
    }

    private fun bindDayChips(
        binding: BottomSheetAppControlBinding,
        packageName: String,
        windows: List<AppScheduleWindow>,
        activeWindow: AppScheduleWindow?,
        enabled: Boolean
    ) {
        if (activeWindow == null) return
        val ctx = binding.root.context
        val dayChips = listOf(
            binding.chipDayMon, binding.chipDayTue, binding.chipDayWed,
            binding.chipDayThu, binding.chipDayFri, binding.chipDaySat, binding.chipDaySun
        )
        dayChips.forEachIndexed { bitIndex, chip ->
            val bit = 1 shl bitIndex
            chip.setOnCheckedChangeListener(null)
            chip.isChecked = (activeWindow.daysOfWeekMask and bit) != 0
            chip.isEnabled = enabled
            chip.setOnClickListener {
                val newMask = activeWindow.daysOfWeekMask xor bit
                if ((newMask and AppScheduleWindow.ALL_DAYS_MASK) == 0) {
                    chip.isChecked = true
                    HisnFeedback.show(
                        anchorContainer = binding.root,
                        messageRes = R.string.app_schedule_select_at_least_one_day,
                        severity = HisnFeedback.Severity.WARNING,
                        anchorView = binding.cardSheetFooter
                    )
                    return@setOnClickListener
                }
                val updatedWindow = activeWindow.copy(daysOfWeekMask = newMask)
                val updatedList = if (windows.isEmpty()) {
                    listOf(updatedWindow)
                } else {
                    windows.toMutableList().apply { set(selectedWindowIndex.coerceIn(0, lastIndex), updatedWindow) }
                }
                onApplyScheduleWindows(packageName, updatedList, {
                    val latest = viewModel.uiState.value
                    if (binding.root.isAttachedToWindow) {
                        latest.allOverviews.firstOrNull { it.packageName == packageName }
                            ?.let { bindSchedule(binding, it, latest) }
                    }
                }) {}
            }
        }
    }

    private fun bindWindowsList(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState,
        windows: List<AppScheduleWindow>,
        lockedSet: Set<AppScheduleWindow>,
        canEditSchedule: Boolean
    ) {
        val container = binding.layoutScheduleWindowsList
        container.removeAllViews()
        if (windows.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val ctx = binding.root.context
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val onSurfaceColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
        val variantColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val selectedBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)

        val density = ctx.resources.displayMetrics.density
        val padStart = (12 * density).toInt()
        val padEnd = (6 * density).toInt()
        val padVert = (7 * density).toInt()

        windows.forEachIndexed { index, window ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(padStart, padVert, padEnd, padVert)
                if (index == selectedWindowIndex) setBackgroundColor(selectedBg)
                setOnClickListener {
                    selectedWindowIndex = index
                    bindSchedule(binding, overview, state)
                }
            }
            val label = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "${formatMinute(window.startMinuteOfDay)} – ${formatMinute(window.endMinuteOfDay)}  •  ${formatDaysMask(ctx, window.daysOfWeekMask)}"
                textSize = 13f
                setTextColor(if (index == selectedWindowIndex) primaryColor else onSurfaceColor)
                setTypeface(typeface, if (index == selectedWindowIndex) Typeface.BOLD else Typeface.NORMAL)
            }
            row.addView(label)

            if (canEditSchedule && window !in lockedSet) {
                val sizePx = (48 * ctx.resources.displayMetrics.density).toInt()
                val removeBtn = ImageButton(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    setImageResource(R.drawable.ic_delete)
                    setColorFilter(variantColor)
                    val outValue = android.util.TypedValue()
                    if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) {
                        setBackgroundResource(outValue.resourceId)
                    } else {
                        background = null
                    }
                    contentDescription = ctx.getString(R.string.app_schedule_remove_window_desc)
                    setOnClickListener {
                        val remaining = windows.filterIndexed { i, _ -> i != index }
                        val prevIndex = selectedWindowIndex
                        onApplyScheduleWindows(
                            overview.packageName,
                            remaining,
                            {
                                selectedWindowIndex = prevIndex
                                val latest = viewModel.uiState.value
                                if (binding.root.isAttachedToWindow) {
                                    latest.allOverviews.firstOrNull { it.packageName == overview.packageName }
                                        ?.let { bindSchedule(binding, it, latest) }
                                }
                            },
                            {
                                if (selectedWindowIndex >= remaining.size) {
                                    selectedWindowIndex = (remaining.size - 1).coerceAtLeast(0)
                                }
                            }
                        )
                    }
                }
                row.addView(removeBtn)
            }
            container.addView(row)
        }
    }

    private fun openTimePicker(
        binding: BottomSheetAppControlBinding,
        packageName: String,
        windows: List<AppScheduleWindow>,
        seed: AppScheduleWindow,
        isPickingStart: Boolean,
        chainEndIfNew: Boolean,
        appendNew: Boolean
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
                openTimePicker(binding, packageName, windows, updated, isPickingStart = false, chainEndIfNew = false, appendNew = appendNew)
            } else if (updated.startMinuteOfDay == updated.endMinuteOfDay) {
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    messageRes = R.string.app_schedule_invalid_same_time,
                    severity = HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardSheetFooter
                )
                viewModel.uiState.value.allOverviews.firstOrNull { it.packageName == packageName }
                    ?.let { bindSchedule(binding, it, viewModel.uiState.value) }
            } else {
                val resyncNow = {
                    val latest = viewModel.uiState.value
                    if (binding.root.isAttachedToWindow) {
                        latest.allOverviews.firstOrNull { it.packageName == packageName }?.let { bindSchedule(binding, it, latest) }
                    }
                }
                val updatedList = when {
                    appendNew -> {
                        selectedWindowIndex = windows.size.coerceAtMost(AppScheduleConfig.MAX_WINDOWS_PER_APP - 1)
                        windows + updated
                    }
                    windows.isEmpty() -> listOf(updated)
                    else -> windows.toMutableList().apply { set(selectedWindowIndex.coerceIn(0, lastIndex), updated) }
                }
                onApplyScheduleWindows(packageName, updatedList, resyncNow) {}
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

    private fun formatDaysMask(ctx: Context, mask: Int): String {
        if ((mask and AppScheduleWindow.ALL_DAYS_MASK) == AppScheduleWindow.ALL_DAYS_MASK) {
            return ctx.getString(R.string.app_schedule_all_days)
        }
        val resIds = intArrayOf(
            R.string.day_short_mon, R.string.day_short_tue, R.string.day_short_wed,
            R.string.day_short_thu, R.string.day_short_fri, R.string.day_short_sat, R.string.day_short_sun
        )
        val activeLang = ctx.resources.configuration.locales[0]?.language ?: Locale.getDefault().language
        val separator = if (activeLang == "ar") "، " else ", "
        return resIds.indices
            .filter { (mask and (1 shl it)) != 0 }
            .joinToString(separator) { ctx.getString(resIds[it]) }
    }

    private fun formatMinute(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, AppScheduleWindow.MAX_MINUTE_OF_DAY)
        return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
    }
}
