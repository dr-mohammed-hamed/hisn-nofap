package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import java.util.Locale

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
    val decidedAt: Long?
    val statusBucket: String
    val isHighlighted: Boolean
    val inFlightKey: String
    val searchableText: String

    fun sortTimestampForTab(tabIndex: Int): Long = if (tabIndex == 0) {
        requestedAt
    } else {
        (decidedAt?.takeIf { it > 0L }) ?: requestedAt
    }

    data class AppApprovalItem(
        val model: WardApprovalModel
    ) : GuardianApprovalHubItem {
        override val stableKey: String = "app_${model.wardId}_${model.packageName}"
        override val wardId: String = model.wardId
        override val requestedAt: Long = model.requestedAt
        override val decidedAt: Long? = model.decidedAt
        override val statusBucket: String = model.status.uppercase(Locale.ROOT)
        override val isHighlighted: Boolean = model.isHighlighted
        override val inFlightKey: String =
            GuardianApprovalsHubViewModel.approvalKey(model.wardId, model.packageName)
        override val searchableText: String =
            "${model.appName} ${model.packageName} ${model.wardName}".lowercase(Locale.ROOT)
    }

    data class LockUnlockItem(
        val request: GuardianUnlockRequest,
        val wardName: String,
        override val isHighlighted: Boolean = false
    ) : GuardianApprovalHubItem {
        override val wardId: String = request.wardUid
        override val stableKey: String = "lock_${wardId}_${request.targetId}"
        override val requestedAt: Long = request.requestedAt
        override val decidedAt: Long? = request.decidedAt ?: request.updatedAt.takeIf { it > 0L }
        override val statusBucket: String = when (request.status) {
            UnlockRequestStatus.PENDING -> STATUS_BUCKET_PENDING
            UnlockRequestStatus.APPROVED,
            UnlockRequestStatus.CONSUMED -> STATUS_BUCKET_APPROVED
            UnlockRequestStatus.REJECTED -> STATUS_BUCKET_REJECTED
            UnlockRequestStatus.CANCELLED -> STATUS_BUCKET_CANCELLED
        }
        override val inFlightKey: String =
            GuardianApprovalsHubViewModel.lockKey(wardId, request.targetId)
        override val searchableText: String =
            "${request.actionSummaryAr} ${request.actionSummaryEn} ${request.targetLabelAr} ${request.targetLabelEn} ${request.targetId} $wardName".lowercase(Locale.ROOT)
    }

    companion object {
        const val STATUS_BUCKET_PENDING = "PENDING"
        const val STATUS_BUCKET_APPROVED = "APPROVED"
        const val STATUS_BUCKET_REJECTED = "REJECTED"
        const val STATUS_BUCKET_CANCELLED = "CANCELLED"

        fun matchesTabBucket(statusBucket: String, tabBucket: String): Boolean {
            if (tabBucket.equals(STATUS_BUCKET_REJECTED, ignoreCase = true)) {
                return statusBucket.equals(STATUS_BUCKET_REJECTED, ignoreCase = true) ||
                    statusBucket.equals(STATUS_BUCKET_CANCELLED, ignoreCase = true)
            }
            return statusBucket.equals(tabBucket, ignoreCase = true)
        }
    }
}

fun GuardianUnlockRequest.localizedTargetLabel(isArabic: Boolean): String = if (isArabic) {
    targetLabelAr.ifBlank { targetLabelEn.ifBlank { targetId } }
} else {
    targetLabelEn.ifBlank { targetLabelAr.ifBlank { targetId } }
}
