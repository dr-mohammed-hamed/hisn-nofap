package com.drmohammed.antiporn.ui.accountability

import android.content.res.ColorStateList
import android.text.format.DateUtils
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ItemWardApprovalBinding
import com.google.android.material.color.MaterialColors
import java.util.Locale

internal class GuardianApprovalAppViewHolder(
    private val binding: ItemWardApprovalBinding,
    private val onAppCardClick: (WardApprovalModel) -> Unit,
    private val onApproveClick: (WardApprovalModel) -> Unit,
    private val onRejectClick: (WardApprovalModel) -> Unit,
    private val onRevokeClick: (WardApprovalModel) -> Unit,
    private val onReApproveClick: (WardApprovalModel) -> Unit,
    private val onOpenPlayStoreClick: (WardApprovalModel) -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    fun cancelIconLoad() {
        AppIconResolver.cancelLoad(binding.ivAppIcon)
    }

    fun updateInFlightState(isOperating: Boolean) {
        val alpha = if (isOperating) 0.6f else 1f
        binding.btnApprove.isEnabled = !isOperating
        binding.btnReject.isEnabled = !isOperating
        binding.btnChangeDecision.isEnabled = !isOperating
        binding.btnApprove.alpha = alpha
        binding.btnReject.alpha = alpha
        binding.btnChangeDecision.alpha = alpha
    }

    fun bind(item: WardApprovalModel, isOperating: Boolean) {
        val ctx = binding.root.context
        val density = ctx.resources.displayMetrics.density
        val primaryColor = MaterialColors.getColor(
            binding.cardApproval,
            androidx.appcompat.R.attr.colorPrimary,
            0
        )
        val outlineVariantColor = MaterialColors.getColor(
            binding.cardApproval,
            com.google.android.material.R.attr.colorOutlineVariant,
            0
        )
        val onSurfaceVariantColor = MaterialColors.getColor(
            binding.cardApproval,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            0
        )
        val successColor = MaterialColors.getColor(binding.cardApproval, R.attr.colorSuccess, 0)
        val cautionColor = MaterialColors.getColor(binding.cardApproval, R.attr.colorCaution, 0)
        val dangerColor = MaterialColors.getColor(binding.cardApproval, R.attr.colorDanger, 0)

        binding.ivAppIcon.imageTintList = null
        AppIconResolver.loadIcon(
            imageView = binding.ivAppIcon,
            packageName = item.packageName,
            appName = item.appName,
            isLocalMode = false
        )

        binding.cardApproval.setOnClickListener { onAppCardClick(item) }
        ViewCompat.replaceAccessibilityAction(
            binding.cardApproval,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            ctx.getString(R.string.cd_open_app_management),
            null
        )
        binding.btnOpenPlayStore.setOnClickListener { onOpenPlayStoreClick(item) }

        binding.tvAppName.text = item.appName

        val statusUpper = item.status.uppercase(Locale.ROOT)
        val isPending = statusUpper == GuardianApprovalHubItem.STATUS_BUCKET_PENDING
        val nowMs = TrustedTimeProvider.currentTimeMillis(ctx)
        val displayTime = if (isPending) item.requestedAt else (item.decidedAt?.takeIf { it > 0L } ?: item.requestedAt)
        binding.tvMetaLine.text = if (displayTime > 0L) {
            val timeAgo = DateUtils.getRelativeTimeSpanString(
                displayTime.coerceAtMost(nowMs),
                nowMs,
                DateUtils.MINUTE_IN_MILLIS
            )
            ctx.getString(R.string.approvals_meta_ward_time, item.wardName, timeAgo)
        } else {
            item.wardName
        }

        if (item.isHighlighted) {
            binding.cardApproval.strokeColor = primaryColor
            binding.cardApproval.strokeWidth = (2 * density).toInt()
        } else {
            binding.cardApproval.strokeColor = outlineVariantColor
            binding.cardApproval.strokeWidth = (1 * density).toInt()
        }

        val isHighRisk = AppPolicyRegistry.isHighRisk(item.packageName)
        val isCancelled = statusUpper == GuardianApprovalHubItem.STATUS_BUCKET_CANCELLED
        binding.tvRiskBadge.visibility = if (isHighRisk) View.VISIBLE else View.GONE
        binding.tvAppStatusBadge.visibility = if (isCancelled) View.VISIBLE else View.GONE
        if (isCancelled) {
            binding.tvAppStatusBadge.setText(R.string.approvals_lock_status_cancelled)
        }
        val isSyncVisible = if (isPending || isCancelled) {
            binding.layoutSyncStatus.visibility = View.GONE
            false
        } else {
            bindEnforcementStatus(item, nowMs, successColor, cautionColor, dangerColor, onSurfaceVariantColor)
        }
        binding.layoutBadgesRow.visibility = if (isHighRisk || isSyncVisible || isCancelled) View.VISIBLE else View.GONE

        val btnAlpha = if (isOperating) 0.6f else 1f
        when (statusUpper) {
            GuardianApprovalHubItem.STATUS_BUCKET_PENDING -> {
                binding.tvDecisionSource.visibility = View.GONE
                binding.layoutPendingActions.visibility = View.VISIBLE
                binding.layoutResolvedActions.visibility = View.GONE

                binding.btnApprove.isEnabled = !isOperating
                binding.btnReject.isEnabled = !isOperating
                binding.btnApprove.alpha = btnAlpha
                binding.btnReject.alpha = btnAlpha
                binding.btnApprove.setOnClickListener { onApproveClick(item) }
                binding.btnReject.setOnClickListener { onRejectClick(item) }
            }
            GuardianApprovalHubItem.STATUS_BUCKET_APPROVED -> {
                bindDecisionSource(item, isApproved = true, successColor, dangerColor, onSurfaceVariantColor)
                binding.layoutPendingActions.visibility = View.GONE
                binding.layoutResolvedActions.visibility = View.VISIBLE

                binding.btnChangeDecision.text = ctx.getString(R.string.btn_revoke_approval)
                binding.btnChangeDecision.setTextColor(cautionColor)
                binding.btnChangeDecision.isEnabled = !isOperating
                binding.btnChangeDecision.alpha = btnAlpha
                binding.btnChangeDecision.setOnClickListener { onRevokeClick(item) }
            }
            GuardianApprovalHubItem.STATUS_BUCKET_REJECTED -> {
                bindDecisionSource(item, isApproved = false, successColor, dangerColor, onSurfaceVariantColor)
                binding.layoutPendingActions.visibility = View.GONE
                binding.layoutResolvedActions.visibility = View.VISIBLE

                binding.btnChangeDecision.text = ctx.getString(R.string.btn_reapprove)
                binding.btnChangeDecision.setTextColor(primaryColor)
                binding.btnChangeDecision.isEnabled = !isOperating
                binding.btnChangeDecision.alpha = btnAlpha
                binding.btnChangeDecision.setOnClickListener { onReApproveClick(item) }
            }
            GuardianApprovalHubItem.STATUS_BUCKET_CANCELLED -> {
                binding.tvDecisionSource.visibility = View.GONE
                binding.layoutPendingActions.visibility = View.GONE
                binding.layoutResolvedActions.visibility = View.GONE
            }
            else -> {
                binding.tvDecisionSource.visibility = View.GONE
                binding.layoutPendingActions.visibility = View.GONE
                binding.layoutResolvedActions.visibility = View.GONE
            }
        }
    }

    private fun bindDecisionSource(
        item: WardApprovalModel,
        isApproved: Boolean,
        successColor: Int,
        dangerColor: Int,
        neutralColor: Int
    ) {
        val ctx = binding.root.context
        val decidedBy = item.decidedBy
        if (decidedBy?.equals("SELF", ignoreCase = true) == true) {
            binding.tvDecisionSource.visibility = View.VISIBLE
            binding.tvDecisionSource.text = ctx.getString(
                if (isApproved) R.string.label_decision_source_self_qr
                else R.string.label_decision_source_self_rejected
            )
            binding.tvDecisionSource.setTextColor(if (isApproved) successColor else dangerColor)
        } else if (!decidedBy.isNullOrBlank()) {
            binding.tvDecisionSource.visibility = View.VISIBLE
            binding.tvDecisionSource.text = ctx.getString(
                if (isApproved) R.string.label_decision_source_guardian
                else R.string.label_decision_source_rejected,
                decidedBy
            )
            binding.tvDecisionSource.setTextColor(if (isApproved) neutralColor else dangerColor)
        } else {
            binding.tvDecisionSource.visibility = View.GONE
        }
    }

    private fun bindEnforcementStatus(
        item: WardApprovalModel,
        nowMs: Long,
        successColor: Int,
        cautionColor: Int,
        dangerColor: Int,
        onSurfaceVariantColor: Int
    ): Boolean {
        if (item.decidedBy?.equals("SELF", ignoreCase = true) == true) {
            binding.layoutSyncStatus.visibility = View.GONE
            return false
        }
        val decisionRefMs = item.decidedAt?.takeIf { it > 0L } ?: item.requestedAt
        val statusPair: Pair<Int, Int>? = when (item.enforcedStatus) {
            "UNFROZEN" -> R.string.approvals_sync_unfrozen to successColor
            "CURFEW_DEFERRED" -> R.string.approvals_sync_curfew_deferred to cautionColor
            "BLOCKED_BLACKLISTED" -> R.string.approvals_sync_blacklisted to dangerColor
            "FROZEN" -> R.string.approvals_sync_frozen to dangerColor
            "PENDING_DEVICE_SYNC" -> {
                if (decisionRefMs > 0L && (nowMs - decisionRefMs) > STALE_PENDING_SYNC_MS) null
                else R.string.approvals_sync_pending to onSurfaceVariantColor
            }
            else -> null
        }

        return if (statusPair != null) {
            binding.layoutSyncStatus.visibility = View.VISIBLE
            binding.tvEnforcementStatus.setText(statusPair.first)
            binding.tvEnforcementStatus.setTextColor(statusPair.second)
            binding.viewSyncDot.backgroundTintList = ColorStateList.valueOf(statusPair.second)
            true
        } else {
            binding.layoutSyncStatus.visibility = View.GONE
            false
        }
    }

    companion object {
        private const val STALE_PENDING_SYNC_MS = 7L * 24L * 60L * 60L * 1_000L
    }
}
