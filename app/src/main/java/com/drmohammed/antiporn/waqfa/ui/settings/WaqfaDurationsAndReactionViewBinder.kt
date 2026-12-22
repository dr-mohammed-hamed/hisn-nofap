package com.drmohammed.antiporn.waqfa.ui.settings

import android.content.res.ColorStateList
import android.view.View
import android.widget.Toast
import androidx.core.view.ViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ViewWaqfaDurationsSectionBinding
import com.drmohammed.antiporn.databinding.ViewWaqfaTimeoutReactionSectionBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors

/**
 * Binds Waqfa Settings collapsible Section 3 (Quick Durations) and Section 4 (Timeout Reaction & Cooldown),
 * keeping [WaqfaSettingsActivity] concise and focused on lifecycle and navigation.
 */
internal class WaqfaDurationsAndReactionViewBinder(
    private val durationsBinding: ViewWaqfaDurationsSectionBinding,
    private val timeoutBinding: ViewWaqfaTimeoutReactionSectionBinding,
    private val chipColorsProvider: () -> WaqfaSelectableChipColors,
    private val isBindingUi: () -> Boolean,
    private val setBindingUi: (Boolean) -> Unit,
    private val viewModel: WaqfaSettingsViewModel,
    private val onRequestAddDuration: () -> Unit,
    private val onRequestEditCooldown: () -> Unit
) {
    private val cooldownPresetChips = linkedMapOf<Int, Chip>()
    private var chipCooldownCustom: Chip? = null
    private var lastRenderedDurationsSignature: String = ""
    private var isDurationsExpanded = false
    private var isTimeoutExpanded = false

    fun setup(durationsExpanded: Boolean = false, timeoutExpanded: Boolean = false) {
        setupCooldownPresets()
        setupListeners()
        setExpandedStates(durationsExpanded, timeoutExpanded, animate = false)
    }

    fun isDurationsExpanded(): Boolean = isDurationsExpanded
    fun isTimeoutExpanded(): Boolean = isTimeoutExpanded

    fun cancelAnimations() {
        durationsBinding.ivDurationsChevron.animate().cancel()
        timeoutBinding.ivTimeoutReactionChevron.animate().cancel()
    }

    fun setExpandedStates(durationsExpanded: Boolean, timeoutExpanded: Boolean, animate: Boolean = false) {
        isDurationsExpanded = durationsExpanded
        isTimeoutExpanded = timeoutExpanded
        applySectionExpanded(
            header = durationsBinding.rowDurationsHeader,
            body = durationsBinding.layoutDurationsBody,
            chevron = durationsBinding.ivDurationsChevron,
            expanded = durationsExpanded,
            animate = animate
        )
        applySectionExpanded(
            header = timeoutBinding.rowTimeoutReactionHeader,
            body = timeoutBinding.layoutTimeoutReactionBody,
            chevron = timeoutBinding.ivTimeoutReactionChevron,
            expanded = timeoutExpanded,
            animate = animate
        )
    }

    private fun applySectionExpanded(
        header: View,
        body: View,
        chevron: View,
        expanded: Boolean,
        animate: Boolean
    ) {
        body.visibility = if (expanded) View.VISIBLE else View.GONE
        val targetRotation = if (expanded) 180f else 0f
        chevron.animate().cancel()
        if (animate) {
            chevron.animate().rotation(targetRotation).setDuration(180L).start()
        } else {
            chevron.rotation = targetRotation
        }
        val stateRes = if (expanded) {
            R.string.waqfa_section_expanded_state
        } else {
            R.string.waqfa_section_collapsed_state
        }
        ViewCompat.setStateDescription(header, header.context.getString(stateRes))
    }

    private fun setupCooldownPresets() {
        val ctx = timeoutBinding.root.context
        timeoutBinding.cgCooldownPresets.removeAllViews()
        cooldownPresetChips.clear()

        val chipColors = chipColorsProvider()
        val strokeWidthPx = ctx.resources.displayMetrics.density
        val minShort = ctx.getString(R.string.waqfa_min_short)

        for (preset in COOLDOWN_PRESETS) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                tag = preset
                text = ctx.getString(R.string.waqfa_minutes_short_format, preset, minShort)
                isCheckable = true
                isCheckedIconVisible = false
                setEnsureMinTouchTargetSize(true)
                chipBackgroundColor = chipColors.background
                setTextColor(chipColors.text)
                chipStrokeColor = chipColors.stroke
                chipStrokeWidth = strokeWidthPx
                setOnClickListener {
                    if (isBindingUi()) return@setOnClickListener
                    HisnHaptics.toggle(this)
                    viewModel.setCooldownMinutes(preset)
                    val previous = isBindingUi()
                    setBindingUi(true)
                    try {
                        renderCooldownPresetSelection(viewModel.uiState.value.config.cooldownMinutes)
                    } finally {
                        setBindingUi(previous)
                    }
                }
            }
            cooldownPresetChips[preset] = chip
            timeoutBinding.cgCooldownPresets.addView(chip)
        }

        chipCooldownCustom = Chip(ctx).apply {
            id = View.generateViewId()
            text = ctx.getString(R.string.waqfa_chip_custom)
            isCheckable = true
            isCheckedIconVisible = false
            setEnsureMinTouchTargetSize(true)
            chipBackgroundColor = chipColors.background
            setTextColor(chipColors.text)
            chipStrokeColor = chipColors.stroke
            chipStrokeWidth = strokeWidthPx
            setOnClickListener {
                if (isBindingUi()) return@setOnClickListener
                HisnHaptics.toggle(this)
                onRequestEditCooldown()
            }
        }.also { timeoutBinding.cgCooldownPresets.addView(it) }
    }

    private fun setupListeners() {
        durationsBinding.rowDurationsHeader.setOnClickListener {
            HisnHaptics.toggle(it)
            isDurationsExpanded = !isDurationsExpanded
            applySectionExpanded(
                header = durationsBinding.rowDurationsHeader,
                body = durationsBinding.layoutDurationsBody,
                chevron = durationsBinding.ivDurationsChevron,
                expanded = isDurationsExpanded,
                animate = true
            )
        }

        timeoutBinding.rowTimeoutReactionHeader.setOnClickListener {
            HisnHaptics.toggle(it)
            isTimeoutExpanded = !isTimeoutExpanded
            applySectionExpanded(
                header = timeoutBinding.rowTimeoutReactionHeader,
                body = timeoutBinding.layoutTimeoutReactionBody,
                chevron = timeoutBinding.ivTimeoutReactionChevron,
                expanded = isTimeoutExpanded,
                animate = true
            )
        }

        timeoutBinding.rgTimeoutReaction.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi()) return@setOnCheckedChangeListener
            when (checkedId) {
                R.id.rbExitOnly -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.EXIT_ONLY)
                    timeoutBinding.cardCooldownDuration.visibility = View.GONE
                }
                R.id.rbExitAndFreeze -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.EXIT_AND_FREEZE)
                    timeoutBinding.cardCooldownDuration.visibility = View.VISIBLE
                }
                R.id.rbNotifyOnly -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.NOTIFY_ONLY)
                    timeoutBinding.cardCooldownDuration.visibility = View.GONE
                }
            }
        }

        durationsBinding.btnAddDuration.setOnClickListener {
            HisnHaptics.toggle(it)
            onRequestAddDuration()
        }
    }

    fun render(config: WaqfaConfig) {
        val ctx = timeoutBinding.root.context
        if (durationsBinding.swAllowCustomDuration.isChecked != config.allowCustomDuration) {
            durationsBinding.swAllowCustomDuration.isChecked = config.allowCustomDuration
        }
        if (durationsBinding.swAllowOpenSession.isChecked != config.allowOpenSession) {
            durationsBinding.swAllowOpenSession.isChecked = config.allowOpenSession
        }

        val minShort = ctx.getString(R.string.waqfa_min_short)
        durationsBinding.tvDurationsSummary.text = config.quickDurationsMinutes.joinToString(" · ") {
            ctx.getString(R.string.waqfa_minutes_short_format, it, minShort)
        }

        when (config.timeoutReactionType) {
            WaqfaTimeoutReactionType.EXIT_ONLY -> {
                timeoutBinding.rbExitOnly.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.GONE
                timeoutBinding.tvTimeoutReactionSummary.text = ctx.getString(R.string.waqfa_reaction_exit_only_short)
            }
            WaqfaTimeoutReactionType.EXIT_AND_FREEZE -> {
                timeoutBinding.rbExitAndFreeze.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.VISIBLE
                timeoutBinding.tvTimeoutReactionSummary.text = ctx.getString(
                    R.string.waqfa_reaction_exit_and_freeze_short,
                    config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
                )
            }
            WaqfaTimeoutReactionType.NOTIFY_ONLY -> {
                timeoutBinding.rbNotifyOnly.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.GONE
                timeoutBinding.tvTimeoutReactionSummary.text = ctx.getString(R.string.waqfa_reaction_notify_only_short)
            }
        }

        val cooldown = config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        renderCooldownPresetSelection(cooldown)

        val durationsSig = config.quickDurationsMinutes.joinToString(",")
        if (durationsSig != lastRenderedDurationsSignature) {
            lastRenderedDurationsSignature = durationsSig
            renderQuickDurationChips(config.quickDurationsMinutes)
        }
    }

    fun syncCooldownSelection(cooldownMinutes: Int) {
        val clamped = cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        val previous = isBindingUi()
        setBindingUi(true)
        try {
            renderCooldownPresetSelection(clamped)
        } finally {
            setBindingUi(previous)
        }
    }

    private fun renderCooldownPresetSelection(cooldownMinutes: Int) {
        val ctx = timeoutBinding.root.context
        val matchingChip = cooldownPresetChips[cooldownMinutes]
        val customChip = chipCooldownCustom
        if (matchingChip != null) {
            customChip?.text = ctx.getString(R.string.waqfa_chip_custom)
            if (!matchingChip.isChecked) {
                timeoutBinding.cgCooldownPresets.check(matchingChip.id)
            }
        } else if (customChip != null) {
            customChip.text = ctx.getString(R.string.waqfa_chip_custom_format, cooldownMinutes)
            if (!customChip.isChecked) {
                timeoutBinding.cgCooldownPresets.check(customChip.id)
            }
        } else {
            timeoutBinding.cgCooldownPresets.clearCheck()
        }
    }

    private fun renderQuickDurationChips(durations: List<Int>) {
        val ctx = durationsBinding.root.context
        val chipGroup = durationsBinding.cgQuickDurations
        chipGroup.removeAllViews()
        val surfaceContainer = MaterialColors.getColor(
            durationsBinding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )
        val defaultBorder = MaterialColors.getColor(
            durationsBinding.root,
            com.google.android.material.R.attr.colorOutlineVariant
        )
        val onSurfaceColor = MaterialColors.getColor(
            durationsBinding.root,
            com.google.android.material.R.attr.colorOnSurface
        )
        val onSurfaceVariant = MaterialColors.getColor(
            durationsBinding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        val strokeWidthPx = ctx.resources.displayMetrics.density

        for (duration in durations) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                text = ctx.resources.getQuantityString(R.plurals.waqfa_minutes_plural, duration, duration)
                isCloseIconVisible = true
                isCheckable = false
                setEnsureMinTouchTargetSize(true)
                setTextColor(onSurfaceColor)
                closeIconTint = ColorStateList.valueOf(onSurfaceVariant)
                chipBackgroundColor = ColorStateList.valueOf(surfaceContainer)
                chipStrokeColor = ColorStateList.valueOf(defaultBorder)
                chipStrokeWidth = strokeWidthPx
                setOnCloseIconClickListener {
                    HisnHaptics.toggle(this)
                    val success = viewModel.removeQuickDuration(duration)
                    if (!success) {
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.waqfa_error_min_one_duration),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            chipGroup.addView(chip)
        }
    }

    companion object {
        private const val MIN_MINUTES = 1
        private const val MAX_MINUTES = 180
        private val COOLDOWN_PRESETS = listOf(1, 3, 5, 10, 15)
    }
}
