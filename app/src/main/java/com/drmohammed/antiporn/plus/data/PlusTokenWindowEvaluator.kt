package com.drmohammed.antiporn.plus.data

import com.drmohammed.antiporn.core.crypto.Ed25519SignatureVerifier
import com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload
import com.drmohammed.antiporn.plus.model.PlusPlan
import kotlin.math.ceil

/**
 * Pure Ed25519 signature and validity-window evaluation helpers for [PlusEntitlementStore].
 * Short-lived passes (`trial_48h`, `pending_12h`) strictly receive zero grace period.
 */
internal object PlusTokenWindowEvaluator {
    private const val SUPPORTED_TOKEN_VERSION = 1
    private const val REQUIRED_TIER = "plus"
    private const val MAX_CLOCK_ROLLBACK_MS = 24L * PlusEntitlementStore.HOUR_MS

    fun evaluatePayloadWindow(
        token: String,
        payload: PlusEntitlementTokenPayload,
        nowMs: Long
    ): TokenVerificationResult {
        if (payload.expiresAtMs <= payload.issuedAtMs) {
            return TokenVerificationResult.Invalid("invalid_window")
        }
        val isShortPass = payload.planId == PlusPlan.TRIAL_48H_ID ||
            payload.planId == PlusPlan.PENDING_12H_ID
        if (isShortPass && nowMs < payload.issuedAtMs - MAX_CLOCK_ROLLBACK_MS) {
            return TokenVerificationResult.Invalid("clock_rollback")
        }
        val graceMs = if (isShortPass) 0L else PlusEntitlementStore.GRACE_PERIOD_MS
        val graceDeadlineMs = if (payload.expiresAtMs > Long.MAX_VALUE - graceMs) {
            Long.MAX_VALUE
        } else {
            payload.expiresAtMs + graceMs
        }
        if (nowMs > graceDeadlineMs) {
            return TokenVerificationResult.Invalid("expired_past_grace")
        }
        val maxWindowMs = (payload.expiresAtMs - payload.issuedAtMs).coerceAtLeast(0L)
        val remainingMs = (payload.expiresAtMs - nowMs).coerceIn(0L, maxWindowMs)
        return TokenVerificationResult.Valid(
            token = token,
            payload = payload,
            inGracePeriod = nowMs > payload.expiresAtMs,
            daysRemaining = if (remainingMs == 0L) 0 else ceil(remainingMs.toDouble() / PlusEntitlementStore.DAY_MS).toInt(),
            hoursRemaining = if (remainingMs == 0L) 0 else ceil(remainingMs.toDouble() / PlusEntitlementStore.HOUR_MS).toInt()
        )
    }

    fun verifySignatureAndParsePayload(
        token: String,
        publicKey: String,
        localInstallId: String,
        onVerifyAttempt: () -> Unit
    ): Result<PlusEntitlementTokenPayload> {
        val parts = token.split('.')
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return Result.failure(IllegalArgumentException("malformed_token"))
        }
        val payloadBytes = Ed25519SignatureVerifier.decodeBase64Url(parts[0])
            ?: return Result.failure(IllegalArgumentException("invalid_payload_encoding"))
        val sigBytes = Ed25519SignatureVerifier.decodeBase64Url(parts[1])
            ?: return Result.failure(IllegalArgumentException("invalid_signature_encoding"))
        onVerifyAttempt()
        val sigValid = Ed25519SignatureVerifier.verifyRawSignature(
            parts[0].toByteArray(Charsets.UTF_8),
            sigBytes,
            publicKey
        )
        if (!sigValid) return Result.failure(IllegalArgumentException("invalid_signature"))

        val payload = PlusEntitlementTokenPayload.fromJson(String(payloadBytes, Charsets.UTF_8))
            ?: return Result.failure(IllegalArgumentException("invalid_payload_json"))
        return when {
            payload.version != SUPPORTED_TOKEN_VERSION -> Result.failure(IllegalArgumentException("unsupported_version"))
            payload.tier != REQUIRED_TIER -> Result.failure(IllegalArgumentException("invalid_tier"))
            payload.installId != localInstallId -> Result.failure(IllegalArgumentException("install_id_mismatch"))
            payload.expiresAtMs <= payload.issuedAtMs -> Result.failure(IllegalArgumentException("invalid_window"))
            else -> Result.success(payload)
        }
    }
}
