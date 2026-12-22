package com.drmohammed.antiporn.ui.accountability

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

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
    private val onLockRemoveClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit = {}
) : ListAdapter<GuardianApprovalHubItem, RecyclerView.ViewHolder>(DiffCallback) {

    private var externalInFlightKeys: Set<String> = emptySet()

    fun setInFlightKeys(keys: Set<String>) {
        if (externalInFlightKeys == keys) return
        val changed = (externalInFlightKeys - keys) + (keys - externalInFlightKeys)
        externalInFlightKeys = keys
        currentList.forEachIndexed { index, item ->
            if (item.inFlightKey in changed) {
                notifyItemChanged(index)
            }
        }
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is GuardianApprovalHubItem.AppApprovalItem -> VIEW_TYPE_APP
        is GuardianApprovalHubItem.LockUnlockItem -> VIEW_TYPE_LOCK_UNLOCK
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_LOCK_UNLOCK) {
            LockUnlockViewHolder(inflater.inflate(R.layout.item_ward_lock_unlock, parent, false))
        } else {
            ApprovalViewHolder(inflater.inflate(R.layout.item_ward_approval, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is GuardianApprovalHubItem.AppApprovalItem -> (holder as? ApprovalViewHolder)?.bind(item.model)
            is GuardianApprovalHubItem.LockUnlockItem -> (holder as? LockUnlockViewHolder)?.bind(item)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is ApprovalViewHolder) {
            holder.cancelIconLoad()
        }
    }

    inner class ApprovalViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardApproval: MaterialCardView = itemView.findViewById(R.id.cardApproval)
        private val ivAppIcon: ImageView = itemView.findViewById(R.id.ivAppIcon)
        private val btnOpenPlayStore: View = itemView.findViewById(R.id.btnOpenPlayStore)
        private val tvAppName: TextView = itemView.findViewById(R.id.tvAppName)
        private val tvPackageName: TextView = itemView.findViewById(R.id.tvPackageName)
        private val tvWardName: TextView = itemView.findViewById(R.id.tvWardName)
        private val tvRiskBadge: TextView = itemView.findViewById(R.id.tvRiskBadge)
        private val tvStatusBadge: TextView = itemView.findViewById(R.id.tvStatusBadge)
        private val tvTimestamp: TextView = itemView.findViewById(R.id.tvTimestamp)
        private val tvDecisionSource: TextView = itemView.findViewById(R.id.tvDecisionSource)
        private val tvEnforcementStatus: TextView = itemView.findViewById(R.id.tvEnforcementStatus)

        private val layoutPendingActions: LinearLayout = itemView.findViewById(R.id.layoutPendingActions)
        private val btnApprove: MaterialButton = itemView.findViewById(R.id.btnApprove)
        private val btnReject: MaterialButton = itemView.findViewById(R.id.btnReject)

        private val layoutResolvedActions: LinearLayout = itemView.findViewById(R.id.layoutResolvedActions)
        private val btnChangeDecision: MaterialButton = itemView.findViewById(R.id.btnChangeDecision)

        fun cancelIconLoad() {
            AppIconResolver.cancelLoad(ivAppIcon)
        }

        fun bind(item: WardApprovalModel) {
            val ctx = itemView.context
            val itemKey = "${item.wardId}_${item.packageName}"
            val isOperating = externalInFlightKeys.contains(itemKey)

            ivAppIcon.imageTintList = null
            AppIconResolver.loadIcon(
                imageView = ivAppIcon,
                packageName = item.packageName,
                appName = item.appName,
                isLocalMode = false
            )
            btnOpenPlayStore.setOnClickListener { onOpenPlayStoreClick(item) }

            tvAppName.text = item.appName
            tvPackageName.text = item.packageName
            tvWardName.text = ctx.getString(R.string.label_ward_prefix, item.wardName)

            val isHighRisk = com.drmohammed.antiporn.core.policy.AppPolicyRegistry.isHighRisk(item.packageName)
            tvRiskBadge.visibility = if (isHighRisk) View.VISIBLE else View.GONE

            // Highlighting if directed from notification
            val primaryColor = com.google.android.material.color.MaterialColors.getColor(
                cardApproval,
                androidx.appcompat.R.attr.colorPrimary,
                Color.BLUE
            )
            if (item.isHighlighted) {
                cardApproval.strokeColor = primaryColor
                cardApproval.strokeWidth = (2 * ctx.resources.displayMetrics.density).toInt()
            } else {
                cardApproval.strokeColor = com.google.android.material.color.MaterialColors.getColor(
                    cardApproval,
                    com.google.android.material.R.attr.colorOutlineVariant,
                    Color.LTGRAY
                )
                cardApproval.strokeWidth = (1 * ctx.resources.displayMetrics.density).toInt()
            }

            // Time formatting
            if (item.requestedAt > 0L) {
                val timeAgo = DateUtils.getRelativeTimeSpanString(
                    item.requestedAt,
                    TrustedTimeProvider.currentTimeMillis(ctx),
                    DateUtils.MINUTE_IN_MILLIS
                )
                tvTimestamp.visibility = View.VISIBLE
                tvTimestamp.text = ctx.getString(R.string.label_requested_time, timeAgo)
            } else {
                tvTimestamp.visibility = View.GONE
            }

            when (item.status.uppercase()) {
                "PENDING" -> {
                    tvDecisionSource.visibility = View.GONE
                    tvEnforcementStatus.visibility = View.GONE
                    updateStatusBadge(
                        badgeView = tvStatusBadge,
                        text = ctx.getString(R.string.tab_approvals_pending),
                        textColorRes = R.color.status_orange,
                        bgColorRes = R.color.status_orange_bg
                    )

                    layoutPendingActions.visibility = View.VISIBLE
                    layoutResolvedActions.visibility = View.GONE

                    btnApprove.isEnabled = !isOperating
                    btnReject.isEnabled = !isOperating

                    btnApprove.setOnClickListener {
                        onApproveClick(item)
                    }
                    btnReject.setOnClickListener {
                        onRejectClick(item)
                    }
                }
                "APPROVED" -> {
                    updateStatusBadge(
                        badgeView = tvStatusBadge,
                        text = ctx.getString(R.string.tab_approvals_approved),
                        textColorRes = R.color.status_green,
                        bgColorRes = R.color.status_green_bg
                    )

                    val decidedBy = item.decidedBy
                    if (decidedBy?.equals("SELF", ignoreCase = true) == true) {
                        tvDecisionSource.visibility = View.VISIBLE
                        tvDecisionSource.text = ctx.getString(R.string.label_decision_source_self_qr)
                        tvDecisionSource.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                    } else if (!decidedBy.isNullOrBlank()) {
                        tvDecisionSource.visibility = View.VISIBLE
                        tvDecisionSource.text = ctx.getString(R.string.label_decision_source_guardian, decidedBy)
                        tvDecisionSource.setTextColor(
                            com.google.android.material.color.MaterialColors.getColor(
                                cardApproval,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                Color.GRAY
                            )
                        )
                    } else {
                        tvDecisionSource.visibility = View.GONE
                    }

                    layoutPendingActions.visibility = View.GONE
                    layoutResolvedActions.visibility = View.VISIBLE
                    bindEnforcementStatus(item)

                    btnChangeDecision.text = ctx.getString(R.string.btn_revoke_approval)
                    btnChangeDecision.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
                    btnChangeDecision.isEnabled = !isOperating
                    btnChangeDecision.setOnClickListener {
                        onRevokeClick(item)
                    }
                }
                "REJECTED" -> {
                    updateStatusBadge(
                        badgeView = tvStatusBadge,
                        text = ctx.getString(R.string.tab_approvals_rejected),
                        textColorRes = R.color.status_red,
                        bgColorRes = R.color.status_red_bg
                    )

                    val decidedBy = item.decidedBy
                    if (decidedBy?.equals("SELF", ignoreCase = true) == true) {
                        tvDecisionSource.visibility = View.VISIBLE
                        tvDecisionSource.text = ctx.getString(R.string.label_decision_source_self_rejected)
                        tvDecisionSource.setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
                    } else if (!decidedBy.isNullOrBlank()) {
                        tvDecisionSource.visibility = View.VISIBLE
                        tvDecisionSource.text = ctx.getString(R.string.label_decision_source_rejected, decidedBy)
                        tvDecisionSource.setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
                    } else {
                        tvDecisionSource.visibility = View.GONE
                    }

                    layoutPendingActions.visibility = View.GONE
                    layoutResolvedActions.visibility = View.VISIBLE
                    bindEnforcementStatus(item)

                    btnChangeDecision.text = ctx.getString(R.string.btn_reapprove)
                    btnChangeDecision.setTextColor(primaryColor)
                    btnChangeDecision.isEnabled = !isOperating
                    btnChangeDecision.setOnClickListener {
                        onReApproveClick(item)
                    }
                }
                else -> {
                    tvDecisionSource.visibility = View.GONE
                    tvEnforcementStatus.visibility = View.GONE
                    layoutPendingActions.visibility = View.GONE
                    layoutResolvedActions.visibility = View.GONE
                }
            }
        }

        private fun bindEnforcementStatus(item: WardApprovalModel) {
            if (item.decidedBy?.equals("SELF", ignoreCase = true) == true) {
                tvEnforcementStatus.visibility = View.GONE
                return
            }
            val ctx = itemView.context
            val outlineColor = com.google.android.material.color.MaterialColors.getColor(
                cardApproval,
                com.google.android.material.R.attr.colorOutline,
                Color.GRAY
            )
            when (item.enforcedStatus) {
                "UNFROZEN" -> {
                    tvEnforcementStatus.visibility = View.VISIBLE
                    tvEnforcementStatus.setText(R.string.enforcement_status_unfrozen)
                    tvEnforcementStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_green))
                }
                "CURFEW_DEFERRED" -> {
                    tvEnforcementStatus.visibility = View.VISIBLE
                    tvEnforcementStatus.setText(R.string.enforcement_status_curfew_deferred)
                    tvEnforcementStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_orange))
                }
                "BLOCKED_BLACKLISTED" -> {
                    tvEnforcementStatus.visibility = View.VISIBLE
                    tvEnforcementStatus.setText(R.string.enforcement_status_blacklisted)
                    tvEnforcementStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
                }
                "FROZEN" -> {
                    tvEnforcementStatus.visibility = View.VISIBLE
                    tvEnforcementStatus.setText(R.string.enforcement_status_frozen)
                    tvEnforcementStatus.setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
                }
                "PENDING_DEVICE_SYNC" -> {
                    tvEnforcementStatus.visibility = View.VISIBLE
                    tvEnforcementStatus.setText(R.string.enforcement_status_pending_sync)
                    tvEnforcementStatus.setTextColor(outlineColor)
                }
                else -> {
                    tvEnforcementStatus.visibility = View.GONE
                }
            }
        }

        private fun updateStatusBadge(badgeView: TextView, text: String, textColorRes: Int, bgColorRes: Int) {
            applyStatusBadge(badgeView, text, textColorRes, bgColorRes)
        }
    }

    inner class LockUnlockViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardLockUnlock: MaterialCardView = itemView.findViewById(R.id.cardLockUnlock)
        private val tvLockActionSummary: TextView = itemView.findViewById(R.id.tvLockActionSummary)
        private val tvLockTargetLabel: TextView = itemView.findViewById(R.id.tvLockTargetLabel)
        private val tvLockWardName: TextView = itemView.findViewById(R.id.tvLockWardName)
        private val tvLockStatusBadge: TextView = itemView.findViewById(R.id.tvLockStatusBadge)
        private val tvLockTimestamp: TextView = itemView.findViewById(R.id.tvLockTimestamp)
        private val tvLockResolution: TextView = itemView.findViewById(R.id.tvLockResolution)
        private val layoutLockPendingActions: LinearLayout = itemView.findViewById(R.id.layoutLockPendingActions)
        private val btnLockApproveOnce: MaterialButton = itemView.findViewById(R.id.btnLockApproveOnce)
        private val btnLockReject: MaterialButton = itemView.findViewById(R.id.btnLockReject)
        private val btnLockRemove: MaterialButton = itemView.findViewById(R.id.btnLockRemove)

        fun bind(item: GuardianApprovalHubItem.LockUnlockItem) {
            val ctx = itemView.context
            val req = item.request
            val isOperating = externalInFlightKeys.contains(item.inFlightKey)
            val locales = ctx.resources.configuration.locales
            val isEnglish = (if (locales.size() > 0) locales[0].language else "ar")
                .startsWith("en", ignoreCase = true)

            val summary = if (isEnglish) {
                req.actionSummaryEn.ifBlank { req.targetLabelEn.ifBlank { req.actionSummaryAr.ifBlank { req.targetId } } }
            } else {
                req.actionSummaryAr.ifBlank { req.targetLabelAr.ifBlank { req.actionSummaryEn.ifBlank { req.targetId } } }
            }
            val targetLabel = req.localizedTargetLabel(isArabic = !isEnglish)

            tvLockActionSummary.text = summary
            if (targetLabel.isNotBlank() && targetLabel != summary) {
                tvLockTargetLabel.visibility = View.VISIBLE
                tvLockTargetLabel.text = targetLabel
            } else {
                tvLockTargetLabel.visibility = View.GONE
            }
            tvLockWardName.text = ctx.getString(R.string.label_ward_prefix, item.wardName)

            val density = ctx.resources.displayMetrics.density
            if (item.isHighlighted) {
                cardLockUnlock.strokeColor = MaterialColors.getColor(
                    cardLockUnlock,
                    androidx.appcompat.R.attr.colorPrimary,
                    0
                )
                cardLockUnlock.strokeWidth = (2 * density).toInt()
            } else {
                cardLockUnlock.strokeColor = MaterialColors.getColor(
                    cardLockUnlock,
                    com.google.android.material.R.attr.colorOutlineVariant,
                    0
                )
                cardLockUnlock.strokeWidth = (1 * density).toInt()
            }

            if (req.requestedAt > 0L) {
                val timeAgo = DateUtils.getRelativeTimeSpanString(
                    req.requestedAt,
                    TrustedTimeProvider.currentTimeMillis(ctx),
                    DateUtils.MINUTE_IN_MILLIS
                )
                tvLockTimestamp.visibility = View.VISIBLE
                tvLockTimestamp.text = ctx.getString(R.string.label_requested_time, timeAgo)
            } else {
                tvLockTimestamp.visibility = View.GONE
            }

            when (req.status) {
                UnlockRequestStatus.PENDING -> {
                    applyStatusBadge(
                        tvLockStatusBadge,
                        ctx.getString(R.string.tab_approvals_pending),
                        R.color.status_orange,
                        R.color.status_orange_bg
                    )
                    tvLockResolution.visibility = View.GONE
                    layoutLockPendingActions.visibility = View.VISIBLE
                    btnLockApproveOnce.isEnabled = !isOperating
                    btnLockReject.isEnabled = !isOperating
                    btnLockRemove.isEnabled = !isOperating
                    btnLockApproveOnce.setOnClickListener { onLockApproveOnceClick(item) }
                    btnLockReject.setOnClickListener { onLockRejectClick(item) }
                    btnLockRemove.setOnClickListener { onLockRemoveClick(item) }
                }
                UnlockRequestStatus.APPROVED,
                UnlockRequestStatus.CONSUMED -> {
                    val isConsumed = req.status == UnlockRequestStatus.CONSUMED
                    applyStatusBadge(
                        tvLockStatusBadge,
                        ctx.getString(
                            if (isConsumed) R.string.approvals_lock_status_consumed
                            else R.string.tab_approvals_approved
                        ),
                        R.color.status_green,
                        R.color.status_green_bg
                    )
                    layoutLockPendingActions.visibility = View.GONE
                    val resolutionText = when (req.resolutionType) {
                        UnlockResolutionType.REMOVE_LOCK -> ctx.getString(R.string.approvals_lock_resolution_removed)
                        UnlockResolutionType.GRANT_ONCE -> ctx.getString(R.string.approvals_lock_resolution_once)
                        null -> null
                    }
                    val decidedText = req.decidedBy?.takeIf { it.isNotBlank() }?.let {
                        ctx.getString(R.string.label_decision_source_guardian, it)
                    }
                    val combined = listOfNotNull(resolutionText, decidedText)
                        .joinToString(ctx.getString(R.string.list_separator))
                    if (combined.isNotBlank()) {
                        tvLockResolution.visibility = View.VISIBLE
                        tvLockResolution.text = combined
                        tvLockResolution.setTextColor(
                            MaterialColors.getColor(
                                cardLockUnlock,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                0
                            )
                        )
                    } else {
                        tvLockResolution.visibility = View.GONE
                    }
                }
                UnlockRequestStatus.REJECTED -> {
                    applyStatusBadge(
                        tvLockStatusBadge,
                        ctx.getString(R.string.tab_approvals_rejected),
                        R.color.status_red,
                        R.color.status_red_bg
                    )
                    layoutLockPendingActions.visibility = View.GONE
                    val decidedBy = req.decidedBy
                    if (!decidedBy.isNullOrBlank()) {
                        tvLockResolution.visibility = View.VISIBLE
                        tvLockResolution.text = ctx.getString(R.string.label_decision_source_rejected, decidedBy)
                        tvLockResolution.setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
                    } else {
                        tvLockResolution.visibility = View.GONE
                    }
                }
                UnlockRequestStatus.CANCELLED -> {
                    tvLockStatusBadge.text = ctx.getString(R.string.approvals_lock_status_cancelled)
                    tvLockStatusBadge.setTextColor(
                        MaterialColors.getColor(
                            cardLockUnlock,
                            com.google.android.material.R.attr.colorOnSurfaceVariant,
                            0
                        )
                    )
                    tvLockStatusBadge.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 6f * density
                        setColor(
                            MaterialColors.getColor(
                                cardLockUnlock,
                                com.google.android.material.R.attr.colorSurfaceContainerHighest,
                                0
                            )
                        )
                    }
                    tvLockResolution.visibility = View.GONE
                    layoutLockPendingActions.visibility = View.GONE
                }
            }
        }
    }

    private fun applyStatusBadge(badgeView: TextView, text: String, textColorRes: Int, bgColorRes: Int) {
        val ctx = badgeView.context
        badgeView.text = text
        badgeView.setTextColor(ContextCompat.getColor(ctx, textColorRes))
        val radius = 6f * ctx.resources.displayMetrics.density
        badgeView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(ContextCompat.getColor(ctx, bgColorRes))
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<GuardianApprovalHubItem>() {
        override fun areItemsTheSame(
            oldItem: GuardianApprovalHubItem,
            newItem: GuardianApprovalHubItem
        ): Boolean = oldItem.stableKey == newItem.stableKey

        override fun areContentsTheSame(
            oldItem: GuardianApprovalHubItem,
            newItem: GuardianApprovalHubItem
        ): Boolean = oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_APP = 0
        private const val VIEW_TYPE_LOCK_UNLOCK = 1
    }
}
