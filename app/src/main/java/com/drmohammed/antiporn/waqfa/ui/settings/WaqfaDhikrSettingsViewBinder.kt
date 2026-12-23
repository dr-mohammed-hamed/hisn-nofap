package com.drmohammed.antiporn.waqfa.ui.settings

import android.content.res.ColorStateList
import android.view.View
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import com.google.android.material.chip.Chip

/**
 * Color palette shared by selectable preset and option chips in Waqfa settings.
 */
internal data class WaqfaSelectableChipColors(
    val background: ColorStateList,
    val text: ColorStateList,
    val stroke: ColorStateList
)

/**
 * ViewBinder isolating all Waqfa Dhikr counter settings UI setup, event wiring, and rendering
 * from [WaqfaSettingsActivity] to keep the Activity compact and maintainable.
 */
internal class WaqfaDhikrSettingsViewBinder(
    private val binding: ActivityWaqfaSettingsBinding,
    private val chipColorsProvider: () -> WaqfaSelectableChipColors,
    private val isBindingUi: () -> Boolean,
    private val setBindingUi: (Boolean) -> Unit,
    private val viewModel: WaqfaSettingsViewModel,
    private val applySwitchRowAccessibility: (View, com.google.android.material.materialswitch.MaterialSwitch) -> Unit,
    private val onRequestEditCount: () -> Unit
) {
    private val context get() = binding.root.context
    private val dhikrCountPresetChips = linkedMapOf<Int, Chip>()
    private var chipDhikrCountCustom: Chip? = null
    private val dhikrOptionChips = linkedMapOf<String, Chip>()
    private val rapidTapActionChips = linkedMapOf<WaqfaRapidTapAction, Chip>()
    private var isSyncingCustomPhrase = false
    private var isSyncingRapidTapMessage = false

    fun setup() {
        val chipColors = chipColorsProvider()
        val strokeWidthPx = binding.root.resources.displayMetrics.density

        binding.cgDhikrCountPresets.removeAllViews()
        dhikrCountPresetChips.clear()
        for (count in WaqfaConfig.DHIKR_PRESET_COUNTS) {
            val chip = Chip(context).apply {
                id = View.generateViewId()
                tag = count
                text = count.toString()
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
                    viewModel.setDhikrTargetCount(count)
                    val previous = isBindingUi()
                    setBindingUi(true)
                    try {
                        renderCountPresetSelection(viewModel.uiState.value.config.dhikrTargetCount)
                    } finally {
                        setBindingUi(previous)
                    }
                }
            }
            dhikrCountPresetChips[count] = chip
            binding.cgDhikrCountPresets.addView(chip)
        }
        chipDhikrCountCustom = Chip(context).apply {
            id = View.generateViewId()
            text = context.getString(R.string.waqfa_chip_custom)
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
                onRequestEditCount()
            }
        }.also { binding.cgDhikrCountPresets.addView(it) }

        binding.cgDhikrOptions.removeAllViews()
        dhikrOptionChips.clear()
        val optionItems = listOf(
            WaqfaDhikrOption.SUBHANALLAH to R.string.waqfa_dhikr_preset_subhanallah,
            WaqfaDhikrOption.ALHAMDULILLAH to R.string.waqfa_dhikr_preset_alhamdulillah,
            WaqfaDhikrOption.LA_ILAHA_ILLALLAH to R.string.waqfa_dhikr_preset_la_ilaha_illallah,
            WaqfaDhikrOption.ALLAHU_AKBAR to R.string.waqfa_dhikr_preset_allahu_akbar,
            WaqfaDhikrOption.SALAWAT to R.string.waqfa_dhikr_preset_salawat,
            WaqfaDhikrOption.RANDOM to R.string.waqfa_dhikr_option_random,
            WaqfaDhikrOption.CUSTOM to R.string.waqfa_dhikr_option_custom
        )
        for ((option, labelRes) in optionItems) {
            val chip = Chip(context).apply {
                id = View.generateViewId()
                tag = option.id
                text = context.getString(labelRes)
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
                    viewModel.setDhikrOptionId(option.id)
                }
            }
            dhikrOptionChips[option.id] = chip
            binding.cgDhikrOptions.addView(chip)
        }

        binding.cgRapidTapAction.removeAllViews()
        rapidTapActionChips.clear()
        val rapidItems = listOf(
            WaqfaRapidTapAction.IGNORE_RAPID_TAP to R.string.waqfa_rapid_tap_ignore,
            WaqfaRapidTapAction.RESET_COUNT to R.string.waqfa_rapid_tap_reset,
            WaqfaRapidTapAction.RETREAT_HOME to R.string.waqfa_rapid_tap_retreat
        )
        for ((action, labelRes) in rapidItems) {
            val chip = Chip(context).apply {
                id = View.generateViewId()
                tag = action.name
                text = context.getString(labelRes)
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
                    viewModel.setDhikrRapidTapAction(action)
                }
            }
            rapidTapActionChips[action] = chip
            binding.cgRapidTapAction.addView(chip)
        }

        binding.tgPauseMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isBindingUi()) return@addOnButtonCheckedListener
            HisnHaptics.toggle(binding.tgPauseMode)
            when (checkedId) {
                R.id.btnPauseModeTimed -> viewModel.setPauseMode(WaqfaPauseMode.TIMED_BREATHING)
                R.id.btnPauseModeDhikr -> viewModel.setPauseMode(WaqfaPauseMode.DHIKR_COUNTER)
            }
        }

        binding.rowDhikrHaptic.setOnClickListener {
            HisnHaptics.toggle(it)
            binding.swDhikrHaptic.toggle()
        }
        applySwitchRowAccessibility(binding.rowDhikrHaptic, binding.swDhikrHaptic)
        binding.swDhikrHaptic.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi()) return@setOnCheckedChangeListener
            viewModel.setDhikrHapticEnabled(isChecked)
        }

        binding.rowRapidTapWarnOnly.setOnClickListener {
            HisnHaptics.toggle(it)
            binding.swRapidTapWarnOnly.toggle()
        }
        applySwitchRowAccessibility(binding.rowRapidTapWarnOnly, binding.swRapidTapWarnOnly)
        binding.swRapidTapWarnOnly.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi()) return@setOnCheckedChangeListener
            if (isChecked) {
                viewModel.setDhikrRapidTapAction(WaqfaRapidTapAction.WARN_ONLY)
            } else if (viewModel.uiState.value.config.dhikrRapidTapAction == WaqfaRapidTapAction.WARN_ONLY) {
                viewModel.setDhikrRapidTapAction(WaqfaRapidTapAction.IGNORE_RAPID_TAP)
            }
        }

        binding.etDhikrCustomPhrase.doAfterTextChanged { editable ->
            if (isBindingUi() || isSyncingCustomPhrase) return@doAfterTextChanged
            viewModel.setDhikrCustomPhrase(editable?.toString().orEmpty())
        }

        binding.etRapidTapMessage.doAfterTextChanged { editable ->
            if (isBindingUi() || isSyncingRapidTapMessage) return@doAfterTextChanged
            viewModel.setDhikrRapidTapMessage(editable?.toString().orEmpty())
        }
    }

    fun render(state: WaqfaSettingsUiState) {
        val config = state.config

        val isDhikrMode = config.pauseMode == WaqfaPauseMode.DHIKR_COUNTER
        val expectedModeButtonId = if (isDhikrMode) R.id.btnPauseModeDhikr else R.id.btnPauseModeTimed
        if (binding.tgPauseMode.checkedButtonId != expectedModeButtonId) {
            binding.tgPauseMode.check(expectedModeButtonId)
        }
        binding.rowProgressiveDelay.visibility = if (isDhikrMode) View.GONE else View.VISIBLE
        binding.layoutDhikrSettings.visibility = if (isDhikrMode) View.VISIBLE else View.GONE
        binding.dividerRapidTapWarnOnly.visibility = if (isDhikrMode) View.VISIBLE else View.GONE
        binding.rowRapidTapWarnOnly.visibility = if (isDhikrMode) View.VISIBLE else View.GONE

        val dhikrCount = config.dhikrTargetCount.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        renderCountPresetSelection(dhikrCount)

        val activeOption = WaqfaDhikrOption.fromId(config.dhikrOptionId)
        dhikrOptionChips[activeOption.id]?.let { matchingChip ->
            if (!matchingChip.isChecked) {
                binding.cgDhikrOptions.check(matchingChip.id)
            }
        }
        val showCustomInput = activeOption == WaqfaDhikrOption.CUSTOM
        binding.tilDhikrCustomPhrase.visibility = if (showCustomInput) View.VISIBLE else View.GONE
        val currentPhrase = binding.etDhikrCustomPhrase.text?.toString().orEmpty()
        if (!binding.etDhikrCustomPhrase.hasFocus() && currentPhrase != config.dhikrCustomPhrase) {
            isSyncingCustomPhrase = true
            try {
                binding.etDhikrCustomPhrase.setText(config.dhikrCustomPhrase)
                binding.etDhikrCustomPhrase.setSelection(binding.etDhikrCustomPhrase.text?.length ?: 0)
            } finally {
                isSyncingCustomPhrase = false
            }
        }

        if (binding.swDhikrHaptic.isChecked != config.dhikrHapticEnabled) {
            binding.swDhikrHaptic.isChecked = config.dhikrHapticEnabled
        }

        val isWarnOnly = config.dhikrRapidTapAction == WaqfaRapidTapAction.WARN_ONLY
        if (binding.swRapidTapWarnOnly.isChecked != isWarnOnly) {
            binding.swRapidTapWarnOnly.isChecked = isWarnOnly
        }
        if (isWarnOnly) {
            binding.cgRapidTapAction.clearCheck()
        } else {
            rapidTapActionChips[config.dhikrRapidTapAction]?.let { matchingChip ->
                if (!matchingChip.isChecked) {
                    binding.cgRapidTapAction.check(matchingChip.id)
                }
            }
        }

        val currentWarning = binding.etRapidTapMessage.text?.toString().orEmpty()
        if (!binding.etRapidTapMessage.hasFocus() && currentWarning != config.dhikrRapidTapMessage) {
            isSyncingRapidTapMessage = true
            try {
                binding.etRapidTapMessage.setText(config.dhikrRapidTapMessage)
                binding.etRapidTapMessage.setSelection(binding.etRapidTapMessage.text?.length ?: 0)
            } finally {
                isSyncingRapidTapMessage = false
            }
        }
    }

    fun syncCountSelection(dhikrCount: Int) {
        val clamped = dhikrCount.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        val previous = isBindingUi()
        setBindingUi(true)
        try {
            renderCountPresetSelection(clamped)
        } finally {
            setBindingUi(previous)
        }
    }

    private fun renderCountPresetSelection(dhikrCount: Int) {
        val matchingChip = dhikrCountPresetChips[dhikrCount]
        val customChip = chipDhikrCountCustom
        if (matchingChip != null) {
            customChip?.text = context.getString(R.string.waqfa_chip_custom)
            if (!matchingChip.isChecked) {
                binding.cgDhikrCountPresets.check(matchingChip.id)
            }
        } else if (customChip != null) {
            customChip.text = context.getString(
                R.string.waqfa_chip_custom_count_format,
                context.getString(R.string.waqfa_chip_custom),
                dhikrCount
            )
            if (!customChip.isChecked) {
                binding.cgDhikrCountPresets.check(customChip.id)
            }
        } else {
            binding.cgDhikrCountPresets.clearCheck()
        }
    }
}
