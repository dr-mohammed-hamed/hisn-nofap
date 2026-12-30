package com.drmohammed.antiporn.plus.ui

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.IncludePlusStealthPreviewBinding
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Interactive binder for the honest Stealth preview card at the top of [HisnPlusActivity].
 * Lets users tap any decoy launcher icon to preview its disguised home-screen name.
 */
class PlusStealthPreviewBinder(
    private val binding: IncludePlusStealthPreviewBinding,
    private val onPreviewThemesClick: () -> Unit
) {
    private data class DecoyTile(
        val card: MaterialCardView,
        val labelRes: Int
    )

    private val tiles: List<DecoyTile> = listOf(
        DecoyTile(binding.tileDecoyCalc, R.string.plus_icon_stealth_calc_label),
        DecoyTile(binding.tileDecoyNotes, R.string.plus_icon_stealth_notes_label),
        DecoyTile(binding.tileDecoyWeather, R.string.plus_icon_stealth_weather_label),
        DecoyTile(binding.tileDecoyUtility, R.string.plus_icon_stealth_utility_label)
    )

    fun setup() {
        tiles.forEachIndexed { index, tile ->
            tile.card.setOnClickListener { selectIndex(index) }
        }
        binding.btnPreviewThemesLink.setOnClickListener { onPreviewThemesClick() }
        selectIndex(0)
    }

    private fun selectIndex(selectedIndex: Int) {
        val ctx = binding.root.context
        val goldStroke = MaterialColors.getColor(binding.root, R.attr.colorPlusGold)
        val outlineStroke = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant
        )
        val dp = ctx.resources.displayMetrics.density

        tiles.forEachIndexed { idx, tile ->
            val selected = idx == selectedIndex
            tile.card.strokeColor = if (selected) goldStroke else outlineStroke
            tile.card.strokeWidth = ((if (selected) 2f else 1f) * dp).toInt()
            if (selected) {
                binding.tvDecoyPreviewName.setText(tile.labelRes)
            }
        }
    }
}
