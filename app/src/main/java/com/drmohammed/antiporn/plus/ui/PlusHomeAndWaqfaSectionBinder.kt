package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.databinding.ItemPlusChoiceCardBinding
import com.drmohammed.antiporn.plus.domain.PlusHomeAndWaqfaResolver
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateActivity
import com.google.android.material.color.MaterialColors

/**
 * Modular XML/ViewBinding binder for the Home & Hero Customization section
 * and the Waqfa 5 Calm Visual Themes section (strictly no audio) inside [PlusCustomizationActivity].
 */
class PlusHomeAndWaqfaSectionBinder(
    private val context: Context,
    private val binding: ActivityPlusCustomizationBinding,
    private val onHeroStyleSelected: (PlusHeroStyleId) -> Unit,
    private val onSaveHomeHero: (heroStyle: PlusHeroStyleId, pledgeText: String) -> Unit,
    private val onResetHomeHero: () -> Unit,
    private val onWaqfaStyleSelected: (PlusWaqfaStyleId) -> Unit,
    private val onSaveWaqfaStyle: (PlusWaqfaStyleId) -> Unit,
    private val onHeroPledgeChanged: (String) -> Unit = {},
    isRestoredInstance: Boolean = false
) {

    private val layoutInflater: LayoutInflater = LayoutInflater.from(context)
    private var hasHydratedPledge = isRestoredInstance
    private var lastRenderedHeroStyle: PlusHeroStyleId? = null
    private var lastRenderedSavedHeroStyle: PlusHeroStyleId? = null
    private var lastRenderedWaqfaStyle: PlusWaqfaStyleId? = null
    private var lastRenderedSavedWaqfaStyle: PlusWaqfaStyleId? = null
    private var currentSelectedHero: PlusHeroStyleId = PlusHeroStyleId.CLASSIC
    private var currentSelectedWaqfa: PlusWaqfaStyleId = PlusWaqfaStyleId.CLASSIC
    private var lastIsPlusActive = false

    fun bindListeners() {
        binding.chipHeroPresetAyah.setOnClickListener {
            binding.etHeroCustomPledge.setText(context.getString(R.string.plus_hero_preset_ayah))
        }
        binding.chipHeroPresetDua.setOnClickListener {
            binding.etHeroCustomPledge.setText(context.getString(R.string.plus_hero_preset_dua))
        }
        binding.chipHeroPresetMotto.setOnClickListener {
            binding.etHeroCustomPledge.setText(context.getString(R.string.plus_hero_preset_motto))
        }
        binding.etHeroCustomPledge.doAfterTextChanged { text ->
            onHeroPledgeChanged(text?.toString().orEmpty())
        }

        binding.btnSaveHomeHero.setOnClickListener {
            onSaveHomeHero(
                currentSelectedHero,
                binding.etHeroCustomPledge.text?.toString().orEmpty()
            )
        }
        binding.btnResetHomeHero.setOnClickListener {
            if (lastIsPlusActive) {
                binding.etHeroCustomPledge.setText("")
                hasHydratedPledge = true
            }
            onResetHomeHero()
        }

        binding.btnPreviewWaqfaGate.setOnClickListener {
            val intent = Intent(context, WaqfaGateActivity::class.java).apply {
                putExtra(WaqfaGateActivity.EXTRA_PREVIEW_MODE, true)
                putExtra(WaqfaGateActivity.EXTRA_PREVIEW_WAQFA_STYLE, currentSelectedWaqfa.wireName)
            }
            context.startActivity(intent)
        }
        binding.btnSaveWaqfaTheme.setOnClickListener {
            onSaveWaqfaStyle(currentSelectedWaqfa)
        }
    }

    fun render(state: PlusCustomizationUiState) {
        lastIsPlusActive = state.isPlusActive
        currentSelectedHero = state.selectedHeroStyleId
        currentSelectedWaqfa = state.selectedWaqfaStyleId

        if (!hasHydratedPledge) {
            hasHydratedPledge = true
            binding.etHeroCustomPledge.setText(state.savedPrefs.heroCustomPledge.orEmpty())
        }

        if (lastRenderedHeroStyle != state.selectedHeroStyleId ||
            lastRenderedSavedHeroStyle != state.savedPrefs.heroStyleId
        ) {
            lastRenderedHeroStyle = state.selectedHeroStyleId
            lastRenderedSavedHeroStyle = state.savedPrefs.heroStyleId
            renderHeroChoices(state.selectedHeroStyleId, state.savedPrefs.heroStyleId)
        }

        if (lastRenderedWaqfaStyle != state.selectedWaqfaStyleId ||
            lastRenderedSavedWaqfaStyle != state.savedPrefs.waqfaStyleId
        ) {
            lastRenderedWaqfaStyle = state.selectedWaqfaStyleId
            lastRenderedSavedWaqfaStyle = state.savedPrefs.waqfaStyleId
            renderWaqfaChoices(state.selectedWaqfaStyleId, state.savedPrefs.waqfaStyleId)
        }

        updateActionButtons(state.isPlusActive, state.selectedWaqfaStyleId, state.savedPrefs.waqfaStyleId)
    }

    private fun updateActionButtons(
        isPlusActive: Boolean,
        selectedWaqfa: PlusWaqfaStyleId,
        savedWaqfa: PlusWaqfaStyleId
    ) {
        val goldColor = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val onPrimary = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnPrimary)

        if (isPlusActive) {
            binding.btnSaveHomeHero.setText(R.string.plus_hero_save_btn)
            binding.btnSaveHomeHero.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnSaveHomeHero.setTextColor(onPrimary)

            binding.btnSaveWaqfaTheme.setText(R.string.plus_waqfa_save_btn)
            binding.btnSaveWaqfaTheme.isEnabled = selectedWaqfa != savedWaqfa
            binding.btnSaveWaqfaTheme.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnSaveWaqfaTheme.setTextColor(onPrimary)
        } else {
            binding.btnSaveHomeHero.setText(R.string.plus_studio_upgrade_to_apply)
            binding.btnSaveHomeHero.backgroundTintList = ColorStateList.valueOf(goldColor)
            binding.btnSaveHomeHero.setTextColor(onPrimary)

            binding.btnSaveWaqfaTheme.setText(R.string.plus_studio_upgrade_to_apply)
            binding.btnSaveWaqfaTheme.isEnabled = true
            binding.btnSaveWaqfaTheme.backgroundTintList = ColorStateList.valueOf(goldColor)
            binding.btnSaveWaqfaTheme.setTextColor(onPrimary)
        }
    }

    private fun renderHeroChoices(selected: PlusHeroStyleId, saved: PlusHeroStyleId) {
        val container = binding.containerHeroStyles
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        val heroSurface = MaterialColors.getColor(binding.root, R.attr.colorHeroSurface)
        val heroAccent = MaterialColors.getColor(binding.root, R.attr.colorHeroAccent)
        val surfaceColor = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)

        PlusHeroStyleId.entries.forEachIndexed { index, styleId ->
            val cardBinding = ItemPlusChoiceCardBinding.inflate(layoutInflater, container, false)
            val isSelected = styleId == selected
            val isActive = styleId == saved
            cardBinding.cardChoiceRoot.strokeColor = if (isSelected) goldStroke else defaultStroke
            cardBinding.cardChoiceRoot.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            cardBinding.cardChoiceRoot.setOnClickListener { onHeroStyleSelected(styleId) }
            cardBinding.tvChoiceTitle.setText(heroTitleRes(styleId))
            cardBinding.tvChoiceSubtitle.setText(heroDescRes(styleId))
            cardBinding.tvChoiceBadge.isVisible = isActive
            if (isActive) {
                cardBinding.tvChoiceBadge.setText(R.string.plus_icon_active_badge)
                cardBinding.tvChoiceBadge.setTextColor(primaryColor)
            }
            val swatchFill = when (styleId) {
                PlusHeroStyleId.CLASSIC -> surfaceColor
                PlusHeroStyleId.GEOMETRIC -> heroSurface
                PlusHeroStyleId.MINIMAL -> primaryColor
            }
            val swatchStroke = if (styleId == PlusHeroStyleId.GEOMETRIC) heroAccent else defaultStroke
            cardBinding.viewChoiceSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatchFill)
                setStroke((2 * dp).toInt(), swatchStroke)
            }
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) topMargin = (8 * dp).toInt()
            }
            container.addView(cardBinding.root, params)
        }
    }

    private fun renderWaqfaChoices(selected: PlusWaqfaStyleId, saved: PlusWaqfaStyleId) {
        val container = binding.containerWaqfaStyles
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)

        PlusWaqfaStyleId.entries.forEachIndexed { index, styleId ->
            val cardBinding = ItemPlusChoiceCardBinding.inflate(layoutInflater, container, false)
            val isSelected = styleId == selected
            val isActive = styleId == saved
            cardBinding.cardChoiceRoot.strokeColor = if (isSelected) goldStroke else defaultStroke
            cardBinding.cardChoiceRoot.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            cardBinding.cardChoiceRoot.setOnClickListener { onWaqfaStyleSelected(styleId) }
            cardBinding.tvChoiceTitle.setText(waqfaTitleRes(styleId))
            cardBinding.tvChoiceSubtitle.setText(waqfaDescRes(styleId))
            cardBinding.tvChoiceBadge.isVisible = isActive
            if (isActive) {
                cardBinding.tvChoiceBadge.setText(R.string.plus_icon_active_badge)
                cardBinding.tvChoiceBadge.setTextColor(primaryColor)
            }
            val themed = wrappedWaqfaContext(styleId)
            val swatchFill = MaterialColors.getColor(
                themed,
                com.google.android.material.R.attr.colorSurface,
                0
            )
            val swatchStroke = MaterialColors.getColor(
                themed,
                androidx.appcompat.R.attr.colorPrimary,
                defaultStroke
            )
            cardBinding.viewChoiceSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatchFill)
                setStroke((2.5f * dp).toInt(), swatchStroke)
            }
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) topMargin = (8 * dp).toInt()
            }
            container.addView(cardBinding.root, params)
        }
    }

    private fun wrappedWaqfaContext(styleId: PlusWaqfaStyleId): Context {
        val overlayRes = PlusHomeAndWaqfaResolver.waqfaOverlayResForStyle(styleId)
        return if (overlayRes != null) {
            ContextThemeWrapper(context, R.style.Theme_Antiporn).apply {
                theme.applyStyle(overlayRes, true)
            }
        } else {
            context
        }
    }

    @StringRes
    private fun heroTitleRes(styleId: PlusHeroStyleId): Int = when (styleId) {
        PlusHeroStyleId.CLASSIC -> R.string.plus_hero_style_classic
        PlusHeroStyleId.GEOMETRIC -> R.string.plus_hero_style_geometric
        PlusHeroStyleId.MINIMAL -> R.string.plus_hero_style_minimal
    }

    @StringRes
    private fun heroDescRes(styleId: PlusHeroStyleId): Int = when (styleId) {
        PlusHeroStyleId.CLASSIC -> R.string.plus_hero_style_classic_desc
        PlusHeroStyleId.GEOMETRIC -> R.string.plus_hero_style_geometric_desc
        PlusHeroStyleId.MINIMAL -> R.string.plus_hero_style_minimal_desc
    }

    @StringRes
    private fun waqfaTitleRes(styleId: PlusWaqfaStyleId): Int = when (styleId) {
        PlusWaqfaStyleId.CLASSIC -> R.string.plus_waqfa_style_classic
        PlusWaqfaStyleId.DAWN_CALM -> R.string.plus_waqfa_style_dawn_calm
        PlusWaqfaStyleId.NIGHT_SERENITY -> R.string.plus_waqfa_style_night_serenity
        PlusWaqfaStyleId.WARM_PAPER -> R.string.plus_waqfa_style_warm_paper
        PlusWaqfaStyleId.PURE_MINIMAL -> R.string.plus_waqfa_style_pure_minimal
    }

    @StringRes
    private fun waqfaDescRes(styleId: PlusWaqfaStyleId): Int = when (styleId) {
        PlusWaqfaStyleId.CLASSIC -> R.string.plus_waqfa_style_classic_desc
        PlusWaqfaStyleId.DAWN_CALM -> R.string.plus_waqfa_style_dawn_calm_desc
        PlusWaqfaStyleId.NIGHT_SERENITY -> R.string.plus_waqfa_style_night_serenity_desc
        PlusWaqfaStyleId.WARM_PAPER -> R.string.plus_waqfa_style_warm_paper_desc
        PlusWaqfaStyleId.PURE_MINIMAL -> R.string.plus_waqfa_style_pure_minimal_desc
    }
}
