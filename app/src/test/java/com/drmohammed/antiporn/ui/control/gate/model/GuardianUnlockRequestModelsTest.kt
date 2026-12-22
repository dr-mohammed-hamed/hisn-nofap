package com.drmohammed.antiporn.ui.control.gate.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianUnlockRequestModelsTest {

    @Test
    fun docIdIsDeterministic32CharLowercaseHexAndUnique() {
        val id1 = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        val id1Repeat = UnlockRequestDocId.forTarget("  ${LockTargetIds.WEB_INCOGNITO}  ")
        val id2 = UnlockRequestDocId.forTarget(LockTargetIds.WEB_DNS)

        assertEquals(id1, id1Repeat)
        assertNotEquals(id1, id2)
        assertEquals(32, id1.length)
        assertTrue(id1.matches(Regex("^[0-9a-f]{32}$")))
        assertTrue(id2.matches(Regex("^[0-9a-f]{32}$")))
    }

    @Test
    fun toMapAndFromMapRoundTripPreservesFields() {
        val original = GuardianUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            wardUid = "ward_uid_1",
            actionSummaryAr = "إيقاف منع التصفح المتخفي",
            actionSummaryEn = "Disable Incognito Blocking",
            targetLabelAr = "منع التصفح المتخفي",
            targetLabelEn = "Block Incognito Mode",
            status = UnlockRequestStatus.APPROVED,
            requestedAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_010_000L,
            decidedBy = "Parent",
            decidedAt = 1_700_000_010_000L,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_0123456789abcdef",
            grantDurationMs = GuardianApprovalBounds.READY_WINDOW_MS,
            consumedAt = null
        )

        val restored = GuardianUnlockRequest.fromMap(original.toMap())

        assertNotNull(restored)
        assertEquals(original, restored)
        assertTrue(original.isValid())
    }

    @Test
    fun isValidRejectsApprovedWithoutNonceOrResolution() {
        val missingNonce = GuardianUnlockRequest(
            targetId = LockTargetIds.WEB_DNS,
            wardUid = "ward_1",
            actionSummaryAr = "تعديل DNS",
            actionSummaryEn = "Edit DNS",
            targetLabelAr = "DNS",
            targetLabelEn = "DNS",
            status = UnlockRequestStatus.APPROVED,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "short"
        )
        val missingResolution = missingNonce.copy(
            grantNonce = "nonce_0123456789abcdef",
            resolutionType = null
        )

        assertFalse(missingNonce.isValid())
        assertFalse(missingResolution.isValid())
        assertNull(GuardianUnlockRequest.fromMap(emptyMap()))
    }

    @Test
    fun fromMapRejectsBlankTargetIdAndPreservesNonPositiveDurationForValidation() {
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_DNS)
        val blankTarget = mapOf(
            GuardianUnlockRequest.FIELD_TARGET_ID to "   ",
            GuardianUnlockRequest.FIELD_WARD_UID to "ward_1",
            GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.PENDING.wireValue
        )
        assertNull(GuardianUnlockRequest.fromMap(blankTarget, fallbackId = docId))

        val zeroDuration = mapOf(
            GuardianUnlockRequest.FIELD_TARGET_ID to LockTargetIds.WEB_DNS,
            GuardianUnlockRequest.FIELD_WARD_UID to "ward_1",
            GuardianUnlockRequest.FIELD_STATUS to UnlockRequestStatus.PENDING.wireValue,
            GuardianUnlockRequest.FIELD_GRANT_DURATION_MS to 0L
        )
        val parsedZero = GuardianUnlockRequest.fromMap(zeroDuration)
        assertNotNull(parsedZero)
        assertEquals(0L, parsedZero?.grantDurationMs)
        assertFalse(parsedZero?.isValid() ?: true)
    }
}
