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
    private val onRequestEditCount: () -> Unit
) {
    private val context get() = binding.root.context
    private val dhikrCountPresetChips = linkedMapOf<Int, Chip>()
    private val dhikrOptionChips = linkedMapOf<String, Chip>()
    private var isSyncingCustomPhrase = false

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

        binding.tgPauseMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isBindingUi()) return@addOnButtonCheckedListener
            HisnHaptics.toggle(binding.tgPauseMode)
            when (checkedId) {
                R.id.btnPauseModeTimed -> viewModel.setPauseMode(WaqfaPauseMode.TIMED_BREATHING)
                R.id.btnPauseModeDhikr -> viewModel.setPauseMode(WaqfaPauseMode.DHIKR_COUNTER)
            }
        }

        binding.btnDhikrCountMinus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.setDhikrTargetCount(viewModel.uiState.value.config.dhikrTargetCount - 1)
        }

        binding.btnDhikrCountPlus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.setDhikrTargetCount(viewModel.uiState.value.config.dhikrTargetCount + 1)
        }

        binding.cardDhikrCountValue.setOnClickListener {
            HisnHaptics.toggle(it)
            onRequestEditCount()
        }

        binding.etDhikrCustomPhrase.doAfterTextChanged { editable ->
            if (isBindingUi() || isSyncingCustomPhrase) return@doAfterTextChanged
            viewModel.setDhikrCustomPhrase(editable?.toString().orEmpty())
        }
    }

    fun render(state: WaqfaSettingsUiState) {
        val config = state.config

        val showDhikrStats = !state.isRemote && (
            config.pauseMode == WaqfaPauseMode.DHIKR_COUNTER ||
                state.dhikrStats.totalCount > 0
            )
        if (showDhikrStats) {
            binding.tvWaqfaDhikrStats.text = context.getString(
                R.string.waqfa_dhikr_stats_badge,
                state.dhikrStats.todayCount,
                state.dhikrStats.totalCount
            )
            binding.tvWaqfaDhikrStats.visibility = View.VISIBLE
        } else {
            binding.tvWaqfaDhikrStats.visibility = View.GONE
        }

        val isDhikrMode = config.pauseMode == WaqfaPauseMode.DHIKR_COUNTER
        val expectedModeButtonId = if (isDhikrMode) R.id.btnPauseModeDhikr else R.id.btnPauseModeTimed
        if (binding.tgPauseMode.checkedButtonId != expectedModeButtonId) {
            binding.tgPauseMode.check(expectedModeButtonId)
        }
        binding.rowProgressiveDelay.visibility = if (isDhikrMode) View.GONE else View.VISIBLE
        binding.layoutDhikrSettings.visibility = if (isDhikrMode) View.VISIBLE else View.GONE

        val dhikrCount = config.dhikrTargetCount.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        val dhikrCountText = dhikrCount.toString()
        binding.tvDhikrCountValue.text = dhikrCountText
        binding.cardDhikrCountValue.contentDescription = context.getString(
            R.string.waqfa_value_cd_format,
            context.getString(R.string.waqfa_dialog_edit_dhikr_count_title),
            dhikrCountText
        )
        binding.btnDhikrCountMinus.isEnabled = dhikrCount > WaqfaConfig.MIN_DHIKR_TARGET_COUNT
        binding.btnDhikrCountPlus.isEnabled = dhikrCount < WaqfaConfig.MAX_DHIKR_TARGET_COUNT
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
        if (currentPhrase != config.dhikrCustomPhrase) {
            isSyncingCustomPhrase = true
            try {
                binding.etDhikrCustomPhrase.setText(config.dhikrCustomPhrase)
                binding.etDhikrCustomPhrase.setSelection(binding.etDhikrCustomPhrase.text?.length ?: 0)
            } finally {
                isSyncingCustomPhrase = false
            }
        }
    }

    private fun renderCountPresetSelection(dhikrCount: Int) {
        val matchingChip = dhikrCountPresetChips[dhikrCount]
        if (matchingChip != null) {
            if (!matchingChip.isChecked) {
                binding.cgDhikrCountPresets.check(matchingChip.id)
            }
        } else {
            binding.cgDhikrCountPresets.clearCheck()
        }
    }
}
