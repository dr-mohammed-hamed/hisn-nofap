package com.drmohammed.antiporn.waqfa.ui.gate

import android.content.res.ColorStateList
import android.view.View
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/**
 * Renders quick, custom, and open-session duration chips for [WaqfaGateActivity].
 */
internal object WaqfaDurationChipsRenderer {

    fun render(
        chipGroup: ChipGroup,
        state: WaqfaGateUiState,
        primaryColor: Int,
        primaryContainer: Int,
        onPrimaryContainer: Int,
        surfaceContainer: Int,
        defaultBorder: Int,
        onSurfaceColor: Int,
        onSelectDuration: (Int) -> Unit,
        onSelectCustom: () -> Unit,
        onSelectOpen: () -> Unit
    ) {
        val ctx = chipGroup.context
        val checkedStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val textColors = ColorStateList(checkedStates, intArrayOf(onPrimaryContainer, onSurfaceColor))
        val bgColors = ColorStateList(checkedStates, intArrayOf(primaryContainer, surfaceContainer))
        val strokeColors = ColorStateList(checkedStates, intArrayOf(primaryColor, defaultBorder))

        chipGroup.isSingleSelection = true
        chipGroup.removeAllViews()

        for (duration in state.availableDurations) {
            val isSelected = !state.isOpenSession &&
                state.customDurationMinutes == null &&
                duration == state.selectedDurationMinutes
            chipGroup.addView(
                buildChip(
                    chipGroup = chipGroup,
                    label = ctx.getString(R.string.waqfa_minutes_format, duration),
                    checkable = true,
                    checked = isSelected,
                    textColors = textColors,
                    bgColors = bgColors,
                    strokeColors = strokeColors
                ) {
                    HisnHaptics.toggle(it)
                    onSelectDuration(duration)
                }
            )
        }

        if (state.allowCustomDuration) {
            val customText = if (state.customDurationMinutes != null) {
                ctx.getString(R.string.waqfa_chip_custom_format, state.customDurationMinutes)
            } else {
                ctx.getString(R.string.waqfa_chip_custom)
            }
            chipGroup.addView(
                buildChip(
                    chipGroup = chipGroup,
                    label = customText,
                    checkable = state.customDurationMinutes != null,
                    checked = state.customDurationMinutes != null && !state.isOpenSession,
                    textColors = textColors,
                    bgColors = bgColors,
                    strokeColors = strokeColors
                ) {
                    HisnHaptics.toggle(it)
                    onSelectCustom()
                }
            )
        }

        if (state.allowOpenSession) {
            chipGroup.addView(
                buildChip(
                    chipGroup = chipGroup,
                    label = ctx.getString(R.string.waqfa_chip_open),
                    checkable = true,
                    checked = state.isOpenSession,
                    textColors = textColors,
                    bgColors = bgColors,
                    strokeColors = strokeColors
                ) {
                    HisnHaptics.toggle(it)
                    onSelectOpen()
                }
            )
        }
    }

    private fun buildChip(
        chipGroup: ChipGroup,
        label: String,
        checkable: Boolean,
        checked: Boolean,
        textColors: ColorStateList,
        bgColors: ColorStateList,
        strokeColors: ColorStateList,
        onClick: (View) -> Unit
    ): Chip = Chip(chipGroup.context).apply {
        id = View.generateViewId()
        text = label
        isCheckable = checkable
        isChecked = checked
        setTextColor(textColors)
        chipBackgroundColor = bgColors
        chipStrokeColor = strokeColors
        chipStrokeWidth = 2f
        setOnClickListener(onClick)
    }
}
