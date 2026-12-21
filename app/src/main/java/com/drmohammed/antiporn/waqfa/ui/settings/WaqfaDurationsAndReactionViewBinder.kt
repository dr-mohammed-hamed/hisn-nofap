package com.drmohammed.antiporn.waqfa.ui.settings

import android.content.res.ColorStateList
import android.view.View
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ViewWaqfaDurationsSectionBinding
import com.drmohammed.antiporn.databinding.ViewWaqfaTimeoutReactionSectionBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors

/**
 * Binds Waqfa Settings Section 3 (Quick Durations) and Section 4 (Timeout Reaction & Cooldown),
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
    private var lastRenderedDurationsSignature: String = ""

    fun setup() {
        setupCooldownPresets()
        setupListeners()
    }

    private fun setupCooldownPresets() {
        val ctx = timeoutBinding.root.context
        timeoutBinding.cgCooldownPresets.removeAllViews()
        cooldownPresetChips.clear()

        val chipColors = chipColorsProvider()
        val strokeWidthPx = ctx.resources.displayMetrics.density

        for (preset in COOLDOWN_PRESETS) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                tag = preset
                text = ctx.resources.getQuantityString(R.plurals.waqfa_minutes_plural, preset, preset)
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
                    setBindingUi(true)
                    try {
                        renderCooldownPresetSelection(viewModel.uiState.value.config.cooldownMinutes)
                    } finally {
                        setBindingUi(false)
                    }
                }
            }
            cooldownPresetChips[preset] = chip
            timeoutBinding.cgCooldownPresets.addView(chip)
        }
    }

    private fun setupListeners() {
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

        timeoutBinding.btnCooldownMinus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.decrementCooldownMinutes()
        }
        timeoutBinding.btnCooldownPlus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.incrementCooldownMinutes()
        }
        timeoutBinding.cardCooldownValue.setOnClickListener {
            HisnHaptics.toggle(it)
            onRequestEditCooldown()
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

        when (config.timeoutReactionType) {
            WaqfaTimeoutReactionType.EXIT_ONLY -> {
                timeoutBinding.rbExitOnly.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.GONE
            }
            WaqfaTimeoutReactionType.EXIT_AND_FREEZE -> {
                timeoutBinding.rbExitAndFreeze.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.VISIBLE
            }
            WaqfaTimeoutReactionType.NOTIFY_ONLY -> {
                timeoutBinding.rbNotifyOnly.isChecked = true
                timeoutBinding.cardCooldownDuration.visibility = View.GONE
            }
        }

        val cooldown = config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        val cooldownText = ctx.resources.getQuantityString(R.plurals.waqfa_minutes_plural, cooldown, cooldown)
        timeoutBinding.tvCooldownValue.text = cooldownText
        timeoutBinding.cardCooldownValue.contentDescription = ctx.getString(
            R.string.waqfa_value_cd_format,
            ctx.getString(R.string.waqfa_dialog_edit_cooldown_title),
            cooldownText
        )
        timeoutBinding.btnCooldownMinus.isEnabled = cooldown > MIN_MINUTES
        timeoutBinding.btnCooldownPlus.isEnabled = cooldown < MAX_MINUTES
        renderCooldownPresetSelection(cooldown)

        val durationsSig = config.quickDurationsMinutes.joinToString(",")
        if (durationsSig != lastRenderedDurationsSignature) {
            lastRenderedDurationsSignature = durationsSig
            renderQuickDurationChips(config.quickDurationsMinutes)
        }
    }

    private fun renderCooldownPresetSelection(cooldownMinutes: Int) {
        val matchingChip = cooldownPresetChips[cooldownMinutes]
        if (matchingChip != null) {
            if (!matchingChip.isChecked) {
                timeoutBinding.cgCooldownPresets.check(matchingChip.id)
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
