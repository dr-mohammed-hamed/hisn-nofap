package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class GuardianApprovalGrantStoreTest {

    private lateinit var prefs: GateTestSharedPreferences
    private lateinit var signer: JvmHmacSigner
    private val tamperEvents = mutableListOf<String>()
    private var nowTrustedMs = 1_766_400_000_000L
    private var isTrusted = true
    private var nowElapsedMs = 200_000L

    private class JvmHmacSigner : LockPayloadSigner {
        private val key = SecretKeySpec("guardian-grant-test-key".toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        override fun sign(payload: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(key)
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)))
        }
        override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult {
            if (expectedMac.isNullOrBlank()) return LockPayloadSigner.VerificationResult.TAMPERED
            val a = sign(payload).toByteArray(StandardCharsets.UTF_8)
            val b = expectedMac.toByteArray(StandardCharsets.UTF_8)
            return if (MessageDigest.isEqual(a, b)) {
                LockPayloadSigner.VerificationResult.VALID
            } else {
                LockPayloadSigner.VerificationResult.TAMPERED
            }
        }
    }

    @Before
    fun setUp() {
        prefs = GateTestSharedPreferences()
        signer = JvmHmacSigner()
        tamperEvents.clear()
        nowTrustedMs = 1_766_400_000_000L
        isTrusted = true
        nowElapsedMs = 200_000L
    }

    private fun newStore(targetPrefs: GateTestSharedPreferences = prefs) = GuardianApprovalGrantStore(
        prefs = targetPrefs,
        signer = signer,
        trustedTimeProvider = { nowTrustedMs },
        isTrustedTimeProvider = { isTrusted },
        elapsedRealtimeProvider = { nowElapsedMs },
        onTamperDetected = { tamperEvents.add(it) }
    )

    @Test
    fun approveConsumeAndPreventReplay() {
        val store = newStore()
        val initialVersion = store.stateVersion.value

        assertTrue(store.recordPendingRequest(LockTargetIds.WEB_INCOGNITO, nowTrustedMs))
        assertEquals(UnlockRequestStatus.PENDING, store.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)
        assertTrue(store.stateVersion.value > initialVersion)

        val nonce = "nonce_0123456789abcdef"
        assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, nonce))
        assertTrue(store.hasValidReadyGrant(LockTargetIds.WEB_INCOGNITO, nowTrustedMs + 1_000L, true, nowElapsedMs + 1_000L))

        // Duplicate reconnect delivery must not extend ready window
        val savedExpiry = store.getState(LockTargetIds.WEB_INCOGNITO)?.readyWindowExpiresAtElapsedMs
        nowElapsedMs += 60_000L
        assertFalse(store.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, nonce))
        assertEquals(savedExpiry, store.getState(LockTargetIds.WEB_INCOGNITO)?.readyWindowExpiresAtElapsedMs)

        assertEquals(nonce, store.consumeGrant(LockTargetIds.WEB_INCOGNITO))
        assertTrue(store.isNonceConsumed(nonce))
        assertFalse(store.hasValidReadyGrant(LockTargetIds.WEB_INCOGNITO, nowTrustedMs, true, nowElapsedMs))
        assertEquals(UnlockRequestStatus.CONSUMED, store.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)

        // Replay of consumed nonce must be rejected
        assertFalse(store.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, nonce))
        assertNull(store.consumeGrant(LockTargetIds.WEB_INCOGNITO))
    }

    @Test
    fun consumedNoncesAreCappedAtTwoHundredFifo() {
        val store = newStore()
        for (i in 0 until GuardianApprovalBounds.MAX_CONSUMED_NONCES + 5) {
            val nonce = "nonce_fifo_%04d_pad".format(i)
            assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_DNS, nonce))
            assertEquals(nonce, store.consumeGrant(LockTargetIds.WEB_DNS))
        }

        // First 5 nonces evicted, newest 200 remain
        assertFalse(store.isNonceConsumed("nonce_fifo_0000_pad"))
        assertFalse(store.isNonceConsumed("nonce_fifo_0004_pad"))
        assertTrue(store.isNonceConsumed("nonce_fifo_0005_pad"))
        assertTrue(store.isNonceConsumed("nonce_fifo_0204_pad"))
    }

    @Test
    fun tamperedPayloadRestoresBackupOrFailsClosedWithoutForgedGrant() {
        val store = newStore()
        assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_DNS, "nonce_real_0123456789"))
        assertEquals("nonce_real_0123456789", store.consumeGrant(LockTargetIds.WEB_DNS))

        // Tamper primary payload directly to forge APPROVED and wipe consumedNonces
        val forged = """{"targets":{"opt:web_dns":{"status":"APPROVED","grantNonce":"forged_0123456789","grantDurationMs":7200000,"readyWindowExpiresAtTrustedMs":${nowTrustedMs + 7200000},"readyWindowExpiresAtElapsedMs":${nowElapsedMs + 7200000},"isOfflineMonotonic":false}},"consumedNonces":[]}"""
        prefs.edit().putString(GuardianApprovalGrantStore.KEY_PAYLOAD_JSON, forged).commit()

        val reloaded = newStore()
        assertTrue(reloaded.isNonceConsumed("nonce_real_0123456789"))
        assertTrue(tamperEvents.isNotEmpty())
        assertFalse(reloaded.hasValidReadyGrant(LockTargetIds.WEB_DNS, nowTrustedMs, true, nowElapsedMs))

        // Also corrupt backup -> must fail closed to empty store
        tamperEvents.clear()
        prefs.edit()
            .putString(GuardianApprovalGrantStore.KEY_PAYLOAD_JSON, forged)
            .putString(GuardianApprovalGrantStore.KEY_PAYLOAD_JSON_BACKUP, forged)
            .commit()
        val failClosed = newStore()
        assertNull(failClosed.getState(LockTargetIds.WEB_DNS))
        assertTrue(tamperEvents.isNotEmpty())
        assertFalse(failClosed.hasValidReadyGrant(LockTargetIds.WEB_DNS, nowTrustedMs, true, nowElapsedMs))
    }

    @Test
    fun clearTargetAndClearAllWorkProperly() {
        val store = newStore()
        assertTrue(store.recordPendingRequest(LockTargetIds.WEB_DNS, nowTrustedMs))
        assertTrue(store.recordRejected(LockTargetIds.WEB_INCOGNITO, nowTrustedMs + 100L))
        assertTrue(store.clearTargetState(LockTargetIds.WEB_DNS))
        assertNull(store.getState(LockTargetIds.WEB_DNS))
        assertEquals(UnlockRequestStatus.REJECTED, store.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)

        assertTrue(store.clearAll())
        assertNull(store.getState(LockTargetIds.WEB_INCOGNITO))
    }

    @Test
    fun unlockRequestModelsAndDocIdRoundTrip() {
        val docId1 = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        val docId2 = UnlockRequestDocId.forTarget(" ${LockTargetIds.WEB_INCOGNITO} ")
        assertEquals(32, docId1.length)
        assertEquals(docId1, docId2)
        assertTrue(docId1.all { it in '0'..'9' || it in 'a'..'f' })

        val req = GuardianUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            wardUid = "ward-123",
            actionSummaryAr = "إيقاف منع التصفح المتخفي",
            actionSummaryEn = "Disable Incognito Blocking",
            targetLabelAr = "منع التصفح المتخفي",
            targetLabelEn = "Block Incognito Mode",
            status = UnlockRequestStatus.APPROVED,
            requestedAt = 100L,
            updatedAt = 200L,
            decidedBy = "guardian-1",
            decidedAt = 200L,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = "nonce_0123456789abcdef",
            grantDurationMs = GuardianApprovalBounds.READY_WINDOW_MS
        )
        assertTrue(req.isValid())
        val parsed = GuardianUnlockRequest.fromMap(req.toMap())
        assertNotNull(parsed)
        assertEquals(req, parsed)
    }

    @Test
    fun unsignedWriteRefusedWhenBackupExistsSoConsumedGrantCannotRollback() {
        var failSigning = false
        val flappingSigner = object : LockPayloadSigner {
            override fun sign(payload: String): String? =
                if (failSigning) null else signer.sign(payload)
            override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult =
                signer.verify(payload, expectedMac)
        }
        val localPrefs = GateTestSharedPreferences()
        val store = GuardianApprovalGrantStore(
            prefs = localPrefs,
            signer = flappingSigner,
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { nowElapsedMs },
            onTamperDetected = { tamperEvents.add(it) }
        )
        val nonce = "nonce_rollback_guard_012345"
        assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_DNS, nonce))
        assertTrue(store.hasValidReadyGrant(LockTargetIds.WEB_DNS, nowTrustedMs, true, nowElapsedMs))

        failSigning = true
        assertNull(store.consumeGrant(LockTargetIds.WEB_DNS))

        failSigning = false
        val reloaded = newStore(localPrefs)
        assertTrue(reloaded.hasValidReadyGrant(LockTargetIds.WEB_DNS, nowTrustedMs, true, nowElapsedMs))
        assertEquals(nonce, reloaded.consumeGrant(LockTargetIds.WEB_DNS))
        assertTrue(reloaded.isNonceConsumed(nonce))
    }

    @Test
    fun recordAndConsumeRemovedGrantNeverEmitsTransientApprovedState() {
        val store = newStore()
        assertTrue(store.recordPendingRequest(LockTargetIds.WEB_INCOGNITO, nowTrustedMs))
        val nonce = "nonce_remove_lock_0123456789"
        val observedStatuses = mutableListOf<UnlockRequestStatus?>()
        val beforeVersion = store.stateVersion.value

        assertTrue(
            store.recordAndConsumeRemovedGrant(
                targetId = " ${LockTargetIds.WEB_INCOGNITO} ",
                grantNonce = " $nonce ",
                decidedAtMs = nowTrustedMs + 500L,
                nowTrustedMs = nowTrustedMs + 600L,
                nowElapsedMs = nowElapsedMs + 600L
            )
        )
        observedStatuses.add(store.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)

        assertTrue(store.stateVersion.value > beforeVersion)
        assertEquals(listOf<UnlockRequestStatus?>(null), observedStatuses)
        assertTrue(store.isNonceConsumed(nonce))
        assertFalse(store.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, nonce))
    }

    @Test
    fun getAllActiveStatesReturnsOnlyPendingAndApprovedPersistently() {
        val store = newStore()
        assertTrue(store.recordPendingRequest(LockTargetIds.WEB_DNS, nowTrustedMs))
        assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, "nonce_active_ready_0123"))
        assertTrue(store.recordRejected(LockTargetIds.CURFEW_MASTER, nowTrustedMs))
        assertTrue(store.recordCancelled(LockTargetIds.WAQFA_MASTER))

        // Advance well past 2 hours — APPROVED grant must remain valid & active
        val farFutureTrusted = nowTrustedMs + 7 * 24 * 3_600_000L
        val farFutureElapsed = nowElapsedMs + 7 * 24 * 3_600_000L
        assertTrue(store.hasValidReadyGrant(LockTargetIds.WEB_INCOGNITO, farFutureTrusted, true, farFutureElapsed))

        val active = store.getAllActiveStates()
        assertEquals(setOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_INCOGNITO), active.keys)
        assertEquals(UnlockRequestStatus.PENDING, active[LockTargetIds.WEB_DNS]?.requestStatus)
        assertEquals(UnlockRequestStatus.APPROVED, active[LockTargetIds.WEB_INCOGNITO]?.requestStatus)
    }

    @Test
    fun consumeAndClearOrCancelRespectsNonceAndConsumesAtomically() {
        val store = newStore()
        val nonce = "nonce_atomic_clear_01234"
        assertTrue(store.recordApprovedGrant(LockTargetIds.WEB_DNS, nonce))

        // Mismatched nonce must not wipe a newer grant
        assertFalse(store.consumeAndClearIfMatches(LockTargetIds.WEB_DNS, "nonce_stale_99999"))
        assertEquals(UnlockRequestStatus.APPROVED, store.getState(LockTargetIds.WEB_DNS)?.requestStatus)
        assertFalse(store.isNonceConsumed(nonce))

        // Null or blank expected nonce must not bypass check and wipe an APPROVED grant
        assertFalse(store.consumeAndClearIfMatches(LockTargetIds.WEB_DNS, null))
        assertFalse(store.consumeAndClearIfMatches(LockTargetIds.WEB_DNS, "   "))
        assertFalse(store.consumeAndCancelIfMatches(LockTargetIds.WEB_DNS, null))
        assertFalse(store.consumeAndCancelIfMatches(LockTargetIds.WEB_DNS, ""))
        assertEquals(UnlockRequestStatus.APPROVED, store.getState(LockTargetIds.WEB_DNS)?.requestStatus)
        assertFalse(store.isNonceConsumed(nonce))

        // cancelIfPending must never overwrite an APPROVED grant
        assertFalse(store.cancelIfPending(LockTargetIds.WEB_DNS))
        assertEquals(UnlockRequestStatus.APPROVED, store.getState(LockTargetIds.WEB_DNS)?.requestStatus)

        // Matching nonce consumes nonce and clears atomically in one commit
        val vBefore = store.stateVersion.value
        assertTrue(store.consumeAndClearIfMatches(LockTargetIds.WEB_DNS, nonce))
        assertEquals(vBefore + 1L, store.stateVersion.value)
        assertNull(store.getState(LockTargetIds.WEB_DNS))
        assertTrue(store.isNonceConsumed(nonce))

        // cancelIfPending transitions a PENDING request to CANCELLED
        assertTrue(store.recordPendingRequest(LockTargetIds.WAQFA_MASTER, nowTrustedMs))
        assertTrue(store.cancelIfPending(LockTargetIds.WAQFA_MASTER))
        assertEquals(UnlockRequestStatus.CANCELLED, store.getState(LockTargetIds.WAQFA_MASTER)?.requestStatus)

        // Cancel path also consumes nonce and sets CANCELLED in one commit
        val nonce2 = "nonce_atomic_cancel_56789"
        assertTrue(store.recordApprovedGrant(LockTargetIds.CURFEW_MASTER, nonce2))
        val vBefore2 = store.stateVersion.value
        assertTrue(store.consumeAndCancelIfMatches(LockTargetIds.CURFEW_MASTER, nonce2))
        assertEquals(vBefore2 + 1L, store.stateVersion.value)
        assertEquals(UnlockRequestStatus.CANCELLED, store.getState(LockTargetIds.CURFEW_MASTER)?.requestStatus)
        assertTrue(store.isNonceConsumed(nonce2))
    }
}
