package com.drmohammed.antiporn.ui.control.web

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemFilteredUrlBinding
import com.drmohammed.antiporn.databinding.ItemWebsiteGroupHeaderBinding
import com.drmohammed.antiporn.databinding.ItemWebsiteGroupMemberBinding
import com.google.android.material.color.MaterialColors

/**
 * Multi-view-type RecyclerView adapter for collapsible website groups and standalone rules.
 */
class WebsiteRulesAdapter(
    private val onToggleGroup: (groupId: String) -> Unit,
    private val onDeleteGroup: (WebsiteListRow.GroupHeader) -> Unit,
    private val onDeleteDomain: (domain: String, isAllowed: Boolean, groupId: String?) -> Unit
) : ListAdapter<WebsiteListRow, RecyclerView.ViewHolder>(DiffCallback) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is WebsiteListRow.GroupHeader -> VIEW_TYPE_GROUP_HEADER
        is WebsiteListRow.GroupMember -> VIEW_TYPE_GROUP_MEMBER
        is WebsiteListRow.StandaloneDomain -> VIEW_TYPE_STANDALONE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_GROUP_HEADER -> GroupHeaderViewHolder(
                binding = ItemWebsiteGroupHeaderBinding.inflate(inflater, parent, false),
                onToggleGroup = onToggleGroup,
                onDeleteGroup = onDeleteGroup,
                itemAt = { pos -> (getItemAtOrNull(pos) as? WebsiteListRow.GroupHeader) }
            )
            VIEW_TYPE_GROUP_MEMBER -> GroupMemberViewHolder(
                binding = ItemWebsiteGroupMemberBinding.inflate(inflater, parent, false),
                onDeleteDomain = onDeleteDomain,
                itemAt = { pos -> (getItemAtOrNull(pos) as? WebsiteListRow.GroupMember) }
            )
            else -> StandaloneViewHolder(
                binding = ItemFilteredUrlBinding.inflate(inflater, parent, false),
                onDeleteDomain = onDeleteDomain,
                itemAt = { pos -> (getItemAtOrNull(pos) as? WebsiteListRow.StandaloneDomain) }
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is WebsiteListRow.GroupHeader -> (holder as GroupHeaderViewHolder).bind(row)
            is WebsiteListRow.GroupMember -> (holder as GroupMemberViewHolder).bind(row)
            is WebsiteListRow.StandaloneDomain -> (holder as StandaloneViewHolder).bind(row)
        }
    }

    private fun getItemAtOrNull(pos: Int): WebsiteListRow? =
        if (pos in 0 until itemCount) getItem(pos) else null

    class GroupHeaderViewHolder(
        private val binding: ItemWebsiteGroupHeaderBinding,
        private val onToggleGroup: (String) -> Unit,
        private val onDeleteGroup: (WebsiteListRow.GroupHeader) -> Unit,
        private val itemAt: (Int) -> WebsiteListRow.GroupHeader?
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                itemAt(bindingAdapterPosition)?.let { onToggleGroup(it.groupId) }
            }
            binding.btnDeleteGroup.setOnClickListener {
                itemAt(bindingAdapterPosition)?.let(onDeleteGroup)
            }
        }

        fun bind(item: WebsiteListRow.GroupHeader) {
            val ctx = binding.root.context
            binding.tvGroupTitle.text = item.customTitle
                ?: item.builtInTitleRes?.let { ctx.getString(it) }
                ?: item.groupId
            binding.tvGroupCount.text = ctx.getString(R.string.website_rules_group_count, item.memberDomains.size)
            binding.ivGroupExpand.rotation = if (item.isExpanded) 180f else 0f
        }
    }

    class GroupMemberViewHolder(
        private val binding: ItemWebsiteGroupMemberBinding,
        private val onDeleteDomain: (String, Boolean, String?) -> Unit,
        private val itemAt: (Int) -> WebsiteListRow.GroupMember?
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.btnDeleteMember.setOnClickListener {
                itemAt(bindingAdapterPosition)?.let {
                    onDeleteDomain(it.domain, it.isAllowed, it.groupId)
                }
            }
        }

        fun bind(item: WebsiteListRow.GroupMember) {
            binding.tvMemberDomain.text = item.domain
            binding.tvMemberBrowserOnlyBadge.visibility =
                if (item.isBrowserOnlyPath) View.VISIBLE else View.GONE
        }
    }

    class StandaloneViewHolder(
        private val binding: ItemFilteredUrlBinding,
        private val onDeleteDomain: (String, Boolean, String?) -> Unit,
        private val itemAt: (Int) -> WebsiteListRow.StandaloneDomain?
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.btnDeleteUrl.setOnClickListener {
                itemAt(bindingAdapterPosition)?.let {
                    onDeleteDomain(it.domain, it.isAllowed, null)
                }
            }
        }

        fun bind(item: WebsiteListRow.StandaloneDomain) {
            binding.tvUrlDomain.text = item.domain
            binding.tvBrowserOnlyBadge.visibility =
                if (item.isBrowserOnlyPath) View.VISIBLE else View.GONE
            val attr = if (item.isAllowed) R.attr.colorSuccess else androidx.appcompat.R.attr.colorError
            val tintColor = MaterialColors.getColor(binding.ivGlobeIcon, attr, 0)
            binding.ivGlobeIcon.imageTintList = ColorStateList.valueOf(tintColor)
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<WebsiteListRow>() {
        override fun areItemsTheSame(oldItem: WebsiteListRow, newItem: WebsiteListRow): Boolean =
            oldItem.stableId == newItem.stableId

        override fun areContentsTheSame(oldItem: WebsiteListRow, newItem: WebsiteListRow): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_GROUP_HEADER = 0
        private const val VIEW_TYPE_GROUP_MEMBER = 1
        private const val VIEW_TYPE_STANDALONE = 2
    }
}
