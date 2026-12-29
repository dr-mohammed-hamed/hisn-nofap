package com.drmohammed.antiporn.pageshield.rules

import com.drmohammed.antiporn.pageshield.registry.ActivityClassStrategy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class PageShieldRuleStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        PageShieldRuleStore.resetForTesting()
    }

    private fun generateEd25519KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun buildSignedEnvelope(
        keyPair: KeyPair,
        rulesVersion: Int,
        minAppVersionCode: Int = 68,
        activityName: String = "RemoteReelActivity"
    ): String {
        val payloadJson = """
            {
              "schemaVersion": 1,
              "rulesVersion": $rulesVersion,
              "minAppVersionCode": $minAppVersionCode,
              "pages": {
                "youtube_shorts": {
                  "type": "activity",
                  "targetClassNames": ["$activityName"]
                }
              }
            }
        """.trimIndent()
        val payloadB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keyPair.private)
        signer.update(payloadB64.toByteArray(Charsets.UTF_8))
        val sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())
        return """
            {
              "schemaVersion": 1,
              "rulesVersion": $rulesVersion,
              "generatedAtUtc": "2026-12-29T00:00:00Z",
              "payloadB64": "$payloadB64",
              "signatureB64": "$sigB64"
            }
        """.trimIndent()
    }

    private fun publicKeyB64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    @Test
    fun validSignedEnvelope_isAcceptedAndCached() {
        val kp = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "pageshield/rules_cache.json")
        val envelope = buildSignedEnvelope(kp, rulesVersion = 2)

        val applied = PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = envelope,
            publicKeyB64 = publicKeyB64(kp),
            currentAppVersionCode = 68
        )

        assertTrue(applied)
        assertTrue(cacheFile.exists())
        assertEquals(2, PageShieldRuleStore.currentRulesVersion())
        assertEquals(RuleSourceTier.REMOTE_CACHED, PageShieldRuleStore.currentSourceTier())
        val fallback = ActivityClassStrategy(setOf("FallbackActivity"))
        val resolved = PageShieldRuleStore.resolveStrategy("youtube_shorts", fallback)
        assertTrue(resolved !== fallback)
    }

    @Test
    fun tamperedPayload_isRejected() {
        val kp = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "rules_cache.json")
        val envelope = buildSignedEnvelope(kp, rulesVersion = 2)
        val tampered = envelope.replace(""""payloadB64": """", """"payloadB64": "A""")

        val applied = PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = tampered,
            publicKeyB64 = publicKeyB64(kp),
            currentAppVersionCode = 68
        )

        assertFalse(applied)
        assertFalse(cacheFile.exists())
        assertEquals(0, PageShieldRuleStore.currentRulesVersion())
    }

    @Test
    fun wrongPublicKey_isRejected() {
        val kp1 = generateEd25519KeyPair()
        val kp2 = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "rules_cache.json")
        val envelope = buildSignedEnvelope(kp1, rulesVersion = 2)

        val applied = PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = envelope,
            publicKeyB64 = publicKeyB64(kp2),
            currentAppVersionCode = 68
        )

        assertFalse(applied)
        assertFalse(cacheFile.exists())
    }

    @Test
    fun rollbackVersion_isRejected() {
        val kp = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "rules_cache.json")
        val v2 = buildSignedEnvelope(kp, rulesVersion = 2)
        val v1 = buildSignedEnvelope(kp, rulesVersion = 1)

        assertTrue(
            PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
                cacheFile = cacheFile,
                rawEnvelopeJson = v2,
                publicKeyB64 = publicKeyB64(kp),
                currentAppVersionCode = 68
            )
        )
        assertFalse(
            PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
                cacheFile = cacheFile,
                rawEnvelopeJson = v1,
                publicKeyB64 = publicKeyB64(kp),
                currentAppVersionCode = 68
            )
        )
        assertEquals(2, PageShieldRuleStore.currentRulesVersion())
    }

    @Test
    fun incompatibleMinAppVersion_isRejected() {
        val kp = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "rules_cache.json")
        val envelope = buildSignedEnvelope(kp, rulesVersion = 2, minAppVersionCode = 999)

        val applied = PageShieldRuleStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = envelope,
            publicKeyB64 = publicKeyB64(kp),
            currentAppVersionCode = 68
        )

        assertFalse(applied)
        assertFalse(cacheFile.exists())
    }
}
