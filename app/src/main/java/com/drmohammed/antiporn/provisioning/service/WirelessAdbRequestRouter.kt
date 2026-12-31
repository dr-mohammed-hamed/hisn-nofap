package com.drmohammed.antiporn.provisioning.service

import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode

/**
 * Pure routing guard ensuring notification-reply submissions match the exact active flow mode,
 * explicit submit action, live attempt token, and live pairing port (W02 / U08 / U09).
 * Never fails open to Device Owner and never trusts a stale Intent port when the live port is gone.
 */
internal object WirelessAdbRequestRouter {

    enum class RejectReason {
        MISSING_OR_UNKNOWN_MODE,
        ACTION_MODE_MISMATCH,
        MODE_MISMATCH,
        MISSING_OR_STALE_TOKEN,
        MISSING_LIVE_PAIRING_PORT,
        PAIRING_PORT_MISMATCH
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
     * Full live-session validation for notification pairing-code submission (and re-validation after
     * async danger-ack checks). Requires an active live pairing port matching the prompt's port,
     * never falling back to a dead Intent port or routing an old reply to a newer port.
     */
    fun validateLivePairingSubmission(
        action: String?,
        intentFlowMode: WirelessAdbFlowMode?,
        intentAttemptToken: String?,
        intentPairingPort: Int,
        liveFlowMode: WirelessAdbFlowMode,
        liveAttemptToken: String,
        livePairingPort: Int
    ): ReplyDecision {
        val baseDecision = validateReply(
            action = action,
            intentFlowMode = intentFlowMode,
            intentAttemptToken = intentAttemptToken,
            liveFlowMode = liveFlowMode,
            liveAttemptToken = liveAttemptToken
        )
        if (baseDecision is ReplyDecision.Reject) {
            return baseDecision
        }
        if (livePairingPort !in 1..65535) {
            return ReplyDecision.Reject(RejectReason.MISSING_LIVE_PAIRING_PORT)
        }
        if (intentPairingPort !in 1..65535 || intentPairingPort != livePairingPort) {
            return ReplyDecision.Reject(RejectReason.PAIRING_PORT_MISMATCH)
        }
        return baseDecision
    }

    /**
     * Resolves which screen the safe reopen/manual-entry notification should open when a reply is rejected.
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
