package com.drmohammed.antiporn.ui.accountability

import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.ItemWardLockUnlockBinding
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import com.google.android.material.color.MaterialColors

internal class GuardianApprovalLockViewHolder(
    private val binding: ItemWardLockUnlockBinding,
    private val onLockApproveOnceClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit,
    private val onLockRejectClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit,
    private val onLockRemoveClick: (GuardianApprovalHubItem.LockUnlockItem) -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    fun updateInFlightState(isOperating: Boolean) {
        val alpha = if (isOperating) 0.6f else 1f
        binding.btnLockApproveOnce.isEnabled = !isOperating
        binding.btnLockReject.isEnabled = !isOperating
        binding.btnLockRemove.isEnabled = !isOperating
        binding.btnLockApproveOnce.alpha = alpha
        binding.btnLockReject.alpha = alpha
        binding.btnLockRemove.alpha = alpha
    }

    fun bind(item: GuardianApprovalHubItem.LockUnlockItem, isOperating: Boolean) {
        val ctx = binding.root.context
        val req = item.request
        val density = ctx.resources.displayMetrics.density
        val locales = ctx.resources.configuration.locales
        val isEnglish = (if (locales.size() > 0) locales[0].language else "ar")
            .startsWith("en", ignoreCase = true)

        val primaryColor = MaterialColors.getColor(
            binding.cardLockUnlock,
            androidx.appcompat.R.attr.colorPrimary,
            0
        )
        val outlineVariantColor = MaterialColors.getColor(
            binding.cardLockUnlock,
            com.google.android.material.R.attr.colorOutlineVariant,
            0
        )
        val onSurfaceVariantColor = MaterialColors.getColor(
            binding.cardLockUnlock,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            0
        )
        val surfaceContainerHighest = MaterialColors.getColor(
            binding.cardLockUnlock,
            com.google.android.material.R.attr.colorSurfaceContainerHighest,
            0
        )
        val successColor = MaterialColors.getColor(binding.cardLockUnlock, R.attr.colorSuccess, 0)
        val successContainer = MaterialColors.getColor(binding.cardLockUnlock, R.attr.colorSuccessContainer, 0)
        val dangerColor = MaterialColors.getColor(binding.cardLockUnlock, R.attr.colorDanger, 0)

        val summary = if (isEnglish) {
            req.actionSummaryEn.ifBlank { req.targetLabelEn.ifBlank { req.actionSummaryAr.ifBlank { req.targetId } } }
        } else {
            req.actionSummaryAr.ifBlank { req.targetLabelAr.ifBlank { req.actionSummaryEn.ifBlank { req.targetId } } }
        }
        val targetLabel = req.localizedTargetLabel(isArabic = !isEnglish)

        binding.tvLockActionSummary.text = summary
        if (targetLabel.isNotBlank() && targetLabel != summary) {
            binding.tvLockTargetLabel.visibility = View.VISIBLE
            binding.tvLockTargetLabel.text = targetLabel
        } else {
            binding.tvLockTargetLabel.visibility = View.GONE
        }

        val displayTime = if (req.status == UnlockRequestStatus.PENDING) {
            req.requestedAt
        } else {
            item.decidedAt?.takeIf { it > 0L } ?: req.requestedAt
        }
        val nowMs = TrustedTimeProvider.currentTimeMillis(ctx)
        binding.tvLockMetaLine.text = if (displayTime > 0L) {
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
            binding.cardLockUnlock.strokeColor = primaryColor
            binding.cardLockUnlock.strokeWidth = (2 * density).toInt()
        } else {
            binding.cardLockUnlock.strokeColor = outlineVariantColor
            binding.cardLockUnlock.strokeWidth = (1 * density).toInt()
        }

        val btnAlpha = if (isOperating) 0.6f else 1f
        when (req.status) {
            UnlockRequestStatus.PENDING -> {
                binding.tvLockStatusBadge.visibility = View.GONE
                binding.tvLockResolution.visibility = View.GONE
                binding.layoutLockPendingActions.visibility = View.VISIBLE
                binding.btnLockApproveOnce.isEnabled = !isOperating
                binding.btnLockReject.isEnabled = !isOperating
                binding.btnLockRemove.isEnabled = !isOperating
                binding.btnLockApproveOnce.alpha = btnAlpha
                binding.btnLockReject.alpha = btnAlpha
                binding.btnLockRemove.alpha = btnAlpha
                binding.btnLockApproveOnce.setOnClickListener { onLockApproveOnceClick(item) }
                binding.btnLockReject.setOnClickListener { onLockRejectClick(item) }
                binding.btnLockRemove.setOnClickListener { onLockRemoveClick(item) }
            }
            UnlockRequestStatus.APPROVED,
            UnlockRequestStatus.CONSUMED -> {
                if (req.status == UnlockRequestStatus.CONSUMED) {
                    applyBadge(
                        text = ctx.getString(R.string.approvals_lock_status_consumed),
                        textColor = successColor,
                        bgColor = successContainer,
                        density = density
                    )
                } else {
                    binding.tvLockStatusBadge.visibility = View.GONE
                }
                binding.layoutLockPendingActions.visibility = View.GONE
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
                    binding.tvLockResolution.visibility = View.VISIBLE
                    binding.tvLockResolution.text = combined
                    binding.tvLockResolution.setTextColor(onSurfaceVariantColor)
                } else {
                    binding.tvLockResolution.visibility = View.GONE
                }
            }
            UnlockRequestStatus.REJECTED -> {
                binding.tvLockStatusBadge.visibility = View.GONE
                binding.layoutLockPendingActions.visibility = View.GONE
                val decidedBy = req.decidedBy
                if (!decidedBy.isNullOrBlank()) {
                    binding.tvLockResolution.visibility = View.VISIBLE
                    binding.tvLockResolution.text = ctx.getString(R.string.label_decision_source_rejected, decidedBy)
                    binding.tvLockResolution.setTextColor(dangerColor)
                } else {
                    binding.tvLockResolution.visibility = View.GONE
                }
            }
            UnlockRequestStatus.CANCELLED -> {
                applyBadge(
                    text = ctx.getString(R.string.approvals_lock_status_cancelled),
                    textColor = onSurfaceVariantColor,
                    bgColor = surfaceContainerHighest,
                    density = density
                )
                binding.tvLockResolution.visibility = View.GONE
                binding.layoutLockPendingActions.visibility = View.GONE
            }
        }
    }

    private fun applyBadge(text: String, textColor: Int, bgColor: Int, density: Float) {
        binding.tvLockStatusBadge.visibility = View.VISIBLE
        binding.tvLockStatusBadge.text = text
        binding.tvLockStatusBadge.setTextColor(textColor)
        binding.tvLockStatusBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * density
            setColor(bgColor)
        }
    }
}
