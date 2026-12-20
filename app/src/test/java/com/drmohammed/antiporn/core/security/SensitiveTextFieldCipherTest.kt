package com.drmohammed.antiporn.core.security

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class SensitiveTextFieldCipherTest {

    private val testKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @After
    fun tearDown() {
        SensitiveTextFieldCipher.resetForTesting(null)
    }

    @Test
    fun `encryptWithKey and decryptWithKey round-trip UTF-8 Arabic and English with random IVs`() {
        val sample = "أشعر بضغط شديد اليوم — need to stay focused 🔒"
        val enc1 = SensitiveTextFieldCipher.encryptWithKey(sample, testKey)
        val enc2 = SensitiveTextFieldCipher.encryptWithKey(sample, testKey)

        assertTrue(enc1.startsWith(SensitiveTextFieldCipher.PREFIX))
        assertTrue(enc2.startsWith(SensitiveTextFieldCipher.PREFIX))
        assertNotEquals("Random 12-byte IV must produce distinct ciphertexts", enc1, enc2)
        assertEquals(sample, SensitiveTextFieldCipher.decryptWithKey(enc1, testKey))
        assertEquals(sample, SensitiveTextFieldCipher.decryptWithKey(enc2, testKey))
    }

    @Test
    fun `decrypt passes through legacy unprefixed plaintext unchanged`() {
        SensitiveTextFieldCipher.resetForTesting(testKey)
        val legacy = "Legacy plaintext note from older Room version"
        assertEquals(legacy, SensitiveTextFieldCipher.decrypt(dummyContext, legacy))
        assertEquals(legacy, SensitiveTextFieldCipher.decryptNullable(dummyContext, legacy))
    }

    @Test
    fun `encrypt avoids double-encrypting already prefixed ciphertext`() {
        val enc = SensitiveTextFieldCipher.encryptWithKey("secret", testKey)
        assertEquals(enc, SensitiveTextFieldCipher.encryptWithKey(enc, testKey))
    }

    @Test
    fun `tampered or malformed ciphertext fails closed to empty string without throwing`() {
        val enc = SensitiveTextFieldCipher.encryptWithKey("sensitive reflection", testKey)
        val rawPayload = enc.removePrefix(SensitiveTextFieldCipher.PREFIX)
        val flippedChar = if (rawPayload.last() == 'A') 'B' else 'A'
        val tampered = SensitiveTextFieldCipher.PREFIX + rawPayload.dropLast(1) + flippedChar

        assertEquals("", SensitiveTextFieldCipher.decryptWithKey(tampered, testKey))
        assertEquals("", SensitiveTextFieldCipher.decryptWithKey("${SensitiveTextFieldCipher.PREFIX}!!!not-base64!!!", testKey))
        assertEquals("", SensitiveTextFieldCipher.decryptWithKey("${SensitiveTextFieldCipher.PREFIX}AAAA", testKey))
    }

    @Test
    fun `null and empty inputs are handled cleanly`() {
        SensitiveTextFieldCipher.resetForTesting(testKey)
        assertNull(SensitiveTextFieldCipher.encryptNullable(dummyContext, null))
        assertNull(SensitiveTextFieldCipher.decryptNullable(dummyContext, null))
        assertEquals("", SensitiveTextFieldCipher.encrypt(dummyContext, ""))
        assertEquals("", SensitiveTextFieldCipher.decrypt(dummyContext, ""))
    }

    @Test
    fun `jvm fallback without AndroidKeyStore passes plaintext through and never crashes`() {
        SensitiveTextFieldCipher.resetForTesting(null)
        val plain = "JVM unit test text"
        assertEquals(plain, SensitiveTextFieldCipher.encrypt(dummyContext, plain))
        assertEquals(plain, SensitiveTextFieldCipher.decrypt(dummyContext, plain))
        // Prefixed ciphertext without DEK fails closed safely
        assertEquals("", SensitiveTextFieldCipher.decrypt(dummyContext, "${SensitiveTextFieldCipher.PREFIX}dGVzdA=="))
    }
}
