package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus

enum class ApprovalsHubTypeFilter {
    ALL,
    APPS,
    LOCKS
}

/**
 * Unified row model rendered inside [GuardianApprovalsHubActivity] covering both
 * app approval requests and per-option guardian lock unlock requests.
 */
sealed interface GuardianApprovalHubItem {
    val stableKey: String
    val wardId: String
    val requestedAt: Long
    val statusBucket: String
    val isHighlighted: Boolean
    val inFlightKey: String

    data class AppApprovalItem(
        val model: WardApprovalModel
    ) : GuardianApprovalHubItem {
        override val stableKey: String = "app_${model.wardId}_${model.packageName}"
        override val wardId: String = model.wardId
        override val requestedAt: Long = model.requestedAt
        override val statusBucket: String = model.status.uppercase()
        override val isHighlighted: Boolean = model.isHighlighted
        override val inFlightKey: String =
            GuardianApprovalsHubViewModel.approvalKey(model.wardId, model.packageName)
    }

    data class LockUnlockItem(
        val request: GuardianUnlockRequest,
        val wardName: String,
        override val isHighlighted: Boolean = false
    ) : GuardianApprovalHubItem {
        override val wardId: String = request.wardUid
        override val stableKey: String = "lock_${wardId}_${request.targetId}"
        override val requestedAt: Long = request.requestedAt
        override val statusBucket: String = when (request.status) {
            UnlockRequestStatus.PENDING -> STATUS_BUCKET_PENDING
            UnlockRequestStatus.APPROVED,
            UnlockRequestStatus.CONSUMED -> STATUS_BUCKET_APPROVED
            UnlockRequestStatus.REJECTED -> STATUS_BUCKET_REJECTED
            UnlockRequestStatus.CANCELLED -> STATUS_BUCKET_CANCELLED
        }
        override val inFlightKey: String =
            GuardianApprovalsHubViewModel.lockKey(wardId, request.targetId)
    }

    companion object {
        const val STATUS_BUCKET_PENDING = "PENDING"
        const val STATUS_BUCKET_APPROVED = "APPROVED"
        const val STATUS_BUCKET_REJECTED = "REJECTED"
        const val STATUS_BUCKET_CANCELLED = "CANCELLED"
    }
}

fun GuardianUnlockRequest.localizedTargetLabel(isArabic: Boolean): String = if (isArabic) {
    targetLabelAr.ifBlank { targetLabelEn.ifBlank { targetId } }
} else {
    targetLabelEn.ifBlank { targetLabelAr.ifBlank { targetId } }
}
