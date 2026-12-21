package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Calendar
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class LockHmacSignerTest {

    private lateinit var prefs: GateTestSharedPreferences
    private lateinit var signer: JvmHmacSha256LockPayloadSigner
    private val tamperMessages = mutableListOf<String>()

    /**
     * Pure-JVM HmacSHA256 signer enforcing the exact [AndroidKeyStoreLockHmacSigner] verification
     * contract: constant-time digest comparison and blank/null MAC treated as [TAMPERED].
     */
    private class JvmHmacSha256LockPayloadSigner(secret: String = "hisn-test-hmac-secret-key") : LockPayloadSigner {
        private val key = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")

        override fun sign(payload: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(key)
            val digest = mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }

        override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult {
            val actual = sign(payload)
            if (expectedMac.isNullOrBlank()) return LockPayloadSigner.VerificationResult.TAMPERED
            val a = actual.toByteArray(StandardCharsets.UTF_8)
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
        signer = JvmHmacSha256LockPayloadSigner()
        tamperMessages.clear()
    }

    private fun createRegistry(
        targetPrefs: GateTestSharedPreferences = prefs,
        payloadSigner: LockPayloadSigner = signer
    ): OptionLockRegistry = OptionLockRegistry(
        prefs = targetPrefs,
        trustedTimeProvider = { 1_750_000_000_000L },
        isTrustedTimeProvider = { true },
        elapsedRealtimeProvider = { 50_000L },
        signer = payloadSigner,
        onTamperDetected = { tamperMessages.add(it) }
    )

    @Test
    fun signerContract_validTamperedAndStrippedMac_andJvmKeyStoreDegradation() {
        val payload = """{"opt:web_dns":{"locks":["qr_code"],"mode":"and"}}"""
        val mac = signer.sign(payload)

        assertEquals(LockPayloadSigner.VerificationResult.VALID, signer.verify(payload, mac))
        assertEquals(LockPayloadSigner.VerificationResult.TAMPERED, signer.verify("$payload ", mac))
        assertEquals(LockPayloadSigner.VerificationResult.TAMPERED, signer.verify(payload, "invalid-mac"))
        assertEquals(LockPayloadSigner.VerificationResult.TAMPERED, signer.verify(payload, null))
        assertEquals(LockPayloadSigner.VerificationResult.TAMPERED, signer.verify(payload, ""))
        assertEquals(LockPayloadSigner.VerificationResult.TAMPERED, signer.verify(payload, "   "))

        assertNull(NoOpLockPayloadSigner.sign(payload))
        assertEquals(LockPayloadSigner.VerificationResult.UNAVAILABLE, NoOpLockPayloadSigner.verify(payload, mac))

        // On plain JVM without AndroidKeyStore, AndroidKeyStoreLockHmacSigner degrades gracefully
        val ksSigner = AndroidKeyStoreLockHmacSigner("test_alias_jvm")
        assertNull(ksSigner.sign(payload))
        assertEquals(LockPayloadSigner.VerificationResult.UNAVAILABLE, ksSigner.verify(payload, mac))
    }

    @Test
    fun validMac_reloadsRulesWithoutTamperEvents() {
        val reg1 = createRegistry()
        val rule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.QR_CODE, SelfControlLockType.CHARGER),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )
        assertTrue(reg1.setRule(LockTargetIds.WEB_DNS, rule))

        val savedJson = prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, null)
        val savedMac = prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, null)
        assertNotNull(savedJson)
        assertNotNull(savedMac)
        assertEquals(LockPayloadSigner.VerificationResult.VALID, signer.verify(savedJson!!, savedMac))

        val reg2 = createRegistry()
        assertEquals(rule, reg2.getRule(LockTargetIds.WEB_DNS))
        assertTrue(tamperMessages.isEmpty())
    }

    @Test
    fun tamperedPayload_detectsTamperAndRestoresVerifiedShadowBackup() {
        val reg1 = createRegistry()
        val expectedRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.QR_CODE, SelfControlLockType.RANDOM_SECRET_CODE),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )
        assertTrue(reg1.setRule(LockTargetIds.CURFEW_MASTER, expectedRule))
        val originalJson = prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, null)
        val originalMac = prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, null)

        // Attacker edits primary JSON to wipe rules without updating HMAC
        prefs.edit().putString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, "{}").commit()

        val reg2 = createRegistry()
        assertEquals(setOf(LockTargetIds.CURFEW_MASTER), reg2.getAllLockedTargetIds())
        assertEquals(expectedRule, reg2.getRule(LockTargetIds.CURFEW_MASTER))
        assertEquals(1, tamperMessages.size)
        // Primary storage was healed back to the verified backup
        assertEquals(originalJson, prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, null))
        assertEquals(originalMac, prefs.getString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, null))
    }

    @Test
    fun strippedNullOrBlankMac_whenSignerOperational_returnsTamperedAndRestoresBackup() {
        val reg1 = createRegistry()
        val expectedRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.NFC_TAG),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        assertTrue(reg1.setRule(LockTargetIds.WEB_SITE_RULES, expectedRule))

        // Case 1: Attacker removes HMAC key and empties primary JSON
        prefs.edit()
            .putString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, "{}")
            .remove(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC)
            .commit()

        val regAfterStrip = createRegistry()
        assertEquals(setOf(LockTargetIds.WEB_SITE_RULES), regAfterStrip.getAllLockedTargetIds())
        assertEquals(expectedRule, regAfterStrip.getRule(LockTargetIds.WEB_SITE_RULES))
        assertEquals(1, tamperMessages.size)

        // Case 2: Attacker writes blank whitespace MAC
        prefs.edit()
            .putString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, "{}")
            .putString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, "   ")
            .commit()

        val regAfterBlank = createRegistry()
        assertEquals(setOf(LockTargetIds.WEB_SITE_RULES), regAfterBlank.getAllLockedTargetIds())
        assertEquals(expectedRule, regAfterBlank.getRule(LockTargetIds.WEB_SITE_RULES))
        assertEquals(2, tamperMessages.size)
    }

    @Test
    fun corruptJson_triggersShadowBackupRecoveryInsteadOfEmptyMapFailOpen() {
        val reg1 = createRegistry()
        val expectedRule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.QR_CODE),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )
        assertTrue(reg1.setRule(LockTargetIds.FORTRESS_EARLY_UNLOCK, expectedRule))

        // Corrupt primary JSON with a matching MAC to directly exercise deserializeStrict == null recovery path
        val corruptJson = "{this-is-not-valid-json"
        prefs.edit()
            .putString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, corruptJson)
            .putString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, signer.sign(corruptJson))
            .commit()

        val reg2 = createRegistry()
        assertEquals(setOf(LockTargetIds.FORTRESS_EARLY_UNLOCK), reg2.getAllLockedTargetIds())
        assertEquals(expectedRule, reg2.getRule(LockTargetIds.FORTRESS_EARLY_UNLOCK))
        assertEquals(1, tamperMessages.size)
        assertTrue(tamperMessages.first().contains("Corrupt JSON"))
    }

    @Test
    fun serialize_isDeterministicRegardlessOfInsertionOrder() {
        val prefsA = GateTestSharedPreferences()
        val prefsB = GateTestSharedPreferences()
        val regA = createRegistry(targetPrefs = prefsA)
        val regB = createRegistry(targetPrefs = prefsB)

        val ruleWeb = TargetLockRule(
            activeLocks = linkedSetOf(SelfControlLockType.QR_CODE, SelfControlLockType.CHARGER, SelfControlLockType.WILLPOWER_WINDOW),
            combinationMode = LockCombinationMode.ALL_REQUIRED,
            customWillpowerConfig = WillpowerWindowConfig(
                allowedDays = linkedSetOf(Calendar.FRIDAY, Calendar.MONDAY, Calendar.WEDNESDAY),
                startMinuteOfDay = 8 * 60,
                endMinuteOfDay = 9 * 60
            )
        )
        val ruleWebReordered = TargetLockRule(
            activeLocks = linkedSetOf(SelfControlLockType.WILLPOWER_WINDOW, SelfControlLockType.CHARGER, SelfControlLockType.QR_CODE),
            combinationMode = LockCombinationMode.ALL_REQUIRED,
            customWillpowerConfig = WillpowerWindowConfig(
                allowedDays = linkedSetOf(Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.FRIDAY),
                startMinuteOfDay = 8 * 60,
                endMinuteOfDay = 9 * 60
            )
        )
        val ruleCurfew = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.NFC_TAG),
            combinationMode = LockCombinationMode.ANY_ONE
        )
        val rulePage = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.RANDOM_SECRET_CODE),
            combinationMode = LockCombinationMode.ALL_REQUIRED
        )

        // Insert in order A -> B -> C
        assertTrue(regA.setRule(LockTargetIds.WEB_DNS, ruleWeb))
        assertTrue(regA.setRule(LockTargetIds.CURFEW_MASTER, ruleCurfew))
        assertTrue(regA.setRule(LockTargetIds.PAGE_WEB_FILTER, rulePage))

        // Insert in reverse/shuffled order C -> A -> B with reordered lock & day sets
        assertTrue(regB.setRule(LockTargetIds.PAGE_WEB_FILTER, rulePage))
        assertTrue(regB.setRule(LockTargetIds.CURFEW_MASTER, ruleCurfew))
        assertTrue(regB.setRule(LockTargetIds.WEB_DNS, ruleWebReordered))

        val jsonA = prefsA.getString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, null)
        val jsonB = prefsB.getString(OptionLockRegistry.KEY_OPTION_LOCKS_JSON, null)
        val macA = prefsA.getString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, null)
        val macB = prefsB.getString(OptionLockRegistry.KEY_OPTION_LOCKS_HMAC, null)

        assertNotNull(jsonA)
        assertEquals(jsonA, jsonB)
        assertEquals(macA, macB)
    }
}
