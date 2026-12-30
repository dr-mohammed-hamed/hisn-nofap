package com.drmohammed.antiporn.ui.accountability

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.HisnNumberFormatter
import com.drmohammed.antiporn.databinding.ItemApprovalsSectionHeaderBinding
import com.drmohammed.antiporn.databinding.ItemWardApprovalBinding
import com.drmohammed.antiporn.databinding.ItemWardLockUnlockBinding

data class WardApprovalModel(
    val packageName: String,
    val appName: String,
    val wardId: String,
    val wardName: String,
    val status: String, // "PENDING", "APPROVED", "REJECTED"
    val requestedAt: Long,
    val decidedBy: String? = null,
    val decidedAt: Long? = null,
    val isHighlighted: Boolean = false,
    val enforcedStatus: String? = null,
    val enforcedAt: Long? = null
)

class GuardianApprovalsAdapter(
    private val onApproveClick: (WardApprovalModel) -> Unit,
    private val onRejectClick: (WardApprovalModel) -> Unit,
    private val onRevokeClick: (WardApprovalModel) -> Unit,
    private val onReApproveClick: (WardApprovalModel) -> Unit,
    private val onOpenPlayStoreClick: (WardApprovalModel) -> Unit,
    private val onLockApproveOnceClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit = {},
    private val onLockRejectClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit = {},
    private val onLockRemoveClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit = {},
    private val onAppCardClick: (WardApprovalModel) -> Unit = {}
) : ListAdapter<GuardianApprovalsRow, RecyclerView.ViewHolder>(DiffCallback) {

    private var externalInFlightKeys: Set<String> = emptySet()

    fun setInFlightKeys(keys: Set<String>) {
        if (externalInFlightKeys == keys) return
        val changed = (externalInFlightKeys - keys) + (keys - externalInFlightKeys)
        externalInFlightKeys = keys
        currentList.forEachIndexed { index, row ->
            if (row is GuardianApprovalsRow.RequestRow && row.item.inFlightKey in changed) {
                notifyItemChanged(index, PAYLOAD_IN_FLIGHT)
            }
        }
    }

    override fun getItemViewType(position: Int): Int = when (val row = getItem(position)) {
        is GuardianApprovalsRow.SectionHeader -> VIEW_TYPE_HEADER
        is GuardianApprovalsRow.RequestRow -> when (row.item) {
            is GuardianApprovalHubItem.AppApprovalItem -> VIEW_TYPE_APP
            is GuardianApprovalHubItem.LockUnlockItem -> VIEW_TYPE_LOCK_UNLOCK
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> SectionHeaderViewHolder(
                ItemApprovalsSectionHeaderBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_LOCK_UNLOCK -> GuardianApprovalLockViewHolder(
                binding = ItemWardLockUnlockBinding.inflate(inflater, parent, false),
                onLockApproveOnceClick = onLockApproveOnceClick,
                onLockRejectClick = onLockRejectClick,
                onLockRemoveClick = onLockRemoveClick
            )
            VIEW_TYPE_APP -> GuardianApprovalAppViewHolder(
                binding = ItemWardApprovalBinding.inflate(inflater, parent, false),
                onAppCardClick = onAppCardClick,
                onApproveClick = onApproveClick,
                onRejectClick = onRejectClick,
                onRevokeClick = onRevokeClick,
                onReApproveClick = onReApproveClick,
                onOpenPlayStoreClick = onOpenPlayStoreClick
            )
            else -> throw IllegalArgumentException("Unknown viewType: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_IN_FLIGHT)) {
            val row = getItem(position) as? GuardianApprovalsRow.RequestRow ?: return
            val isOperating = externalInFlightKeys.contains(row.item.inFlightKey)
            when (holder) {
                is GuardianApprovalAppViewHolder -> holder.updateInFlightState(isOperating)
                is GuardianApprovalLockViewHolder -> holder.updateInFlightState(isOperating)
            }
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is GuardianApprovalsRow.SectionHeader ->
                (holder as? SectionHeaderViewHolder)?.bind(row)
            is GuardianApprovalsRow.RequestRow -> {
                val isOperating = externalInFlightKeys.contains(row.item.inFlightKey)
                when (val item = row.item) {
                    is GuardianApprovalHubItem.AppApprovalItem ->
                        (holder as? GuardianApprovalAppViewHolder)?.bind(item.model, isOperating)
                    is GuardianApprovalHubItem.LockUnlockItem ->
                        (holder as? GuardianApprovalLockViewHolder)?.bind(item, isOperating)
                }
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is GuardianApprovalAppViewHolder) {
            holder.cancelIconLoad()
        }
    }

    private class SectionHeaderViewHolder(
        private val binding: ItemApprovalsSectionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: GuardianApprovalsRow.SectionHeader) {
            val titleRes = when (row.group) {
                ApprovalsDateGroup.TODAY -> R.string.approvals_group_today
                ApprovalsDateGroup.YESTERDAY -> R.string.approvals_group_yesterday
                ApprovalsDateGroup.THIS_WEEK -> R.string.approvals_group_this_week
                ApprovalsDateGroup.OLDER -> R.string.approvals_group_older
            }
            binding.tvSectionTitle.setText(titleRes)
            binding.tvSectionCount.text = "(${HisnNumberFormatter.formatInteger(binding.root.context, row.count)})"
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<GuardianApprovalsRow>() {
        override fun areItemsTheSame(
            oldItem: GuardianApprovalsRow,
            newItem: GuardianApprovalsRow
        ): Boolean = oldItem.stableId == newItem.stableId

        override fun areContentsTheSame(
            oldItem: GuardianApprovalsRow,
            newItem: GuardianApprovalsRow
        ): Boolean = oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_APP = 1
        private const val VIEW_TYPE_LOCK_UNLOCK = 2
        private const val PAYLOAD_IN_FLIGHT = "payload_in_flight"
    }
}
