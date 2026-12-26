package com.drmohammed.antiporn.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class Ed25519SignatureVerifierTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun hexToB64(hex: String): String =
        Base64.getEncoder().encodeToString(hexToBytes(hex))

    private fun hexToB64Url(hex: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(hexToBytes(hex))

    @Test
    fun `verify passes RFC 8032 vectors with raw and SPKI keys and Base64Url signatures`() {
        // RFC 8032 Section 7.1 TEST 1 (empty message)
        val pub1 = hexToB64("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig1 = hexToB64(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )
        assertTrue(Ed25519SignatureVerifier.verify(ByteArray(0), sig1, pub1))

        // TEST 2 with unpadded Base64Url signature
        val pub2 = hexToB64("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val sig2Url = hexToB64Url(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        )
        assertTrue(Ed25519SignatureVerifier.verify(byteArrayOf(0x72), sig2Url, pub2))

        // TEST 3 with 44-byte X.509 SPKI DER public key and raw signature bytes
        val spkiPrefix = "302a300506032b6570032100"
        val pub3Spki = hexToB64(spkiPrefix + "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025")
        val sig3Bytes = hexToBytes(
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"
        )
        assertTrue(Ed25519SignatureVerifier.verifyRawSignature(hexToBytes("af82"), sig3Bytes, pub3Spki))
    }

    @Test
    fun `verify rejects tampered payload, signature, wrong key, and malformed inputs`() {
        val pub2 = hexToB64("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val wrongPub = hexToB64("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig2Bytes = hexToBytes(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        )
        val sig2 = Base64.getEncoder().encodeToString(sig2Bytes)

        assertFalse(Ed25519SignatureVerifier.verify(byteArrayOf(0x73), sig2, pub2))
        assertFalse(Ed25519SignatureVerifier.verify(byteArrayOf(0x72), sig2, wrongPub))

        val tamperedSig = sig2Bytes.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertFalse(Ed25519SignatureVerifier.verifyRawSignature(byteArrayOf(0x72), tamperedSig, pub2))
        assertFalse(Ed25519SignatureVerifier.verify(byteArrayOf(0x72), "bad!!!", pub2))
        assertFalse(Ed25519SignatureVerifier.verify(byteArrayOf(0x72), "", pub2))
        assertFalse(Ed25519SignatureVerifier.verify(byteArrayOf(0x72), sig2, "AAAA"))
        assertFalse(Ed25519SignatureVerifier.verifyRawSignature(byteArrayOf(0x72), ByteArray(32), pub2))
    }

    @Test
    fun `decodeBase64Url handles valid unpadded strings and rejects invalid input`() {
        val original = "hello-hisn-plus-123".toByteArray(Charsets.UTF_8)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(original)
        assertArrayEquals(original, Ed25519SignatureVerifier.decodeBase64Url(encoded))
        assertNull(Ed25519SignatureVerifier.decodeBase64Url(""))
        assertNull(Ed25519SignatureVerifier.decodeBase64Url("invalid+chars/here=="))
        assertNull(Ed25519SignatureVerifier.decodeBase64Url("a"))
    }
}
