package com.drmohammed.antiporn.wordshield.ui

import android.widget.ArrayAdapter
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity.Companion.FreezeDurationPreset

/**
 * ViewBinder for Word Shield's collapsible Reaction Upon Detection card,
 * including live header summary, freeze duration presets, custom minutes input,
 * fortress picker, and high-impact caution callout.
 */
internal class WordShieldReactionViewBinder(
    private val binding: ActivityWordShieldSettingsBinding,
    private val isBindingUi: () -> Boolean,
    private val onToggleExpanded: () -> Unit,
    private val onReactionChanged: (WordShieldReaction) -> Unit,
    private val onFreezeMinutesChanged: (Int) -> Unit,
    private val onFortressSelected: (String) -> Unit,
    private val onValidationStateChanged: () -> Unit,
    private val availableFortressesProvider: () -> List<FortressProfile>
) {
    private val context get() = binding.root.context
    private var lastExpandedState: Boolean? = null
    private var lastFortressIds: List<String> = emptyList()
    var isCustomFreezeSelected: Boolean = false
    private var hasPendingInvalidCustomFreezeDraft: Boolean = false

    fun setup(restoredCustomFreeze: Boolean, restoredCustomFreezeText: String? = null) {
        isCustomFreezeSelected = restoredCustomFreeze
        if (restoredCustomFreeze && restoredCustomFreezeText != null) {
            val parsed = restoredCustomFreezeText.trim().toIntOrNull()
            val isValid = parsed != null && parsed in WordShieldConfig.MIN_FREEZE_MINUTES..WordShieldConfig.MAX_FREEZE_MINUTES
            binding.etFreezeDuration.setText(restoredCustomFreezeText)
            if (!isValid) {
                hasPendingInvalidCustomFreezeDraft = true
                binding.tilFreezeDuration.error = context.getString(R.string.word_shield_freeze_range_error)
            }
        }

        binding.layoutReactionHeader.setOnClickListener {
            HisnHaptics.toggle(it)
            onToggleExpanded()
        }

        binding.rgReaction.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi()) return@setOnCheckedChangeListener
            val reaction = when (checkedId) {
                R.id.rbReactionEraseOnly -> WordShieldReaction.ERASE_ONLY
                R.id.rbReactionExitOnly -> WordShieldReaction.EXIT_ONLY
                R.id.rbReactionApplyFortress -> WordShieldReaction.APPLY_FORTRESS
                else -> WordShieldReaction.EXIT_AND_FREEZE
            }
            onReactionChanged(reaction)
        }

        binding.cgWordShieldFreezePresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi()) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipWsFreeze5m -> FreezeDurationPreset.M5
                R.id.chipWsFreeze15m -> FreezeDurationPreset.M15
                R.id.chipWsFreeze30m -> FreezeDurationPreset.M30
                R.id.chipWsFreeze1h -> FreezeDurationPreset.H1
                R.id.chipWsFreezeCustom -> FreezeDurationPreset.CUSTOM
                else -> return@setOnCheckedStateChangeListener
            }
            if (preset == FreezeDurationPreset.CUSTOM) {
                isCustomFreezeSelected = true
                binding.tilFreezeDuration.isVisible = true
            } else {
                isCustomFreezeSelected = false
                hasPendingInvalidCustomFreezeDraft = false
                binding.etFreezeDuration.clearFocus()
                binding.tilFreezeDuration.isVisible = false
                binding.tilFreezeDuration.error = null
                preset.minutes?.let {
                    binding.etFreezeDuration.setText(it.toString())
                    onFreezeMinutesChanged(it)
                }
                onValidationStateChanged()
            }
        }

        binding.etFreezeDuration.doAfterTextChanged { text ->
            if (isBindingUi()) return@doAfterTextChanged
            val parsed = text?.toString()?.trim()?.toIntOrNull()
            if (parsed != null && parsed in WordShieldConfig.MIN_FREEZE_MINUTES..WordShieldConfig.MAX_FREEZE_MINUTES) {
                hasPendingInvalidCustomFreezeDraft = false
                binding.tilFreezeDuration.error = null
                onFreezeMinutesChanged(parsed)
            } else {
                hasPendingInvalidCustomFreezeDraft = true
                binding.tilFreezeDuration.error = context.getString(R.string.word_shield_freeze_range_error)
            }
            onValidationStateChanged()
        }

        binding.actvTargetFortress.setOnItemClickListener { _, _, position, _ ->
            if (isBindingUi()) return@setOnItemClickListener
            val selected = availableFortressesProvider().getOrNull(position) ?: return@setOnItemClickListener
            onFortressSelected(selected.id)
        }
    }

    fun render(state: WordShieldSettingsUiState) {
        val config = state.config
        val fortresses = state.availableFortresses

        val animate = lastExpandedState != null && lastExpandedState != state.isReactionExpanded
        if (lastExpandedState != state.isReactionExpanded) {
            lastExpandedState = state.isReactionExpanded
            applyExpanded(state.isReactionExpanded, animate)
        }

        val selectedProfile = fortresses.firstOrNull { it.id == config.targetFortressId }
            ?: fortresses.firstOrNull()
        val selectedLabel = selectedProfile?.let(::resolveFortressLabel).orEmpty()
        binding.tvReactionSummary.text = formatReactionSummary(config, selectedLabel)

        val targetRadioId = when (config.reaction) {
            WordShieldReaction.ERASE_ONLY -> R.id.rbReactionEraseOnly
            WordShieldReaction.EXIT_ONLY -> R.id.rbReactionExitOnly
            WordShieldReaction.EXIT_AND_FREEZE -> R.id.rbReactionExitAndFreeze
            WordShieldReaction.APPLY_FORTRESS -> R.id.rbReactionApplyFortress
        }
        if (binding.rgReaction.checkedRadioButtonId != targetRadioId) {
            binding.rgReaction.check(targetRadioId)
        }

        val showFreeze = config.reaction == WordShieldReaction.EXIT_AND_FREEZE
        binding.layoutFreezeDuration.isVisible = showFreeze
        val preset = WordShieldSettingsActivity.resolveFreezeDurationPreset(config.freezeDurationMinutes)
        val effectiveCustom = isCustomFreezeSelected || preset == FreezeDurationPreset.CUSTOM
        val targetChipId = when {
            effectiveCustom -> R.id.chipWsFreezeCustom
            preset == FreezeDurationPreset.M5 -> R.id.chipWsFreeze5m
            preset == FreezeDurationPreset.M15 -> R.id.chipWsFreeze15m
            preset == FreezeDurationPreset.M30 -> R.id.chipWsFreeze30m
            preset == FreezeDurationPreset.H1 -> R.id.chipWsFreeze1h
            else -> R.id.chipWsFreezeCustom
        }
        if (binding.cgWordShieldFreezePresets.checkedChipId != targetChipId) {
            binding.cgWordShieldFreezePresets.check(targetChipId)
        }
        binding.tilFreezeDuration.isVisible = showFreeze && effectiveCustom
        val desiredMinutes = config.freezeDurationMinutes.toString()
        if (!showFreeze || !effectiveCustom) {
            hasPendingInvalidCustomFreezeDraft = false
            binding.tilFreezeDuration.error = null
        }
        if (!hasPendingInvalidCustomFreezeDraft &&
            binding.etFreezeDuration.text?.toString() != desiredMinutes &&
            !binding.etFreezeDuration.hasFocus()
        ) {
            binding.etFreezeDuration.setText(desiredMinutes)
            binding.tilFreezeDuration.error = null
        }

        binding.layoutFortressPicker.isVisible = config.reaction == WordShieldReaction.APPLY_FORTRESS
        binding.tvReactionCaution.isVisible = WordShieldSettingsActivity.shouldShowHighImpactCaution(
            config.reaction,
            config.freezeDurationMinutes
        )

        val fortressIds = fortresses.map { it.id }
        if (fortressIds != lastFortressIds) {
            lastFortressIds = fortressIds
            val labels = fortresses.map(::resolveFortressLabel)
            val adapter = ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, labels)
            binding.actvTargetFortress.setAdapter(adapter)
        }
        if (binding.actvTargetFortress.text?.toString() != selectedLabel) {
            binding.actvTargetFortress.setText(selectedLabel, false)
        }
    }

    fun validateCustomFreezeDuration(config: WordShieldConfig): Boolean {
        val isCustomActive = isCustomFreezeSelected ||
            WordShieldSettingsActivity.resolveFreezeDurationPreset(config.freezeDurationMinutes) == FreezeDurationPreset.CUSTOM
        if (config.reaction == WordShieldReaction.EXIT_AND_FREEZE && isCustomActive) {
            val rawMinutes = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
            if (rawMinutes == null ||
                rawMinutes !in WordShieldConfig.MIN_FREEZE_MINUTES..WordShieldConfig.MAX_FREEZE_MINUTES
            ) {
                binding.tilFreezeDuration.error = context.getString(R.string.word_shield_freeze_range_error)
                return false
            }
            binding.tilFreezeDuration.error = null
            onFreezeMinutesChanged(rawMinutes)
        }
        return true
    }

    fun currentCustomFreezeTextOrNull(): String? =
        if (isCustomFreezeSelected && hasPendingInvalidCustomFreezeDraft) {
            binding.etFreezeDuration.text?.toString()
        } else {
            null
        }

    fun hasValidationError(): Boolean =
        binding.tilFreezeDuration.isVisible && binding.tilFreezeDuration.error != null

    private fun formatReactionSummary(config: WordShieldConfig, fortressLabel: String): String =
        when (config.reaction) {
            WordShieldReaction.ERASE_ONLY -> context.getString(R.string.word_shield_reaction_summary_erase)
            WordShieldReaction.EXIT_ONLY -> context.getString(R.string.word_shield_reaction_summary_exit)
            WordShieldReaction.EXIT_AND_FREEZE -> context.getString(
                R.string.word_shield_reaction_summary_freeze,
                config.freezeDurationMinutes
            )
            WordShieldReaction.APPLY_FORTRESS -> context.getString(
                R.string.word_shield_reaction_summary_fortress,
                fortressLabel
            )
        }

    private fun resolveFortressLabel(profile: FortressProfile): String =
        if (profile.isEmergency || profile.id == FortressProfile.EMERGENCY_FORTRESS_ID) {
            context.getString(R.string.word_shield_fortress_emergency_label)
        } else {
            profile.name.ifBlank { profile.id }
        }

    private fun applyExpanded(expanded: Boolean, animate: Boolean) {
        binding.layoutReactionCollapsibleBody.isVisible = expanded
        val targetRotation = if (expanded) 180f else 0f
        binding.ivReactionExpandChevron.animate().cancel()
        if (animate) {
            binding.ivReactionExpandChevron.animate().rotation(targetRotation).setDuration(180L).start()
        } else {
            binding.ivReactionExpandChevron.rotation = targetRotation
        }
        val stateRes = if (expanded) R.string.waqfa_section_expanded_state else R.string.waqfa_section_collapsed_state
        ViewCompat.setStateDescription(binding.layoutReactionHeader, context.getString(stateRes))
        ViewCompat.replaceAccessibilityAction(
            binding.layoutReactionHeader,
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            context.getString(R.string.word_shield_reaction_expand_cd),
            null
        )
    }

    fun cancelAnimations() {
        binding.ivReactionExpandChevron.animate().cancel()
    }
}
