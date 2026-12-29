package com.drmohammed.antiporn.ota

import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.ota.security.OtaIntegrityVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class OtaModelsAndVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testOtaVersionInfo_fromJson_fullValidSchema() {
        val sampleJson = """
            {
              "versionCode": 42,
              "versionName": "2.4.0",
              "minSupportedVersion": 10,
              "apkFileName": "antiporn-v2.4.0.apk",
              "downloadUrl": "https://releases.example.com/antiporn-v2.4.0.apk",
              "fileSizeBytes": 28901750,
              "sha256CertificateChecksum": "Cxi7DKn3ddcJXYIuDNXdlKN84EuKu8Bf0L0SkSPCOMk",
              "sha256ApkHash": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "releaseNotes": "Bug fixes and stability improvements",
              "releaseDate": "2026-10-29"
            }
        """.trimIndent()

        val info = OtaVersionInfo.fromJson(sampleJson)
        assertEquals(42L, info.versionCode)
        assertEquals("2.4.0", info.versionName)
        assertEquals(10L, info.minSupportedVersion)
        assertEquals("antiporn-v2.4.0.apk", info.apkFileName)
        assertEquals("https://releases.example.com/antiporn-v2.4.0.apk", info.downloadUrl)
        assertEquals(28901750L, info.fileSizeBytes)
        assertEquals("Cxi7DKn3ddcJXYIuDNXdlKN84EuKu8Bf0L0SkSPCOMk", info.sha256CertificateChecksum)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", info.sha256ApkHash)
        assertEquals("Bug fixes and stability improvements", info.releaseNotes)
        assertEquals("2026-10-29", info.releaseDate)

        assertTrue(info.isNewerThan(41L))
        assertFalse(info.isNewerThan(42L))
        assertFalse(info.isNewerThan(43L))

        assertTrue(info.isMandatoryFor(9L))
        assertFalse(info.isMandatoryFor(10L))
        assertFalse(info.isMandatoryFor(15L))
    }

    @Test
    fun testOtaVersionInfo_fromJson_missingAndNullFields() {
        val minimalJson = """
            {
              "versionCode": 5,
              "versionName": "1.0",
              "downloadUrl": "https://example.com/app.apk",
              "sha256ApkHash": null,
              "releaseNotes": ""
            }
        """.trimIndent()

        val info = OtaVersionInfo.fromJson(minimalJson)
        assertEquals(5L, info.versionCode)
        assertEquals("1.0", info.versionName)
        assertEquals(0L, info.minSupportedVersion)
        assertEquals("", info.apkFileName)
        assertEquals("https://example.com/app.apk", info.downloadUrl)
        assertEquals(0L, info.fileSizeBytes)
        assertNull(info.sha256CertificateChecksum)
        assertNull(info.sha256ApkHash)
        assertNull(info.releaseNotes)
        assertNull(info.releaseDate)
    }

    @Test
    fun testOtaVersionInfo_roundTripSerialization() {
        val original = OtaVersionInfo(
            versionCode = 100L,
            versionName = "3.0.0",
            minSupportedVersion = 50L,
            apkFileName = "release.apk",
            downloadUrl = "https://r2.dev/release.apk",
            fileSizeBytes = 1234567L,
            sha256CertificateChecksum = "CERT_HASH",
            sha256ApkHash = "APK_HASH",
            releaseNotes = "Major overhaul",
            releaseDate = "2026-11-01"
        )

        val jsonStr = original.toJson()
        val parsed = OtaVersionInfo.fromJson(jsonStr)
        assertEquals(original, parsed)
    }

    @Test
    fun testOtaUpdateState_hierarchy() {
        val info = OtaVersionInfo(1, "1.0", 1, "test.apk", "https://test.com", 1000)
        val file = File("test.apk")

        val states: List<OtaUpdateState> = listOf(
            OtaUpdateState.Idle,
            OtaUpdateState.Checking,
            OtaUpdateState.NoUpdateAvailable(1L, "1.0"),
            OtaUpdateState.UpdateAvailable(info),
            OtaUpdateState.Downloading(50, 500L, 1000L),
            OtaUpdateState.Verifying,
            OtaUpdateState.ReadyToInstall(file, info),
            OtaUpdateState.Installing,
            OtaUpdateState.PendingUserAction(android.content.Intent("test.ACTION"), "1.0", false),
            OtaUpdateState.Error("Network failure", RuntimeException("Timeout"))
        )

        assertEquals(10, states.size)
        assertTrue(states[0] is OtaUpdateState.Idle)
        assertTrue(states[4] is OtaUpdateState.Downloading)
        assertEquals(50, (states[4] as OtaUpdateState.Downloading).progressPercent)
        assertTrue(states[7] is OtaUpdateState.Installing)
    }

    @Test
    fun testComputeSha256() {
        val testFile = tempFolder.newFile("test_data.bin")
        val content = "AntiPorn Secure OTA Integrity Verifier 2026"
        testFile.writeText(content)

        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        val computedHash = OtaIntegrityVerifier.computeSha256(testFile)
        assertEquals(expectedHash, computedHash)

        // Non-existent file returns empty string
        val nonExistent = File(tempFolder.root, "does_not_exist.bin")
        assertEquals("", OtaIntegrityVerifier.computeSha256(nonExistent))
    }

    @Test
    fun `versionUrlForChannel routes stable to version json and beta to version-beta json`() {
        val stableUrl = com.drmohammed.antiporn.ota.remote.OtaRemoteSource.versionUrlForChannel(false)
        val betaUrl = com.drmohammed.antiporn.ota.remote.OtaRemoteSource.versionUrlForChannel(true)

        assertTrue("Expected stable URL to end with /version.json but was $stableUrl", stableUrl.endsWith("/version.json"))
        assertTrue("Expected beta URL to end with /version-beta.json but was $betaUrl", betaUrl.endsWith("/version-beta.json"))
    }

    @Test
    fun `areSignersTrusted supports key rotation lineage and blocks forged signers`() {
        val certA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val certB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val certC = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
        val certEvil = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"

        // Same key: A -> A
        assertTrue(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = setOf(certA),
                archiveCurrentSigners = setOf(certA),
                archiveValidLineage = setOf(certA)
            )
        )

        // First rotation: A -> [A, B]
        assertTrue(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = setOf(certA),
                archiveCurrentSigners = setOf(certB),
                archiveValidLineage = setOf(certA, certB)
            )
        )

        // Chained rotation: installed B -> archive lineage [A, B, C]
        assertTrue(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = setOf(certB),
                archiveCurrentSigners = setOf(certC),
                archiveValidLineage = setOf(certA, certB, certC)
            )
        )

        // Forged testkey attack against rotated device: installed B, attacker has [A, evil]
        assertFalse(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = setOf(certB),
                archiveCurrentSigners = setOf(certEvil),
                archiveValidLineage = setOf(certA, certEvil)
            )
        )

        // Empty signers must always fail closed
        assertFalse(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = emptySet(),
                archiveCurrentSigners = setOf(certA),
                archiveValidLineage = setOf(certA)
            )
        )
        assertFalse(
            OtaIntegrityVerifier.areSignersTrusted(
                installedCurrentSigners = setOf(certA),
                archiveCurrentSigners = emptySet(),
                archiveValidLineage = setOf(certA)
            )
        )

        // Legacy API 24-27 exact match
        assertTrue(OtaIntegrityVerifier.areLegacySignersMatching(setOf(certA), setOf(certA)))
        assertFalse(OtaIntegrityVerifier.areLegacySignersMatching(setOf(certA), setOf(certB)))
        assertFalse(OtaIntegrityVerifier.areLegacySignersMatching(emptySet(), emptySet()))
    }

    @Test
    fun `isAllowedOtaUri allows configured base host and GitHub hosts only over HTTPS`() {
        val base = "https://releases.hisn-example.r2.dev"
        assertTrue(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://releases.hisn-example.r2.dev/app.apk", base))
        assertTrue(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://RELEASES.HISN-EXAMPLE.R2.DEV/app.apk", base))
        assertTrue(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://github.com/org/repo/releases/download/v1/app.apk", base))
        assertTrue(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://objects.githubusercontent.com/github-production-release-asset/app.apk", base))
        assertTrue(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://release-assets.githubusercontent.com/asset/app.apk", base))

        // Reject HTTP, untrusted hosts, subdomain spoofing, and userInfo spoofing
        assertFalse(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("http://releases.hisn-example.r2.dev/app.apk", base))
        assertFalse(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://evil.example.com/app.apk", base))
        assertFalse(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://github.com.evil.com/app.apk", base))
        assertFalse(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("https://github.com@evil.com/app.apk", base))
        assertFalse(com.drmohammed.antiporn.ota.remote.OtaRemoteSource.isAllowedOtaUri("", base))
    }

    @Test
    fun `normalizeCertificateSha256ToHex and pinned fallback match base64url and hex fingerprints`() {
        val hex = "0b18bb0ca9f775d7095d822e0cd5dd94a37ce04b8abbc05fd0bd129123c238c9"
        val base64Url = "Cxi7DKn3ddcJXYIuDNXdlKN84EuKu8Bf0L0SkSPCOMk"
        val colonHex = "0B:18:BB:0C:A9:F7:75:D7:09:5D:82:2E:0C:D5:DD:94:A3:7C:E0:4B:8A:BB:C0:5F:D0:BD:12:91:23:C2:38:C9"

        assertEquals(hex, OtaIntegrityVerifier.normalizeCertificateSha256ToHex(base64Url))
        assertEquals(hex, OtaIntegrityVerifier.normalizeCertificateSha256ToHex(hex))
        assertEquals(hex, OtaIntegrityVerifier.normalizeCertificateSha256ToHex(colonHex))
        assertNull(OtaIntegrityVerifier.normalizeCertificateSha256ToHex(null))
        assertNull(OtaIntegrityVerifier.normalizeCertificateSha256ToHex("not-a-hash"))
        // Non-canonical trailing bits (k->l) must be rejected
        assertNull(OtaIntegrityVerifier.normalizeCertificateSha256ToHex("Cxi7DKn3ddcJXYIuDNXdlKN84EuKu8Bf0L0SkSPCOMl"))

        assertTrue(OtaIntegrityVerifier.canFallbackToPinnedManifestCert(setOf(hex), base64Url))
        assertFalse(OtaIntegrityVerifier.canFallbackToPinnedManifestCert(setOf("a".repeat(64)), base64Url))
        assertFalse(OtaIntegrityVerifier.canFallbackToPinnedManifestCert(setOf(hex), null))
    }
}
