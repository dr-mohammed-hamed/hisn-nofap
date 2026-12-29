package com.drmohammed.antiporn.ui.settings

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemSettingsEmptySearchBinding
import com.drmohammed.antiporn.databinding.ItemSettingsFooterBinding
import com.drmohammed.antiporn.databinding.ItemSettingsGroupCardBinding
import com.drmohammed.antiporn.databinding.ItemSettingsIdentityCardBinding
import com.drmohammed.antiporn.databinding.ItemSettingsRowBinding
import com.drmohammed.antiporn.databinding.ItemSettingsSupportCardBinding
import com.google.android.material.color.MaterialColors

/**
 * Grouped-card ListAdapter for the Central Settings Hub.
 */
class SettingsHubAdapter(
    private val onEditDeviceName: () -> Unit,
    private val onLinkGoogle: () -> Unit,
    private val onRowClick: (SettingsRowAction) -> Unit,
    private val onRowInlineAction: (SettingsRowAction) -> Unit = {},
    private val onSupportClick: () -> Unit,
    private val onFooterClick: (String) -> Unit
) : ListAdapter<SettingsHubItem, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    private var lastClickAtMs = 0L

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is SettingsHubItem.IdentityCard -> VIEW_TYPE_IDENTITY
        is SettingsHubItem.GroupCard -> VIEW_TYPE_GROUP
        is SettingsHubItem.SupportBanner -> VIEW_TYPE_SUPPORT
        is SettingsHubItem.Footer -> VIEW_TYPE_FOOTER
        is SettingsHubItem.EmptySearch -> VIEW_TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_IDENTITY -> IdentityViewHolder(
                ItemSettingsIdentityCardBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_GROUP -> GroupViewHolder(
                ItemSettingsGroupCardBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_SUPPORT -> SupportViewHolder(
                ItemSettingsSupportCardBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_FOOTER -> FooterViewHolder(
                ItemSettingsFooterBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_EMPTY -> EmptyViewHolder(
                ItemSettingsEmptySearchBinding.inflate(inflater, parent, false)
            )
            else -> throw IllegalArgumentException("Unsupported viewType: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is SettingsHubItem.IdentityCard -> (holder as IdentityViewHolder).bind(item)
            is SettingsHubItem.GroupCard -> (holder as GroupViewHolder).bind(item)
            is SettingsHubItem.SupportBanner -> (holder as SupportViewHolder).bind(item)
            is SettingsHubItem.Footer -> (holder as FooterViewHolder).bind(item)
            is SettingsHubItem.EmptySearch -> Unit
        }
    }

    private inline fun runDebounced(crossinline block: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickAtMs < CLICK_DEBOUNCE_MS) return
        lastClickAtMs = now
        block()
    }

    private inner class IdentityViewHolder(
        private val binding: ItemSettingsIdentityCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SettingsHubItem.IdentityCard) {
            val ctx = binding.root.context
            binding.tvIdentityName.text = item.displayName
            binding.tvIdentityAccount.text = item.accountSubtitle
            val accountColor = if (item.isGoogleLinked) {
                ContextCompat.getColor(ctx, R.color.status_green)
            } else {
                MaterialColors.getColor(
                    binding.root,
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                )
            }
            binding.tvIdentityAccount.setTextColor(accountColor)
            binding.btnIdentityLinkGoogle.visibility = if (item.isGoogleLinked) View.GONE else View.VISIBLE

            binding.layoutIdentityHeader.setOnClickListener { runDebounced(onEditDeviceName) }
            binding.btnIdentityLinkGoogle.setOnClickListener { runDebounced(onLinkGoogle) }
        }
    }

    private inner class GroupViewHolder(
        private val binding: ItemSettingsGroupCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SettingsHubItem.GroupCard) {
            binding.tvSectionHeader.text = item.sectionTitle
            val container = binding.containerGroupRows
            val inflater = LayoutInflater.from(container.context)

            item.rows.forEachIndexed { index, row ->
                val existing = container.getChildAt(index)
                val rowBinding = if (existing != null) {
                    ItemSettingsRowBinding.bind(existing)
                } else {
                    ItemSettingsRowBinding.inflate(inflater, container, false).also {
                        container.addView(it.root)
                    }
                }
                bindRow(rowBinding, row)
            }
            while (container.childCount > item.rows.size) {
                container.removeViewAt(container.childCount - 1)
            }
        }

        private fun bindRow(rowBinding: ItemSettingsRowBinding, row: SettingsRowModel) {
            val ctx = rowBinding.root.context
            rowBinding.ivRowIcon.setImageResource(row.iconRes)
            rowBinding.tvRowTitle.text = row.title
            rowBinding.tvRowSubtitle.text = row.subtitle

            if (!row.badgeText.isNullOrBlank() && row.badgeTone != SettingsBadgeTone.NONE) {
                rowBinding.tvRowBadge.visibility = View.VISIBLE
                rowBinding.tvRowBadge.text = row.badgeText
                when (row.badgeTone) {
                    SettingsBadgeTone.SUCCESS -> {
                        rowBinding.tvRowBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
                        rowBinding.tvRowBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                    }
                    SettingsBadgeTone.WARNING -> {
                        rowBinding.tvRowBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                        rowBinding.tvRowBadge.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
                    }
                    SettingsBadgeTone.PRIMARY -> {
                        rowBinding.tvRowBadge.setBackgroundResource(R.drawable.bg_app_badge_primary)
                        rowBinding.tvRowBadge.setTextColor(
                            MaterialColors.getColor(rowBinding.root, androidx.appcompat.R.attr.colorPrimary)
                        )
                    }
                    SettingsBadgeTone.PLUS_GOLD -> {
                        rowBinding.tvRowBadge.setBackgroundResource(R.drawable.bg_plus_gold_badge)
                        rowBinding.tvRowBadge.setTextColor(
                            MaterialColors.getColor(rowBinding.root, R.attr.colorOnPlusGoldContainer)
                        )
                    }
                    SettingsBadgeTone.NONE -> Unit
                }
            } else {
                rowBinding.tvRowBadge.visibility = View.GONE
            }

            val inlineAction = row.inlineAction
            if (inlineAction != null) {
                rowBinding.btnRowInlineAction.visibility = View.VISIBLE
                rowBinding.btnRowInlineAction.text = inlineAction.label
                rowBinding.btnRowInlineAction.isEnabled = inlineAction.enabled
                val bgAttr = if (inlineAction.emphasized) {
                    androidx.appcompat.R.attr.colorPrimary
                } else {
                    com.google.android.material.R.attr.colorSecondaryContainer
                }
                val fgAttr = if (inlineAction.emphasized) {
                    com.google.android.material.R.attr.colorOnPrimary
                } else {
                    com.google.android.material.R.attr.colorOnSecondaryContainer
                }
                rowBinding.btnRowInlineAction.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(MaterialColors.getColor(rowBinding.root, bgAttr))
                rowBinding.btnRowInlineAction.setTextColor(MaterialColors.getColor(rowBinding.root, fgAttr))
                rowBinding.btnRowInlineAction.alpha = if (inlineAction.enabled) 1f else 0.55f
                rowBinding.btnRowInlineAction.setOnClickListener {
                    runDebounced { onRowInlineAction(row.action) }
                }
                rowBinding.ivRowChevron.visibility = View.GONE
            } else {
                rowBinding.btnRowInlineAction.visibility = View.GONE
                rowBinding.btnRowInlineAction.setOnClickListener(null)
                rowBinding.ivRowChevron.visibility = View.VISIBLE
            }

            rowBinding.root.setOnClickListener {
                runDebounced { onRowClick(row.action) }
            }
        }
    }

    private inner class SupportViewHolder(
        private val binding: ItemSettingsSupportCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SettingsHubItem.SupportBanner) {
            val root = binding.root
            binding.tvSupportTitle.text = item.title
            binding.tvSupportSubtitle.text = item.subtitle

            val badge = item.badgeText?.takeIf { it.isNotBlank() }
            binding.tvSupportBadge.visibility = if (badge != null) View.VISIBLE else View.GONE
            if (badge != null) binding.tvSupportBadge.text = badge

            val cta = item.ctaText?.takeIf { it.isNotBlank() }
            binding.tvSupportCta.visibility = if (cta != null) View.VISIBLE else View.GONE
            if (cta != null) binding.tvSupportCta.text = cta

            val dp = root.resources.displayMetrics.density
            if (item.isPlusActive && !item.isPartner) {
                binding.cardPlusSupport.setCardBackgroundColor(
                    MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainer)
                )
                binding.cardPlusSupport.strokeColor = MaterialColors.getColor(root, R.attr.colorPlusGold)
                binding.cardPlusSupport.strokeWidth = (1 * dp).toInt()
                val onSurface = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface)
                val onVariant = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                binding.tvSupportTitle.setTextColor(onSurface)
                binding.tvSupportSubtitle.setTextColor(onVariant)
            } else {
                binding.cardPlusSupport.setCardBackgroundColor(
                    MaterialColors.getColor(root, R.attr.colorPlusGoldContainer)
                )
                binding.cardPlusSupport.strokeColor = MaterialColors.getColor(root, R.attr.colorPlusGold)
                binding.cardPlusSupport.strokeWidth = (1.5f * dp).toInt()
                val onGold = MaterialColors.getColor(root, R.attr.colorOnPlusGoldContainer)
                binding.tvSupportTitle.setTextColor(onGold)
                binding.tvSupportSubtitle.setTextColor(onGold)
            }

            binding.cardPlusSupport.setOnClickListener { runDebounced(onSupportClick) }
        }
    }

    private inner class FooterViewHolder(
        private val binding: ItemSettingsFooterBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SettingsHubItem.Footer) {
            binding.tvSettingsFooter.text = item.versionLabel
            binding.tvSettingsFooter.setOnClickListener {
                runDebounced { onFooterClick(item.copyPayload) }
            }
        }
    }

    private class EmptyViewHolder(binding: ItemSettingsEmptySearchBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val VIEW_TYPE_IDENTITY = 0
        private const val VIEW_TYPE_GROUP = 1
        private const val VIEW_TYPE_SUPPORT = 2
        private const val VIEW_TYPE_FOOTER = 3
        private const val VIEW_TYPE_EMPTY = 4
        private const val CLICK_DEBOUNCE_MS = 500L

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<SettingsHubItem>() {
            override fun areItemsTheSame(oldItem: SettingsHubItem, newItem: SettingsHubItem): Boolean {
                return oldItem.stableId == newItem.stableId
            }

            override fun areContentsTheSame(oldItem: SettingsHubItem, newItem: SettingsHubItem): Boolean {
                return oldItem == newItem
            }
        }
    }
}
