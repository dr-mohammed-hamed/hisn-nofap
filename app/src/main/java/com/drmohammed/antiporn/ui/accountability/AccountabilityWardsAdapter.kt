package com.drmohammed.antiporn.ui.accountability

import android.graphics.Rect
import android.view.LayoutInflater
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.databinding.ItemAccountabilityWardCardBinding
import com.google.android.material.color.MaterialColors
import java.util.Locale

data class WardCardUiModel(
    val partner: PartnerEntity,
    val isPlusBadgeVisible: Boolean,
    val policySummary: WardPolicySummary,
    val pendingRequestsCount: Int
)

class AccountabilityWardsAdapter(
    private val onOpenControl: (PartnerEntity) -> Unit,
    private val onOpenPendingApprovals: (PartnerEntity) -> Unit,
    private val onPlusBadgeClick: (String) -> Unit,
    private val onOverflowClick: (View, PartnerEntity) -> Unit
) : ListAdapter<WardCardUiModel, AccountabilityWardsAdapter.WardViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WardViewHolder {
        val binding = ItemAccountabilityWardCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return WardViewHolder(binding)
    }

    override fun onBindViewHolder(holder: WardViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class WardViewHolder(
        private val binding: ItemAccountabilityWardCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: WardCardUiModel) {
            val ctx = binding.root.context
            val resources = binding.root.resources
            val summary = item.policySummary

            val displayName = item.partner.displayName.trim().ifEmpty { ctx.getString(R.string.status_ward_badge) }
            binding.tvWardAvatarInitial.text = displayName.firstOrNull()?.toString()?.uppercase(Locale.getDefault())
                ?: ctx.getString(R.string.avatar_unknown_initial)
            binding.tvWardCardName.text = displayName

            binding.pillWardPlusBadge.isVisible = item.isPlusBadgeVisible
            binding.pillWardPlusBadge.setOnClickListener {
                onPlusBadgeClick(displayName)
            }
            expandPlusBadgeTouchTarget(binding.pillWardPlusBadge, item.isPlusBadgeVisible)

            val (dotRes, statusText, colorAttr) = when (summary.status) {
                WardConnectionStatus.LOADING -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_offline,
                    text = ctx.getString(R.string.status_checking_connection),
                    colorAttr = com.google.android.material.R.attr.colorOnSurfaceVariant
                )
                WardConnectionStatus.UNAVAILABLE -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_offline,
                    text = ctx.getString(R.string.guardian_status_unavailable),
                    colorAttr = com.google.android.material.R.attr.colorOnSurfaceVariant
                )
                WardConnectionStatus.BREAKOUT_PENDING -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_caution,
                    text = ctx.getString(R.string.guardian_breakout_alert_title),
                    colorAttr = R.attr.colorCaution
                )
                WardConnectionStatus.ONLINE_RECENTLY -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_online,
                    text = ctx.getString(R.string.status_online_recently),
                    colorAttr = R.attr.colorSuccess
                )
                WardConnectionStatus.OFFLINE_DAYS -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_offline,
                    text = resources.getQuantityString(
                        R.plurals.status_offline_days_plural,
                        summary.offlineDays,
                        summary.offlineDays
                    ),
                    colorAttr = com.google.android.material.R.attr.colorOnSurfaceVariant
                )
                WardConnectionStatus.ACTIVE_DEFAULT -> StatusAppearance(
                    dotRes = R.drawable.bg_status_dot_online,
                    text = ctx.getString(R.string.guardian_status_active),
                    colorAttr = R.attr.colorSuccess
                )
            }

            binding.viewWardStatusDot.setBackgroundResource(dotRes)
            binding.tvWardCardStatus.text = statusText
            binding.tvWardCardStatus.setTextColor(MaterialColors.getColor(binding.tvWardCardStatus, colorAttr, 0))

            binding.pillWardPendingRequests.isVisible = item.pendingRequestsCount > 0
            if (item.pendingRequestsCount > 0) {
                binding.tvWardPendingCount.text = resources.getQuantityString(
                    R.plurals.ward_pending_requests_badge,
                    item.pendingRequestsCount,
                    item.pendingRequestsCount
                )
                binding.pillWardPendingRequests.setOnClickListener {
                    onOpenPendingApprovals(item.partner)
                }
            } else {
                binding.pillWardPendingRequests.setOnClickListener(null)
            }

            binding.cardWardRoot.setOnClickListener {
                onOpenControl(item.partner)
            }
            binding.btnWardMoreOptions.setOnClickListener { anchor ->
                onOverflowClick(anchor, item.partner)
            }
        }
    }

    private data class StatusAppearance(
        val dotRes: Int,
        val text: String,
        val colorAttr: Int
    )

    companion object {
        internal fun expandPlusBadgeTouchTarget(badge: View, visible: Boolean) {
            val parent = badge.parent as? View ?: return
            if (!visible) {
                parent.touchDelegate = null
                return
            }
            parent.post {
                val rect = Rect()
                badge.getHitRect(rect)
                val minSize = badge.resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
                val extraW = ((minSize - rect.width()) / 2).coerceAtLeast(0)
                val extraH = ((minSize - rect.height()) / 2).coerceAtLeast(0)
                rect.inset(-extraW, -extraH)
                parent.touchDelegate = TouchDelegate(rect, badge)
            }
        }

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<WardCardUiModel>() {
            override fun areItemsTheSame(oldItem: WardCardUiModel, newItem: WardCardUiModel): Boolean =
                oldItem.partner.id == newItem.partner.id

            override fun areContentsTheSame(oldItem: WardCardUiModel, newItem: WardCardUiModel): Boolean =
                oldItem == newItem
        }
    }
}
