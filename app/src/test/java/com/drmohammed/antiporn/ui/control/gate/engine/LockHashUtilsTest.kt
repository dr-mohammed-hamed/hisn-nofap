package com.drmohammed.antiporn.ui.control.gate.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LockHashUtilsTest {

    @Test
    fun pbkdf2Sha256AndSha1VerifyAndRejectMismatch() {
        val salt = LockHashUtils.generateSaltHex(16)
        assertEquals(32, salt.length)

        val sha256Hash = LockHashUtils.PBKDF2_PREFIX +
            LockHashUtils.pbkdf2Hex(salt, "Ab3#Cd5%Ef7@Gh9", "PBKDF2WithHmacSHA256")
        assertTrue(LockHashUtils.verifySecret(salt, "Ab3#Cd5%Ef7@Gh9", sha256Hash))
        assertFalse(LockHashUtils.verifySecret(salt, "wrong", sha256Hash))

        val sha1Hash = LockHashUtils.PBKDF2_SHA1_PREFIX +
            LockHashUtils.pbkdf2Hex(salt, "4829", "PBKDF2WithHmacSHA1")
        assertTrue(LockHashUtils.verifySecret(salt, "4829", sha1Hash))
        assertFalse(LockHashUtils.verifySecret(salt, "0000", sha1Hash))
    }

    @Test
    fun unprefixedLegacySha256RejectedUnlessExplicitlyAllowed() {
        val salt = LockHashUtils.generateSaltHex(16)
        val rawSha256 = LockHashUtils.sha256Hex("$salt:4829")

        assertFalse(LockHashUtils.verifySecret(salt, "4829", rawSha256, allowLegacySha256 = false))
        assertTrue(LockHashUtils.verifySecret(salt, "4829", rawSha256, allowLegacySha256 = true))
    }

    @Test
    fun invalidOrEmptyHexSaltFailsClosed() {
        assertNull(LockHashUtils.pbkdf2Hex("", "secret"))
        assertNull(LockHashUtils.pbkdf2Hex("abc", "secret"))
        assertNull(LockHashUtils.pbkdf2Hex("zzzz", "secret"))
        assertFalse(LockHashUtils.verifySecret("zzzz", "secret", "${LockHashUtils.PBKDF2_PREFIX}00"))
    }

    @Test
    fun constantTimeEqualsMatchesIdenticalStringsOnly() {
        assertTrue(LockHashUtils.constantTimeEquals("token-123", "token-123"))
        assertFalse(LockHashUtils.constantTimeEquals("token-123", "token-124"))
        assertFalse(LockHashUtils.constantTimeEquals("token-123", "token-12"))
    }
}
