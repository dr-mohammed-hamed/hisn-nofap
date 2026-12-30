package com.drmohammed.antiporn.core.policy

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FreezeCatalogStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        FreezeCatalogStore.resetForTesting()
    }

    @Test
    fun parsePayload_parsesValidBundledAssetFormatAndSkipsInvalidPackages() {
        val raw = """
            {
              "schemaVersion": 1,
              "catalogVersion": 2,
              "minAppVersionCode": 1,
              "apps": [
                {
                  "packageName": "com.dubox.drive",
                  "displayName": "TeraBox",
                  "nameAr": "تيرابوكس",
                  "aliases": ["terabox", "تيرا بوكس"],
                  "categoryId": "high_risk_platforms",
                  "reasonShort": "مشاركة ملفات",
                  "reasonShortEn": "File sharing"
                },
                {
                  "packageName": "invalid_pkg",
                  "displayName": "Broken",
                  "categoryId": "vpn"
                },
                {
                  "packageName": "com.null.name",
                  "displayName": null,
                  "categoryId": "vpn"
                }
              ]
            }
        """.trimIndent()

        val parsed = FreezeCatalogParser.parsePayload(raw, FreezeCatalogSourceTier.BUNDLED_ASSET)
        assertNotNull(parsed)
        assertEquals(2, parsed?.catalogVersion)
        assertEquals(1, parsed?.entries?.size)
        assertEquals("com.dubox.drive", parsed?.entries?.first()?.packageName)
        assertEquals("تيرابوكس", parsed?.entries?.first()?.nameAr)
        assertEquals("File sharing", parsed?.entries?.first()?.reasonShortEn)
        assertEquals(setOf("com.dubox.drive"), parsed?.packagesByCategory?.get("high_risk_platforms"))
    }

    @Test
    fun parsePayload_rejectsOverflowedOrNonIntegerMinAppVersionCode() {
        val overflowed = """
            {"schemaVersion": 1, "catalogVersion": 2, "minAppVersionCode": 4294967297,
             "apps": [{"packageName": "com.dubox.drive", "displayName": "TeraBox"}]}
        """.trimIndent()
        val floatVer = """
            {"schemaVersion": 1, "catalogVersion": 2, "minAppVersionCode": 1.9,
             "apps": [{"packageName": "com.dubox.drive", "displayName": "TeraBox"}]}
        """.trimIndent()
        assertNull(FreezeCatalogParser.parsePayload(overflowed, FreezeCatalogSourceTier.BUNDLED_ASSET))
        assertNull(FreezeCatalogParser.parsePayload(floatVer, FreezeCatalogSourceTier.BUNDLED_ASSET))
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_rejectsInvalidSignatureAndBlankKey() {
        val keyPair = generateEd25519KeyPair()
        val otherPair = generateEd25519KeyPair()
        val envelope = signPayload(
            payloadJson = validPayload(catalogVersion = 2),
            catalogVersion = 2,
            privateKey = otherPair.private
        )
        val cacheFile = File(tempFolder.root, "freeze_catalog_cache.json")

        assertEquals(
            FreezeCatalogApplyResult.REJECTED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(
                cacheFile = cacheFile,
                rawEnvelopeJson = envelope,
                publicKeyB64 = encodePublicKeyB64(keyPair.public.encoded),
                currentAppVersionCode = 69
            )
        )
        assertEquals(
            FreezeCatalogApplyResult.REJECTED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(
                cacheFile = cacheFile,
                rawEnvelopeJson = envelope,
                publicKeyB64 = "   ",
                currentAppVersionCode = 69
            )
        )
        assertFalse(cacheFile.exists())
        assertNull(FreezeCatalogStore.activeCatalog())
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_rejectsEnvelopePayloadVersionMismatchAndWrongDomain() {
        val keyPair = generateEd25519KeyPair()
        val pubB64 = encodePublicKeyB64(keyPair.public.encoded)
        val cacheFile = File(tempFolder.root, "freeze_catalog_cache.json")

        val mismatch = signPayload(
            payloadJson = validPayload(catalogVersion = 2),
            catalogVersion = 9,
            privateKey = keyPair.private
        )
        assertEquals(
            FreezeCatalogApplyResult.REJECTED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, mismatch, pubB64, 69)
        )

        val wrongDomain = signPayload(
            payloadJson = validPayload(catalogVersion = 2),
            catalogVersion = 2,
            privateKey = keyPair.private,
            domainPrefix = ""
        )
        assertEquals(
            FreezeCatalogApplyResult.REJECTED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, wrongDomain, pubB64, 69)
        )
        assertFalse(cacheFile.exists())
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_rejectsRollbackIncludingColdStartAndMarksSameVersionUnchanged() {
        val keyPair = generateEd25519KeyPair()
        val pubB64 = encodePublicKeyB64(keyPair.public.encoded)
        val cacheFile = File(tempFolder.root, "freeze_catalog_cache.json")
        val envV5 = signPayload(validPayload(catalogVersion = 5), 5, keyPair.private)
        val envV4 = signPayload(validPayload(catalogVersion = 4), 4, keyPair.private)

        assertEquals(
            FreezeCatalogApplyResult.APPLIED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, envV5, pubB64, 69)
        )
        assertEquals(5, FreezeCatalogStore.currentCatalogVersion())

        // Same version returns UNCHANGED without rewriting
        assertEquals(
            FreezeCatalogApplyResult.UNCHANGED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, envV5, pubB64, 69)
        )

        // Simulate cold start before initialize(): memory cleared, disk still holds v5
        FreezeCatalogStore.resetForTesting()
        assertEquals(
            FreezeCatalogApplyResult.REJECTED,
            FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, envV4, pubB64, 69)
        )
        assertTrue(cacheFile.readText(Charsets.UTF_8).contains("\"catalogVersion\":5"))
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_rejectsHigherMinAppVersionCode() {
        val keyPair = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "freeze_catalog_cache.json")
        val envelope = signPayload(
            payloadJson = validPayload(catalogVersion = 3, minAppVersionCode = 999),
            catalogVersion = 3,
            privateKey = keyPair.private
        )

        val result = FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = envelope,
            publicKeyB64 = encodePublicKeyB64(keyPair.public.encoded),
            currentAppVersionCode = 69
        )
        assertEquals(FreezeCatalogApplyResult.REJECTED, result)
        assertNull(FreezeCatalogStore.activeCatalog())
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_appliesValidSignedEnvelopeAndPersistsCache() {
        val keyPair = generateEd25519KeyPair()
        val cacheFile = File(tempFolder.root, "policy/freeze_catalog_cache.json")
        val envelope = signPayload(
            payloadJson = validPayload(catalogVersion = 7, minAppVersionCode = 1),
            catalogVersion = 7,
            privateKey = keyPair.private
        )

        val result = FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(
            cacheFile = cacheFile,
            rawEnvelopeJson = envelope,
            publicKeyB64 = encodePublicKeyB64(keyPair.public.encoded),
            currentAppVersionCode = 69
        )
        assertEquals(FreezeCatalogApplyResult.APPLIED, result)
        assertTrue(cacheFile.exists())
        assertEquals(7, FreezeCatalogStore.currentCatalogVersion())
        assertEquals(FreezeCatalogSourceTier.REMOTE_CACHED, FreezeCatalogStore.currentSourceTier())
        assertEquals(1, FreezeCatalogStore.activeCatalog()?.entries?.size)
    }

    @Test
    fun verifyAndApplyRemoteEnvelopeToFile_concurrentAppliesNeverRollbackHighestVersion() {
        val keyPair = generateEd25519KeyPair()
        val pubB64 = encodePublicKeyB64(keyPair.public.encoded)
        val cacheFile = File(tempFolder.root, "policy/freeze_catalog_cache.json")
        val envelopes = (1..10).map { v ->
            signPayload(validPayload(catalogVersion = v), v, keyPair.private)
        }
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(1)
        try {
            val futures = envelopes.map { env ->
                pool.submit {
                    latch.await()
                    FreezeCatalogStore.verifyAndApplyRemoteEnvelopeToFile(cacheFile, env, pubB64, 69)
                }
            }
            latch.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(10, FreezeCatalogStore.currentCatalogVersion())
            assertTrue(cacheFile.exists())
        } finally {
            pool.shutdownNow()
        }
    }

    private fun validPayload(catalogVersion: Int, minAppVersionCode: Int = 1): String = """
        {
          "schemaVersion": 1,
          "catalogVersion": $catalogVersion,
          "minAppVersionCode": $minAppVersionCode,
          "apps": [
            {
              "packageName": "com.dubox.drive",
              "displayName": "TeraBox",
              "nameAr": "تيرابوكس",
              "aliases": ["terabox", "تيرا بوكس"],
              "categoryId": "high_risk_platforms"
            }
          ]
        }
    """.trimIndent()

    private fun generateEd25519KeyPair() =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun encodePublicKeyB64(encoded: ByteArray): String =
        Base64.getEncoder().encodeToString(encoded)

    private fun toBase64UrlNoPadding(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun signPayload(
        payloadJson: String,
        catalogVersion: Int,
        privateKey: java.security.PrivateKey,
        domainPrefix: String = FreezeCatalogStore.SIGNATURE_DOMAIN_PREFIX
    ): String {
        val payloadB64 = toBase64UrlNoPadding(payloadJson.toByteArray(Charsets.UTF_8))
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(privateKey)
            update((domainPrefix + payloadB64).toByteArray(Charsets.UTF_8))
        }.sign()
        return JSONObject().apply {
            put("schemaVersion", 1)
            put("catalogVersion", catalogVersion)
            put("payloadB64", payloadB64)
            put("signatureB64", toBase64UrlNoPadding(sig))
        }.toString()
    }
}
