package com.drmohammed.antiporn.plus.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemPlusComparisonRowBinding
import com.google.android.material.color.MaterialColors

sealed interface PlusComparisonItem {
    data class Header(@StringRes val titleRes: Int) : PlusComparisonItem
    data class Feature(
        @StringRes val labelRes: Int,
        val availableInFree: Boolean,
        val availableInPlus: Boolean = true,
        val highlightGold: Boolean = false
    ) : PlusComparisonItem
}

class PlusComparisonAdapter(
    private val items: List<PlusComparisonItem>
) : RecyclerView.Adapter<PlusComparisonAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemPlusComparisonRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val isLast = position == items.lastIndex
        holder.bind(items[position], isLast)
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(
        private val binding: ItemPlusComparisonRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: PlusComparisonItem, isLast: Boolean) {
            when (item) {
                is PlusComparisonItem.Header -> {
                    binding.tvCmpHeader.visibility = View.VISIBLE
                    binding.tvCmpHeader.setText(item.titleRes)
                    binding.layoutCmpRow.visibility = View.GONE
                    binding.dividerCmp.visibility = View.GONE
                }
                is PlusComparisonItem.Feature -> {
                    binding.tvCmpHeader.visibility = View.GONE
                    binding.layoutCmpRow.visibility = View.VISIBLE
                    binding.tvCmpLabel.setText(item.labelRes)
                    val labelColorAttr = if (item.highlightGold) {
                        R.attr.colorPlusGold
                    } else {
                        com.google.android.material.R.attr.colorOnSurface
                    }
                    binding.tvCmpLabel.setTextColor(MaterialColors.getColor(binding.root, labelColorAttr))
                    binding.tvCmpFreeMark.text = if (item.availableInFree) "✓" else "—"
                    val freeColorAttr = if (item.availableInFree) {
                        R.attr.colorSuccess
                    } else {
                        com.google.android.material.R.attr.colorOutline
                    }
                    binding.tvCmpFreeMark.setTextColor(MaterialColors.getColor(binding.root, freeColorAttr))
                    binding.tvCmpPlusMark.text = if (item.availableInPlus) "✓" else "—"
                    binding.dividerCmp.visibility = if (isLast) View.GONE else View.VISIBLE
                }
            }
        }
    }

    companion object {
        fun buildDefaultItems(): List<PlusComparisonItem> = listOf(
            PlusComparisonItem.Header(R.string.plus_cmp_group_free),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_shields, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_ai, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_web, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_curfew, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_fortresses, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_waqfa, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_words_pages, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_apps_incognito, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_accountability, availableInFree = true),
            PlusComparisonItem.Feature(R.string.plus_cmp_free_assistant, availableInFree = true),

            PlusComparisonItem.Header(R.string.plus_cmp_group_plus),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_themes, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_icons, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_fonts, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_home_lock, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_waqfa_themes, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_widgets, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_assistant, availableInFree = false),
            PlusComparisonItem.Feature(R.string.plus_cmp_plus_badge, availableInFree = false),
            PlusComparisonItem.Feature(
                labelRes = R.string.plus_cmp_plus_support_dev,
                availableInFree = false,
                highlightGold = true
            )
        )
    }
}
