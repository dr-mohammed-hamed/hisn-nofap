package com.drmohammed.antiporn.plus

import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.data.PlusKeyValueStore
import com.drmohammed.antiporn.plus.data.TokenVerificationResult
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class PlusEntitlementStoreTest {

    private class FakeKeyValueStore(var failCommits: Boolean = false) : PlusKeyValueStore {
        private val strings = mutableMapOf<String, String>()
        private val booleans = mutableMapOf<String, Boolean>()
        private val longs = mutableMapOf<String, Long>()
        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String?) {
            if (value == null) strings.remove(key) else strings[key] = value
        }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
        override fun putLong(key: String, value: Long) { longs[key] = value }
        override fun commitBatch(entries: Map<String, Any?>): Boolean {
            if (failCommits) return false
            return super.commitBatch(entries)
        }
    }

    private fun generateEd25519KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun signToken(
        keyPair: KeyPair,
        installId: String,
        issuedAtMs: Long,
        expiresAtMs: Long,
        tier: String = "plus",
        version: Int = 1,
        licenseId: String = "lic_1",
        epoch: Int = 1,
        planId: String = "quarterly_150"
    ): String {
        val payloadJson =
            """{"v":$version,"tier":"$tier","sub":"$installId","lid":"$licenseId","plan":"$planId","iat":$issuedAtMs,"exp":$expiresAtMs,"epoch":$epoch}"""
        val payloadB64Url = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(keyPair.private)
            update(payloadB64Url.toByteArray(Charsets.UTF_8))
        }.sign()
        val sigB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
        return "$payloadB64Url.$sigB64Url"
    }

    private fun spkiB64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    @Test
    fun `valid token activates Plus, enters 3-day grace after exp, and reverts to Free past grace`() = runBlocking {
        val kp = generateEd25519KeyPair()
        val kv = FakeKeyValueStore()
        val baseTime = 1_700_000_000_000L
        val expTime = baseTime + 10L * PlusEntitlementStore.DAY_MS
        var now = baseTime

        val store = PlusEntitlementStore(
            kvStore = kv,
            localInstallIdProvider = { "install-abc" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val token = signToken(kp, "install-abc", baseTime, expTime)
        val saved = store.saveVerifiedToken(token)
        assertTrue(saved is TokenVerificationResult.Valid)
        val activeState = store.currentSnapshot().state as PlusEntitlementState.Active
        assertFalse(activeState.inGracePeriod)
        assertEquals(10, activeState.daysRemaining)
        assertTrue(store.isPlusActiveNow())

        // 2 days past expiry -> still active in grace period
        now = expTime + 2L * PlusEntitlementStore.DAY_MS
        val graceState = store.currentSnapshot().state as PlusEntitlementState.Active
        assertTrue(graceState.inGracePeriod)
        assertEquals(0, graceState.daysRemaining)

        // 3 days + 1ms past expiry -> reverted to Free
        now = expTime + PlusEntitlementStore.GRACE_PERIOD_MS + 1L
        assertEquals(PlusEntitlementState.Free, store.currentSnapshot().state)
        assertFalse(store.isPlusActiveNow())
    }

    @Test
    fun `rejects wrong installId, tampered signature, wrong tier, and wrong version`() {
        val kp = generateEd25519KeyPair()
        val wrongKp = generateEd25519KeyPair()
        val now = 1_700_000_000_000L
        val exp = now + 30L * PlusEntitlementStore.DAY_MS

        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "local-device" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val wrongInstall = signToken(kp, "other-device", now, exp)
        assertTrue(store.verifyToken(wrongInstall) is TokenVerificationResult.Invalid)

        val wrongSig = signToken(wrongKp, "local-device", now, exp)
        assertTrue(store.verifyToken(wrongSig) is TokenVerificationResult.Invalid)

        val wrongTier = signToken(kp, "local-device", now, exp, tier = "free")
        assertTrue(store.verifyToken(wrongTier) is TokenVerificationResult.Invalid)

        val wrongVersion = signToken(kp, "local-device", now, exp, version = 2)
        assertTrue(store.verifyToken(wrongVersion) is TokenVerificationResult.Invalid)
    }

    @Test
    fun `fails closed when public key is blank`() {
        val kp = generateEd25519KeyPair()
        val now = 1_700_000_000_000L
        val exp = now + 30L * PlusEntitlementStore.DAY_MS

        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "local-device" },
            nowMsProvider = { now },
            publicKeyB64Provider = { "   " }
        )

        val validToken = signToken(kp, "local-device", now, exp)
        val result = store.verifyToken(validToken)
        assertTrue(result is TokenVerificationResult.Invalid)
        assertEquals("missing_public_key", (result as TokenVerificationResult.Invalid).reason)
    }

    @Test
    fun `rejects token when expiresAtMs is not after issuedAtMs`() {
        val kp = generateEd25519KeyPair()
        val now = 1_700_000_000_000L

        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "local-device" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val equalWindow = signToken(kp, "local-device", issuedAtMs = now, expiresAtMs = now)
        val equalResult = store.verifyToken(equalWindow)
        assertTrue(equalResult is TokenVerificationResult.Invalid)
        assertEquals("invalid_window", (equalResult as TokenVerificationResult.Invalid).reason)

        val reversedWindow = signToken(kp, "local-device", issuedAtMs = now, expiresAtMs = now - 1_000L)
        val reversedResult = store.verifyToken(reversedWindow)
        assertTrue(reversedResult is TokenVerificationResult.Invalid)
        assertEquals("invalid_window", (reversedResult as TokenVerificationResult.Invalid).reason)
    }

    @Test
    fun `caches verified Ed25519 signature and invalidates when token changes`() = runBlocking {
        val kp = generateEd25519KeyPair()
        val wrongKp = generateEd25519KeyPair()
        val baseTime = 1_700_000_000_000L
        val expTime = baseTime + 5L * PlusEntitlementStore.DAY_MS
        var now = baseTime

        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "install-cache" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val token1 = signToken(kp, "install-cache", baseTime, expTime)
        assertTrue(store.saveVerifiedToken(token1) is TokenVerificationResult.Valid)
        val verificationsAfterSave = store.signatureVerificationCountForTest
        assertEquals(1, verificationsAfterSave)

        // Repeated hot reads reuse cached signature verification
        assertTrue(store.isPlusActiveNow())
        assertEquals(token1, store.getActiveTokenForApi())
        assertEquals(verificationsAfterSave, store.signatureVerificationCountForTest)

        // Advancing time past grace invalidates entitlement without re-running ECC math
        now = expTime + PlusEntitlementStore.GRACE_PERIOD_MS + 1L
        assertFalse(store.isPlusActiveNow())
        assertEquals(verificationsAfterSave, store.signatureVerificationCountForTest)

        // Changing token forces re-verification (invalid token rejected, valid new token accepted)
        now = baseTime
        val badToken = signToken(wrongKp, "install-cache", baseTime, expTime + PlusEntitlementStore.DAY_MS)
        assertTrue(store.verifyToken(badToken) is TokenVerificationResult.Invalid)
        assertEquals(verificationsAfterSave + 1, store.signatureVerificationCountForTest)

        val token2 = signToken(kp, "install-cache", baseTime + 1_000L, expTime + PlusEntitlementStore.DAY_MS)
        assertTrue(store.saveVerifiedToken(token2) is TokenVerificationResult.Valid)
        assertEquals(verificationsAfterSave + 2, store.signatureVerificationCountForTest)
        assertEquals(token2, store.getActiveTokenForApi())
        assertEquals(verificationsAfterSave + 2, store.signatureVerificationCountForTest)
    }

    @Test
    fun unwelcomedActivation_showsOncePerLicenseEpochPersistsAndSkipsGracePeriod() = runBlocking {
        val kp = generateEd25519KeyPair()
        val baseTime = 1_750_000_000_000L
        val expTime = baseTime + 90L * PlusEntitlementStore.DAY_MS
        var now = baseTime
        val kv = FakeKeyValueStore()
        val store = PlusEntitlementStore(
            kvStore = kv,
            localInstallIdProvider = { "install-welcome" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        assertNull(store.getUnwelcomedActiveEntitlement())

        val tokenLic1Epoch1 = signToken(kp, "install-welcome", baseTime, expTime, licenseId = "lic_1", epoch = 1)
        assertTrue(store.saveVerifiedToken(tokenLic1Epoch1) is TokenVerificationResult.Valid)

        val unwelcomed = store.getUnwelcomedActiveEntitlement()
        assertNotNull(unwelcomed)
        val payload = requireNotNull(unwelcomed).payload

        // Commit failure returns false and keeps activation unwelcomed
        kv.failCommits = true
        assertFalse(store.markActivationWelcomed(payload.licenseId, payload.epoch))
        assertNotNull(store.getUnwelcomedActiveEntitlement())

        // Successful commit persists across store reload
        kv.failCommits = false
        assertTrue(store.markActivationWelcomed(payload.licenseId, payload.epoch))
        assertNull(store.getUnwelcomedActiveEntitlement())

        val reloaded = PlusEntitlementStore(
            kvStore = kv,
            localInstallIdProvider = { "install-welcome" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )
        assertNull(reloaded.getUnwelcomedActiveEntitlement())

        // Epoch bump surfaces welcome once again
        val tokenLic1Epoch2 = signToken(kp, "install-welcome", baseTime, expTime + PlusEntitlementStore.DAY_MS, licenseId = "lic_1", epoch = 2)
        assertTrue(reloaded.saveVerifiedToken(tokenLic1Epoch2) is TokenVerificationResult.Valid)
        val unwelcomedEpoch2 = reloaded.getUnwelcomedActiveEntitlement()
        assertNotNull(unwelcomedEpoch2)
        assertTrue(reloaded.markActivationWelcomed("lic_1", 2))
        assertNull(reloaded.getUnwelcomedActiveEntitlement())

        // Brand-new licenseId surfaces welcome once again
        val tokenLic2 = signToken(kp, "install-welcome", baseTime, expTime + 2 * PlusEntitlementStore.DAY_MS, licenseId = "lic_2", epoch = 1)
        assertTrue(reloaded.saveVerifiedToken(tokenLic2) is TokenVerificationResult.Valid)
        assertNotNull(reloaded.getUnwelcomedActiveEntitlement())
        assertTrue(reloaded.markActivationWelcomed("lic_2", 1))
        assertNull(reloaded.getUnwelcomedActiveEntitlement())

        // Grace period should never trigger welcome sheet even if not previously welcomed
        val storeGrace = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "install-welcome" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )
        assertTrue(storeGrace.saveVerifiedToken(tokenLic1Epoch1) is TokenVerificationResult.Valid)
        now = expTime + PlusEntitlementStore.DAY_MS
        assertNull(storeGrace.getUnwelcomedActiveEntitlement())
    }

    @Test
    fun `trial_48h token has zero grace period and expires at 48h`() = runBlocking {
        val kp = generateEd25519KeyPair()
        val baseTime = 1_750_000_000_000L
        val expTime = baseTime + 48L * PlusEntitlementStore.HOUR_MS
        var now = baseTime
        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "install-trial" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val token = signToken(kp, "install-trial", baseTime, expTime, licenseId = "trl_1", planId = "trial_48h")
        assertTrue(store.saveVerifiedToken(token) is TokenVerificationResult.Valid)

        val active = store.currentSnapshot().state as PlusEntitlementState.Active
        assertTrue(active.isTrial)
        assertFalse(active.isProvisionalPending)
        assertEquals(48, active.hoursRemaining)

        // Exact expiry boundary is still valid; 1ms past expiry immediately reverts to Free (0 grace)
        now = expTime
        assertTrue(store.isPlusActiveNow())
        now = expTime + 1L
        assertFalse(store.isPlusActiveNow())
        assertEquals(PlusEntitlementState.Free, store.currentSnapshot().state)
    }

    @Test
    fun `pending_12h token has zero grace period and expires at 12h`() = runBlocking {
        val kp = generateEd25519KeyPair()
        val baseTime = 1_750_000_000_000L
        val expTime = baseTime + 12L * PlusEntitlementStore.HOUR_MS
        var now = baseTime
        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { "install-pending" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val token = signToken(kp, "install-pending", baseTime, expTime, licenseId = "prv_1", planId = "pending_12h")
        assertTrue(store.saveVerifiedToken(token) is TokenVerificationResult.Valid)

        val active = store.currentSnapshot().state as PlusEntitlementState.Active
        assertTrue(active.isProvisionalPending)
        assertFalse(active.isTrial)
        assertEquals(12, active.hoursRemaining)

        now = expTime + 1L
        assertFalse(store.isPlusActiveNow())
        assertEquals(PlusEntitlementState.Free, store.currentSnapshot().state)
    }

    @Test
    fun `expired trial sets trialJustExpired true until dismissed`() = runBlocking {
        val kp = generateEd25519KeyPair()
        val baseTime = 1_750_000_000_000L
        val expTime = baseTime + 48L * PlusEntitlementStore.HOUR_MS
        var now = baseTime
        val kv = FakeKeyValueStore()
        val store = PlusEntitlementStore(
            kvStore = kv,
            localInstallIdProvider = { "install-trial-exp" },
            nowMsProvider = { now },
            publicKeyB64Provider = { spkiB64(kp) }
        )

        val token = signToken(kp, "install-trial-exp", baseTime, expTime, licenseId = "trl_2", planId = "trial_48h")
        assertTrue(store.saveVerifiedToken(token) is TokenVerificationResult.Valid)
        assertFalse(store.currentSnapshot().trialJustExpired)

        now = expTime + 1_000L
        assertTrue(store.currentSnapshot().trialJustExpired)

        // Also remains true after token is cleared by server sync
        store.clearToken()
        assertTrue(store.currentSnapshot().trialJustExpired)

        assertTrue(store.dismissTrialExpiredPrompt())
        assertFalse(store.currentSnapshot().trialJustExpired)
    }
}
