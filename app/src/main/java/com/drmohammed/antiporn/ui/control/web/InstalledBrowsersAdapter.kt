package com.drmohammed.antiporn.ui.control.web

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.policy.BrowserComplianceTier
import com.drmohammed.antiporn.databinding.ItemInstalledBrowserRowBinding

data class InstalledBrowserItem(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val tier: BrowserComplianceTier,
    val reaction: UnmanagedBrowserReaction
)

class InstalledBrowsersAdapter(
    private val reactionProvider: (packageName: String, fallback: UnmanagedBrowserReaction) -> UnmanagedBrowserReaction,
    private val onReactionSelected: (packageName: String, reaction: UnmanagedBrowserReaction) -> Unit
) : ListAdapter<InstalledBrowserItem, InstalledBrowsersAdapter.BrowserViewHolder>(DIFF_CALLBACK) {

    private val expandedPackages = mutableSetOf<String>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BrowserViewHolder {
        val binding = ItemInstalledBrowserRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return BrowserViewHolder(binding)
    }

    override fun onBindViewHolder(holder: BrowserViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class BrowserViewHolder(
        private val binding: ItemInstalledBrowserRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: InstalledBrowserItem) = with(binding) {
            val ctx = root.context
            tvBrowserLabel.text = item.label
            tvBrowserPackage.isVisible = false
            rgBrowserReaction.setOnCheckedChangeListener(null)
            if (item.icon != null) {
                ivBrowserIcon.setImageDrawable(item.icon)
            } else {
                ivBrowserIcon.setImageResource(R.drawable.ic_shield_dns)
            }

            when (item.tier) {
                BrowserComplianceTier.MANAGED_VERIFIED -> {
                    tvTierBadge.setText(R.string.installed_browser_badge_managed)
                    tvTierBadge.setTextColor(ctx.getColor(R.color.status_green))
                    tvTierBadge.setBackgroundResource(R.drawable.bg_app_badge_green)
                    ivBrowserExpandChevron.isVisible = false
                    rgBrowserReaction.isVisible = false
                    root.setOnClickListener(null)
                    root.isClickable = false
                    root.isFocusable = false
                }
                BrowserComplianceTier.BLACKLISTED_PROXY -> {
                    tvTierBadge.setText(R.string.installed_browser_badge_proxy)
                    tvTierBadge.setTextColor(ctx.getColor(R.color.status_red))
                    tvTierBadge.setBackgroundResource(R.drawable.bg_badge_high_risk)
                    ivBrowserExpandChevron.isVisible = false
                    rgBrowserReaction.isVisible = false
                    root.setOnClickListener(null)
                    root.isClickable = false
                    root.isFocusable = false
                }
                BrowserComplianceTier.UNMANAGED -> {
                    tvTierBadge.setText(R.string.installed_browser_badge_unmanaged)
                    tvTierBadge.setTextColor(ctx.getColor(R.color.status_orange))
                    tvTierBadge.setBackgroundResource(R.drawable.bg_app_badge_amber)
                    val isExpanded = item.packageName in expandedPackages
                    ivBrowserExpandChevron.isVisible = true
                    ivBrowserExpandChevron.rotation = if (isExpanded) 180f else 0f
                    rgBrowserReaction.isVisible = isExpanded
                    root.isClickable = true
                    root.isFocusable = true
                    root.setOnClickListener {
                        val pos = bindingAdapterPosition
                        if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                        if (!expandedPackages.remove(item.packageName)) {
                            expandedPackages.add(item.packageName)
                        }
                        notifyItemChanged(pos)
                    }
                    val currentReaction = reactionProvider(item.packageName, item.reaction)
                    val targetId = when (currentReaction) {
                        UnmanagedBrowserReaction.EXIT_HOME -> R.id.rbReactionExitHome
                        UnmanagedBrowserReaction.BACK_THEN_HOME -> R.id.rbReactionBackThenHome
                        UnmanagedBrowserReaction.SUSPEND_BROWSER -> R.id.rbReactionSuspend
                        UnmanagedBrowserReaction.ALLOW_UNRESTRICTED -> -1
                    }
                    if (targetId != -1) {
                        rgBrowserReaction.check(targetId)
                    } else {
                        rgBrowserReaction.clearCheck()
                    }
                    rgBrowserReaction.setOnCheckedChangeListener { _, checkedId ->
                        val reaction = when (checkedId) {
                            R.id.rbReactionBackThenHome -> UnmanagedBrowserReaction.BACK_THEN_HOME
                            R.id.rbReactionSuspend -> UnmanagedBrowserReaction.SUSPEND_BROWSER
                            R.id.rbReactionExitHome -> UnmanagedBrowserReaction.EXIT_HOME
                            else -> return@setOnCheckedChangeListener
                        }
                        onReactionSelected(item.packageName, reaction)
                    }
                }
            }
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<InstalledBrowserItem>() {
            override fun areItemsTheSame(oldItem: InstalledBrowserItem, newItem: InstalledBrowserItem): Boolean =
                oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(oldItem: InstalledBrowserItem, newItem: InstalledBrowserItem): Boolean =
                oldItem.label == newItem.label &&
                    oldItem.tier == newItem.tier &&
                    oldItem.reaction == newItem.reaction
        }
    }
}
