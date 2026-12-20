package com.drmohammed.antiporn.provisioning.service

import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode

/**
 * Pure routing guard ensuring notification-reply submissions match the exact active flow mode,
 * explicit submit action, and live attempt token (W02). Never fails open to Device Owner.
 */
internal object WirelessAdbRequestRouter {

    enum class RejectReason {
        MISSING_OR_UNKNOWN_MODE,
        ACTION_MODE_MISMATCH,
        MODE_MISMATCH,
        MISSING_OR_STALE_TOKEN
    }

    sealed class ReplyDecision {
        data class Accept(val flowMode: WirelessAdbFlowMode) : ReplyDecision()
        data class Reject(val reason: RejectReason) : ReplyDecision()
    }

    fun validateReply(
        action: String?,
        intentFlowMode: WirelessAdbFlowMode?,
        intentAttemptToken: String?,
        liveFlowMode: WirelessAdbFlowMode,
        liveAttemptToken: String
    ): ReplyDecision {
        if (intentFlowMode == null) {
            return ReplyDecision.Reject(RejectReason.MISSING_OR_UNKNOWN_MODE)
        }
        val expectedAction = AdbPairingNotificationService.submitActionForMode(intentFlowMode)
        if (action != expectedAction) {
            return ReplyDecision.Reject(RejectReason.ACTION_MODE_MISMATCH)
        }
        if (intentFlowMode != liveFlowMode) {
            return ReplyDecision.Reject(RejectReason.MODE_MISMATCH)
        }
        if (liveAttemptToken.isBlank() || intentAttemptToken.isNullOrBlank() || intentAttemptToken != liveAttemptToken) {
            return ReplyDecision.Reject(RejectReason.MISSING_OR_STALE_TOKEN)
        }
        return ReplyDecision.Accept(intentFlowMode)
    }

    /**
     * Resolves which screen the safe reopen notification should open when a reply is rejected.
     * When no live session is active (`liveAttemptToken` blank), honor `intentFlowMode` so a stale
     * Silent Upgrade reply never misroutes the user into Device Owner provisioning.
     */
    fun resolveRejectedReplyTargetMode(
        intentFlowMode: WirelessAdbFlowMode?,
        liveFlowMode: WirelessAdbFlowMode,
        liveAttemptToken: String
    ): WirelessAdbFlowMode =
        if (liveAttemptToken.isBlank() && intentFlowMode != null) intentFlowMode else liveFlowMode
}
