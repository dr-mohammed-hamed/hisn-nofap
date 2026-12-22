package com.drmohammed.antiporn.ui.control.gate.model

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

enum class UnlockRequestStatus(val wireValue: String) {
    PENDING("PENDING"),
    APPROVED("APPROVED"),
    REJECTED("REJECTED"),
    CONSUMED("CONSUMED"),
    CANCELLED("CANCELLED");

    companion object {
        fun fromWireValue(raw: String?): UnlockRequestStatus? =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) }
    }
}

enum class UnlockResolutionType(val wireValue: String) {
    GRANT_ONCE("GRANT_ONCE"),
    REMOVE_LOCK("REMOVE_LOCK");

    companion object {
        fun fromWireValue(raw: String?): UnlockResolutionType? =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Firestore document contract for `/policies/{wardUid}/unlock_requests/{requestDocId}`.
 */
data class GuardianUnlockRequest(
    val targetId: String,
    val wardUid: String,
    val actionSummaryAr: String,
    val actionSummaryEn: String,
    val targetLabelAr: String,
    val targetLabelEn: String,
    val status: UnlockRequestStatus = UnlockRequestStatus.PENDING,
    val requestedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val decidedBy: String? = null,
    val decidedAt: Long? = null,
    val resolutionType: UnlockResolutionType? = null,
    val grantNonce: String? = null,
    val grantDurationMs: Long = GuardianApprovalBounds.READY_WINDOW_MS,
    val consumedAt: Long? = null
) {
    fun isValid(): Boolean {
        if (targetId.isBlank() || targetId.length > MAX_TARGET_ID_LENGTH) return false
        if (wardUid.isBlank()) return false
        if (grantDurationMs <= 0L) return false
        if (status == UnlockRequestStatus.APPROVED) {
            if (grantNonce.isNullOrBlank() || grantNonce.length < MIN_GRANT_NONCE_LENGTH) return false
            if (resolutionType == null) return false
        }
        return true
    }

    fun toMap(): Map<String, Any?> = linkedMapOf(
        FIELD_TARGET_ID to targetId.trim(),
        FIELD_WARD_UID to wardUid.trim(),
        FIELD_ACTION_SUMMARY_AR to actionSummaryAr,
        FIELD_ACTION_SUMMARY_EN to actionSummaryEn,
        FIELD_TARGET_LABEL_AR to targetLabelAr,
        FIELD_TARGET_LABEL_EN to targetLabelEn,
        FIELD_STATUS to status.wireValue,
        FIELD_REQUESTED_AT to requestedAt,
        FIELD_UPDATED_AT to updatedAt,
        FIELD_DECIDED_BY to decidedBy,
        FIELD_DECIDED_AT to decidedAt,
        FIELD_RESOLUTION_TYPE to resolutionType?.wireValue,
        FIELD_GRANT_NONCE to grantNonce,
        FIELD_GRANT_DURATION_MS to grantDurationMs,
        FIELD_CONSUMED_AT to consumedAt
    )

    companion object {
        const val MAX_TARGET_ID_LENGTH = 160
        const val MIN_GRANT_NONCE_LENGTH = 16

        const val FIELD_TARGET_ID = "targetId"
        const val FIELD_WARD_UID = "wardUid"
        const val FIELD_ACTION_SUMMARY_AR = "actionSummaryAr"
        const val FIELD_ACTION_SUMMARY_EN = "actionSummaryEn"
        const val FIELD_TARGET_LABEL_AR = "targetLabelAr"
        const val FIELD_TARGET_LABEL_EN = "targetLabelEn"
        const val FIELD_STATUS = "status"
        const val FIELD_REQUESTED_AT = "requestedAt"
        const val FIELD_UPDATED_AT = "updatedAt"
        const val FIELD_DECIDED_BY = "decidedBy"
        const val FIELD_DECIDED_AT = "decidedAt"
        const val FIELD_RESOLUTION_TYPE = "resolutionType"
        const val FIELD_GRANT_NONCE = "grantNonce"
        const val FIELD_GRANT_DURATION_MS = "grantDurationMs"
        const val FIELD_CONSUMED_AT = "consumedAt"

        fun fromMap(data: Map<String, Any?>, fallbackId: String = ""): GuardianUnlockRequest? {
            @Suppress("UNUSED_PARAMETER")
            val ignoredFallback = fallbackId
            val targetId = (data[FIELD_TARGET_ID] as? String)?.trim()?.takeIf { it.isNotBlank() }
                ?: return null
            val wardUid = (data[FIELD_WARD_UID] as? String)?.trim()?.takeIf { it.isNotBlank() }
                ?: return null
            val status = UnlockRequestStatus.fromWireValue(data[FIELD_STATUS] as? String)
                ?: return null
            val resolutionType = UnlockResolutionType.fromWireValue(data[FIELD_RESOLUTION_TYPE] as? String)
            val rawDuration = (data[FIELD_GRANT_DURATION_MS] as? Number)?.toLong()
                ?: GuardianApprovalBounds.READY_WINDOW_MS
            val grantDurationMs = if (rawDuration > 0L) {
                rawDuration.coerceAtMost(GuardianApprovalBounds.READY_WINDOW_MS)
            } else {
                rawDuration
            }

            return GuardianUnlockRequest(
                targetId = targetId,
                wardUid = wardUid,
                actionSummaryAr = (data[FIELD_ACTION_SUMMARY_AR] as? String).orEmpty(),
                actionSummaryEn = (data[FIELD_ACTION_SUMMARY_EN] as? String).orEmpty(),
                targetLabelAr = (data[FIELD_TARGET_LABEL_AR] as? String).orEmpty(),
                targetLabelEn = (data[FIELD_TARGET_LABEL_EN] as? String).orEmpty(),
                status = status,
                requestedAt = (data[FIELD_REQUESTED_AT] as? Number)?.toLong() ?: 0L,
                updatedAt = (data[FIELD_UPDATED_AT] as? Number)?.toLong() ?: 0L,
                decidedBy = (data[FIELD_DECIDED_BY] as? String)?.takeIf { it.isNotBlank() },
                decidedAt = (data[FIELD_DECIDED_AT] as? Number)?.toLong(),
                resolutionType = resolutionType,
                grantNonce = (data[FIELD_GRANT_NONCE] as? String)?.takeIf { it.isNotBlank() },
                grantDurationMs = grantDurationMs,
                consumedAt = (data[FIELD_CONSUMED_AT] as? Number)?.toLong()
            )
        }
    }
}

/**
 * Deterministic Firestore document ID generator ensuring at most one active request doc per target.
 */
object UnlockRequestDocId {
    private const val DOC_ID_HEX_LENGTH = 32
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun forTarget(targetId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetId.trim().toByteArray(StandardCharsets.UTF_8))
        val out = CharArray(DOC_ID_HEX_LENGTH)
        for (i in 0 until DOC_ID_HEX_LENGTH / 2) {
            val byte = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[byte ushr 4]
            out[i * 2 + 1] = HEX_CHARS[byte and 0x0F]
        }
        return String(out)
    }
}
