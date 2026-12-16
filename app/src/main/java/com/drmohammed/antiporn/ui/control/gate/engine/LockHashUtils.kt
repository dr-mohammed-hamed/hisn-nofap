package com.drmohammed.antiporn.ui.control.gate.engine

import android.os.Build
import timber.log.Timber
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.spec.InvalidKeySpecException
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal object LockHashUtils {
    const val PBKDF2_PREFIX = "pbkdf2v1:"
    const val PBKDF2_SHA1_PREFIX = "pbkdf2sha1v1:"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_BITS = 256
    private const val MIN_SALT_BYTES = 16
    private const val TAG = "LockHashUtils"

    private val secureRandom = SecureRandom()

    fun generateSaltHex(numBytes: Int = MIN_SALT_BYTES): String {
        require(numBytes >= MIN_SALT_BYTES) { "Salt must be at least $MIN_SALT_BYTES bytes" }
        val salt = ByteArray(numBytes)
        secureRandom.nextBytes(salt)
        return salt.toHexString()
    }

    fun hashSecret(saltHex: String, secret: String): String? {
        val useSha256 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        val algo = if (useSha256) "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"
        val prefix = if (useSha256) PBKDF2_PREFIX else PBKDF2_SHA1_PREFIX
        val hashHex = pbkdf2Hex(saltHex, secret, algo) ?: return null
        return "$prefix$hashHex"
    }

    fun verifySecret(
        saltHex: String,
        secret: String,
        expectedStoredHash: String,
        allowLegacySha256: Boolean = false
    ): Boolean {
        if (saltHex.isBlank() || expectedStoredHash.isBlank()) return false
        val candidate = when {
            expectedStoredHash.startsWith(PBKDF2_PREFIX) -> {
                val hash = pbkdf2Hex(saltHex, secret, "PBKDF2WithHmacSHA256") ?: return false
                "$PBKDF2_PREFIX$hash"
            }
            expectedStoredHash.startsWith(PBKDF2_SHA1_PREFIX) -> {
                val hash = pbkdf2Hex(saltHex, secret, "PBKDF2WithHmacSHA1") ?: return false
                "$PBKDF2_SHA1_PREFIX$hash"
            }
            allowLegacySha256 -> sha256Hex("$saltHex:$secret")
            else -> return false
        }
        return constantTimeEquals(expectedStoredHash, candidate)
    }

    fun pbkdf2Hex(
        saltHex: String,
        secret: String,
        algorithm: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            "PBKDF2WithHmacSHA256"
        } else {
            "PBKDF2WithHmacSHA1"
        }
    ): String? {
        val saltBytes = hexToBytes(saltHex) ?: return null
        val spec = PBEKeySpec(secret.toCharArray(), saltBytes, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return try {
            val encoded = SecretKeyFactory.getInstance(algorithm)
                .generateSecret(spec)
                ?.encoded
                ?: return null
            encoded.toHexString()
        } catch (e: NoSuchAlgorithmException) {
            Timber.tag(TAG).e(e, "PBKDF2 algorithm unavailable: %s", algorithm)
            null
        } catch (e: InvalidKeySpecException) {
            Timber.tag(TAG).e(e, "PBKDF2 key spec invalid: %s", algorithm)
            null
        } finally {
            spec.clearPassword()
        }
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.toHexString()
    }

    fun constantTimeEquals(expected: String, actual: String): Boolean {
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8)
        )
    }

    fun ByteArray.toHexString(): String =
        joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (e: NumberFormatException) {
            Timber.tag(TAG).w(e, "Invalid hex salt string")
            null
        }
    }
}
