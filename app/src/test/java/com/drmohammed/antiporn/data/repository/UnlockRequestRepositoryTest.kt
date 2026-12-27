package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore
import com.drmohammed.antiporn.ui.control.gate.engine.LockPayloadSigner
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestDocId
import com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus
import com.drmohammed.antiporn.ui.control.gate.model.UnlockResolutionType
import kotlinx.coroutines.runBlocking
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

class UnlockRequestRepositoryTest {

    private class JvmHmacSigner : LockPayloadSigner {
        private val key = SecretKeySpec("unlock-repo-test-key".toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        override fun sign(payload: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(key)
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)))
        }
        override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult {
            if (expectedMac.isNullOrBlank()) return LockPayloadSigner.VerificationResult.TAMPERED
            val a = sign(payload).toByteArray(StandardCharsets.UTF_8)
            val b = expectedMac.toByteArray(StandardCharsets.UTF_8)
            return if (MessageDigest.isEqual(a, b)) LockPayloadSigner.VerificationResult.VALID
            else LockPayloadSigner.VerificationResult.TAMPERED
        }
    }

    private class FakeBackend : UnlockRequestRemoteBackend {
        val docs = mutableMapOf<String, MutableMap<String, Any?>>()
        var setCalls = 0
        var updateCalls = 0
        var throwOnUpdate: RuntimeException? = null
        var onUpdate: (() -> Unit)? = null

        private fun key(wardUid: String, docId: String) = "$wardUid/$docId"

        override suspend fun getRequest(wardUid: String, docId: String): GuardianUnlockRequest? {
            val data = docs[key(wardUid, docId)] ?: return null
            return GuardianUnlockRequest.fromMap(data, fallbackId = docId)
        }

        override suspend fun setRequest(wardUid: String, docId: String, data: Map<String, Any?>) {
            setCalls++
            docs[key(wardUid, docId)] = data.toMutableMap()
        }

        override suspend fun updateRequest(wardUid: String, docId: String, updates: Map<String, Any?>) {
            updateCalls++
            onUpdate?.invoke()
            throwOnUpdate?.let { throw it }
            val existing = docs[key(wardUid, docId)]
                ?: throw IllegalStateException("Document not found")
            existing.putAll(updates)
        }
    }

    private lateinit var backend: FakeBackend
    private lateinit var grantStore: GuardianApprovalGrantStore
    private lateinit var lockStore: SelfControlLockStore
    private var nowTrustedMs = 1_766_400_000_000L
    private var nowElapsedMs = 100_000L
    private var activeUid = "ward_uid_1"
    private var removedPolicyTargets = mutableListOf<String>()
    private var policy = DevicePolicyBundle.defaultPolicy().copy(
        isSupervised = true,
        guardianUid = "guardian_uid_1",
        guardianName = "Parent",
        guardianLockedTargets = mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue)
    )

    @Before
    fun setUp() {
        backend = FakeBackend()
        nowTrustedMs = 1_766_400_000_000L
        nowElapsedMs = 100_000L
        activeUid = "ward_uid_1"
        removedPolicyTargets.clear()
        grantStore = GuardianApprovalGrantStore(
            prefs = GateTestSharedPreferences(),
            signer = JvmHmacSigner(),
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { nowElapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { nowTrustedMs }
        )
        lockStore = SelfControlLockStore(
            prefs = GateTestSharedPreferences(),
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs },
            payloadSigner = JvmHmacSigner(),
            guardianApprovalGrantStore = grantStore
        )
    }

    private fun newRepo() = UnlockRequestRepository(
        grantStore = grantStore,
        lockStore = lockStore,
        currentTimeMillisProvider = { nowTrustedMs },
        currentUidProvider = { activeUid },
        guardianNameProvider = { "Parent" },
        policyProvider = { policy },
        removeGuardianLockedTargetRemote = { _, targetId, _, _ ->
            removedPolicyTargets.add(targetId)
            policy = policy.copy(guardianLockedTargets = policy.guardianLockedTargets - targetId)
            true
        },
        remoteBackend = backend,
        nonceGenerator = { "nonce_0123456789abcdef_012345" }
    )

    @Test
    fun submitIsIdempotentWhenPendingAndCanBeCancelled() = runBlocking {
        val repo = newRepo()

        val first = repo.submitUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            targetLabelAr = "منع التصفح المتخفي",
            targetLabelEn = "Block Incognito",
            actionSummaryAr = "إيقاف منع التصفح المتخفي",
            actionSummaryEn = "Disable Incognito"
        )
        assertTrue(first.isSuccess)
        assertEquals(1, backend.setCalls)
        assertEquals(UnlockRequestStatus.PENDING, grantStore.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)

        val second = repo.submitUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            targetLabelAr = "منع التصفح المتخفي",
            targetLabelEn = "Block Incognito",
            actionSummaryAr = "إيقاف منع التصفح المتخفي",
            actionSummaryEn = "Disable Incognito"
        )
        assertTrue(second.isSuccess)
        assertEquals(1, backend.setCalls)

        val cancel = repo.cancelUnlockRequest(LockTargetIds.WEB_INCOGNITO)
        assertTrue(cancel.isSuccess)
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        assertEquals(UnlockRequestStatus.CANCELLED, backend.getRequest(activeUid, docId)?.status)
        assertEquals(UnlockRequestStatus.CANCELLED, grantStore.getState(LockTargetIds.WEB_INCOGNITO)?.requestStatus)
    }

    @Test
    fun markGrantConsumedConsumesLocallyBeforeCloudUpdateEvenOffline() = runBlocking {
        val repo = newRepo()
        val nonce = "nonce_offline_consume_0123456789"
        assertTrue(grantStore.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, nonce))
        var locallyConsumedBeforeRemoteCall = false
        backend.onUpdate = {
            locallyConsumedBeforeRemoteCall = grantStore.isNonceConsumed(nonce)
        }
        backend.throwOnUpdate = RuntimeException("offline")

        val res = repo.markGrantConsumed(LockTargetIds.WEB_INCOGNITO)

        assertTrue(res.isSuccess)
        assertTrue(locallyConsumedBeforeRemoteCall)
        assertTrue(grantStore.isNonceConsumed(nonce))
        assertFalse(grantStore.hasValidReadyGrant(LockTargetIds.WEB_INCOGNITO))
    }

    @Test
    fun resolveUnlockRequestHandlesGrantOnceRemoveLockAndReject() = runBlocking {
        val repo = newRepo()
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)

        // 1. GRANT_ONCE
        repo.submitUnlockRequest(LockTargetIds.WEB_INCOGNITO, "ar", "en", "sumAr", "sumEn")
        activeUid = "guardian_uid_1"
        assertTrue(repo.resolveUnlockRequest("ward_uid_1", LockTargetIds.WEB_INCOGNITO, approve = true, removeLock = false).isSuccess)
        val granted = backend.getRequest("ward_uid_1", docId)
        assertNotNull(granted)
        assertEquals(UnlockRequestStatus.APPROVED, granted?.status)
        assertEquals(UnlockResolutionType.GRANT_ONCE, granted?.resolutionType)
        assertTrue((granted?.grantNonce?.length ?: 0) >= 16)
        assertTrue(removedPolicyTargets.isEmpty())

        // 2. REMOVE_LOCK also strips guardianLockedTargets
        backend.docs["ward_uid_1/$docId"]?.put(GuardianUnlockRequest.FIELD_STATUS, UnlockRequestStatus.PENDING.wireValue)
        assertTrue(repo.resolveUnlockRequest("ward_uid_1", LockTargetIds.WEB_INCOGNITO, approve = true, removeLock = true).isSuccess)
        val removed = backend.getRequest("ward_uid_1", docId)
        assertEquals(UnlockResolutionType.REMOVE_LOCK, removed?.resolutionType)
        assertEquals(listOf(LockTargetIds.WEB_INCOGNITO), removedPolicyTargets)
        assertFalse(policy.guardianLockedTargets.containsKey(LockTargetIds.WEB_INCOGNITO))

        // 3. REJECTED clears grantNonce and resolutionType
        backend.docs["ward_uid_1/$docId"]?.put(GuardianUnlockRequest.FIELD_STATUS, UnlockRequestStatus.PENDING.wireValue)
        assertTrue(repo.resolveUnlockRequest("ward_uid_1", LockTargetIds.WEB_INCOGNITO, approve = false).isSuccess)
        val rejected = backend.getRequest("ward_uid_1", docId)
        assertEquals(UnlockRequestStatus.REJECTED, rejected?.status)
        assertNull(rejected?.grantNonce)
        assertNull(rejected?.resolutionType)
    }

    @Test
    fun supervisionEndClearsGuardianLocksWhilePreservingTimeLockVault() {
        val vaultCfg = TimeLockVaultConfig(
            unlockAtTrustedMs = nowTrustedMs + 86_400_000L,
            startedAtElapsedMs = nowElapsedMs,
            durationMs = 86_400_000L
        )
        assertTrue(
            lockStore.setRuleFor(
                LockTargetIds.WEB_INCOGNITO,
                TargetLockRule(
                    activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL, SelfControlLockType.TIME_LOCK_VAULT),
                    timeLockConfig = vaultCfg
                )
            )
        )
        assertTrue(grantStore.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, "nonce_active_0123456789"))

        val postSupervision = AccountabilityRepository.buildPostSupervisionPolicy(policy, nextVersion = 5L, now = nowTrustedMs)
        val postTeardown = DeviceOwnerTeardownManager.buildPostTeardownLocalPolicy(policy, now = nowTrustedMs)
        assertTrue(postSupervision.guardianLockedTargets.isEmpty())
        assertTrue(postTeardown.guardianLockedTargets.isEmpty())

        newRepo().releaseLocalGuardianLocks()

        val remainingRule = lockStore.getRuleFor(LockTargetIds.WEB_INCOGNITO)
        assertFalse(SelfControlLockType.GUARDIAN_APPROVAL in remainingRule.activeLocks)
        assertTrue(SelfControlLockType.TIME_LOCK_VAULT in remainingRule.activeLocks)
        assertNull(grantStore.getState(LockTargetIds.WEB_INCOGNITO))
    }

    @Test
    fun resolveRemoveLockLeavesRequestPendingIfPolicyPatchFails() = runBlocking {
        val repo = UnlockRequestRepository(
            grantStore = grantStore,
            lockStore = lockStore,
            currentTimeMillisProvider = { nowTrustedMs },
            currentUidProvider = { activeUid },
            guardianNameProvider = { "Parent" },
            policyProvider = { policy },
            removeGuardianLockedTargetRemote = { _, _, _, _ -> false },
            remoteBackend = backend,
            nonceGenerator = { "nonce_0123456789abcdef_012345" }
        )
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        assertTrue(repo.submitUnlockRequest(LockTargetIds.WEB_INCOGNITO, "ar", "en", "sumAr", "sumEn").isSuccess)
        activeUid = "guardian_uid_1"

        val res = repo.resolveUnlockRequest("ward_uid_1", LockTargetIds.WEB_INCOGNITO, approve = true, removeLock = true)

        assertTrue(res.isFailure)
        assertEquals(UnlockRequestStatus.PENDING, backend.getRequest("ward_uid_1", docId)?.status)
        assertTrue(policy.guardianLockedTargets.containsKey(LockTargetIds.WEB_INCOGNITO))
    }

    @Test
    fun shouldAbortRemotePolicyPatchWhenRemoteRequiredAndCloudMissing() {
        val supervisedFallback = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            guardianUid = "guardian_uid_1"
        )
        assertTrue(
            PolicyCloudSyncBridge.shouldAbortRemotePolicyPatch(
                latestCloudPolicy = null,
                fallbackPolicy = supervisedFallback,
                requireRemotePolicy = true
            )
        )
        assertFalse(
            PolicyCloudSyncBridge.shouldAbortRemotePolicyPatch(
                latestCloudPolicy = supervisedFallback,
                fallbackPolicy = supervisedFallback,
                requireRemotePolicy = true
            )
        )
    }

    @Test
    fun submitSyncsExistingApprovedGrantOnceRequestLocally() = runBlocking {
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        val approvedNonce = "nonce_existing_approved_0123"
        backend.docs["ward_uid_1/$docId"] = GuardianUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            wardUid = "ward_uid_1",
            actionSummaryAr = "sumAr",
            actionSummaryEn = "sumEn",
            targetLabelAr = "ar",
            targetLabelEn = "en",
            status = UnlockRequestStatus.APPROVED,
            requestedAt = nowTrustedMs - 1_000L,
            updatedAt = nowTrustedMs,
            decidedBy = "Parent",
            decidedAt = nowTrustedMs,
            resolutionType = UnlockResolutionType.GRANT_ONCE,
            grantNonce = approvedNonce,
            grantDurationMs = 3_600_000L
        ).toMap().toMutableMap()

        val res = newRepo().submitUnlockRequest(LockTargetIds.WEB_INCOGNITO, "ar", "en", "sumAr", "sumEn")

        assertTrue(res.isSuccess)
        assertTrue(grantStore.hasValidReadyGrant(LockTargetIds.WEB_INCOGNITO, nowTrustedMs, true, nowElapsedMs))
        assertEquals(approvedNonce, grantStore.getState(LockTargetIds.WEB_INCOGNITO)?.grantNonce)
    }

    @Test
    fun resolveAndCancelRejectConflictingNonPendingStatus() = runBlocking {
        val repo = newRepo()
        val docId = UnlockRequestDocId.forTarget(LockTargetIds.WEB_INCOGNITO)
        assertTrue(repo.submitUnlockRequest(LockTargetIds.WEB_INCOGNITO, "ar", "en", "sumAr", "sumEn").isSuccess)
        assertTrue(repo.cancelUnlockRequest(LockTargetIds.WEB_INCOGNITO).isSuccess)

        activeUid = "guardian_uid_1"
        val approveCancelled = repo.resolveUnlockRequest(
            wardUid = "ward_uid_1",
            targetId = LockTargetIds.WEB_INCOGNITO,
            approve = true,
            removeLock = false
        )
        assertTrue(approveCancelled.isFailure)
        assertEquals(UnlockRequestStatus.CANCELLED, backend.getRequest("ward_uid_1", docId)?.status)
    }

    @Test
    fun submitUnlockRequestSucceedsWhenGuardianUidPresentEvenIfIsSupervisedFalse() = runBlocking {
        policy = policy.copy(isSupervised = false, guardianUid = "guardian_uid_1")
        val res = newRepo().submitUnlockRequest(
            targetId = LockTargetIds.WEB_INCOGNITO,
            targetLabelAr = "التصفح الخفي",
            targetLabelEn = "Incognito",
            actionSummaryAr = "تعطيل",
            actionSummaryEn = "Disable"
        )
        assertTrue("Expected unlock submission to work under effective supervision", res.isSuccess)
        assertEquals(UnlockRequestStatus.PENDING, res.getOrNull()?.status)
    }
}
