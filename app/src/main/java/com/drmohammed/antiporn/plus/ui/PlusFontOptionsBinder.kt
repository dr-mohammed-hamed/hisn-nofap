package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityPlusCustomizationBinding
import com.drmohammed.antiporn.databinding.ItemPlusChoiceCardBinding
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.google.android.material.color.MaterialColors

/**
 * Renders the 4 offline Arabic font selector cards inside [PlusCustomizationActivity].
 */
class PlusFontOptionsBinder(
    private val context: Context,
    private val binding: ActivityPlusCustomizationBinding,
    private val onFontSelected: (PlusFontId) -> Unit
) {
    private val layoutInflater: LayoutInflater = LayoutInflater.from(context)
    private var lastRenderedFontId: PlusFontId? = null
    private var lastRenderedSavedFontId: PlusFontId? = null

    fun renderIfChanged(selectedFont: PlusFontId, savedFont: PlusFontId) {
        if (lastRenderedFontId == selectedFont && lastRenderedSavedFontId == savedFont) return
        lastRenderedFontId = selectedFont
        lastRenderedSavedFontId = savedFont

        val container = binding.containerFontOptions.apply { removeAllViews() }
        val dp = context.resources.displayMetrics.density
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val defaultStroke = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val primaryColor = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)

        PlusFontId.entries.forEachIndexed { index, fontId ->
            val cardBinding = ItemPlusChoiceCardBinding.inflate(layoutInflater, container, false)
            val isSelected = fontId == selectedFont
            val isActive = fontId == savedFont
            val typeface = ResourcesCompat.getFont(context, PlusThemeClosetAdapter.fontFamilyRes(fontId))

            cardBinding.cardChoiceRoot.strokeColor = if (isSelected) goldStroke else defaultStroke
            cardBinding.cardChoiceRoot.strokeWidth = ((if (isSelected) 2 else 1) * dp).toInt()
            cardBinding.cardChoiceRoot.setOnClickListener { onFontSelected(fontId) }
            cardBinding.viewChoiceSwatch.isVisible = false
            cardBinding.tvChoiceTitle.setText(fontTitleRes(fontId))
            cardBinding.tvChoiceSubtitle.isVisible = true
            cardBinding.tvChoiceSubtitle.setText(R.string.plus_font_sample)
            if (typeface != null) {
                cardBinding.tvChoiceTitle.typeface = typeface
                cardBinding.tvChoiceSubtitle.typeface = typeface
            }
            cardBinding.tvChoiceBadge.isVisible = isActive
            if (isActive) {
                cardBinding.tvChoiceBadge.setText(R.string.plus_icon_active_badge)
                cardBinding.tvChoiceBadge.setTextColor(primaryColor)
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

    @StringRes
    private fun fontTitleRes(fontId: PlusFontId): Int = when (fontId) {
        PlusFontId.TAJAWAL -> R.string.plus_font_tajawal
        PlusFontId.CAIRO -> R.string.plus_font_cairo
        PlusFontId.IBM_PLEX_ARABIC -> R.string.plus_font_ibm_plex
        PlusFontId.AMIRI -> R.string.plus_font_amiri
    }
}
