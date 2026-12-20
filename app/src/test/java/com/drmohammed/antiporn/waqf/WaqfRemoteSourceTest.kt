package com.drmohammed.antiporn.waqf

import com.drmohammed.antiporn.waqf.remote.WaqfRemoteSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WaqfRemoteSourceTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun hexToB64(hex: String): String =
        Base64.getEncoder().encodeToString(hexToBytes(hex))

    @Test
    fun `verifyEd25519Signature passes official RFC 8032 test vectors`() {
        // RFC 8032 Section 7.1 TEST 1 (empty message)
        val pub1 = hexToB64("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig1 = hexToB64(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )
        assertTrue(WaqfRemoteSource.verifyEd25519Signature(ByteArray(0), sig1, pub1))

        // RFC 8032 Section 7.1 TEST 2 (1-byte message 0x72)
        val pub2 = hexToB64("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val sig2 = hexToB64(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        )
        assertTrue(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x72), sig2, pub2))

        // RFC 8032 Section 7.1 TEST 3 (2-byte message 0xaf82) with X.509 SPKI DER header
        val spkiPrefix = "302a300506032b6570032100"
        val pub3Spki = hexToB64(spkiPrefix + "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025")
        val sig3 = hexToB64(
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"
        )
        assertTrue(WaqfRemoteSource.verifyEd25519Signature(hexToBytes("af82"), sig3, pub3Spki))
    }

    @Test
    fun `verifyEd25519Signature rejects tampered payload, signature, or wrong key`() {
        val pub2 = hexToB64("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val wrongPub = hexToB64("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig2Bytes = hexToBytes(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        )
        val sig2 = Base64.getEncoder().encodeToString(sig2Bytes)

        // Tampered payload
        assertFalse(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x73), sig2, pub2))

        // Wrong public key
        assertFalse(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x72), sig2, wrongPub))

        // Tampered signature byte
        val badSigBytes = sig2Bytes.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        val badSig = Base64.getEncoder().encodeToString(badSigBytes)
        assertFalse(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x72), badSig, pub2))

        // Malformed / truncated inputs
        assertFalse(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x72), "not-valid-b64!!!", pub2))
        assertFalse(WaqfRemoteSource.verifyEd25519Signature(byteArrayOf(0x72), sig2, "AAAA"))
    }

    @Test
    fun `fetchWaqfConfigJson rejects untrusted hosts and non-HTTPS URLs`() = runBlocking {
        val untrusted = WaqfRemoteSource.fetchWaqfConfigJson("https://evil.example.com/waqf_config.json")
        assertTrue("Untrusted host must be rejected", untrusted.isFailure)

        val insecure = WaqfRemoteSource.fetchWaqfConfigJson("http://github.com/waqf_config.json")
        assertTrue("Insecure HTTP URL must be rejected", insecure.isFailure)
    }
}
