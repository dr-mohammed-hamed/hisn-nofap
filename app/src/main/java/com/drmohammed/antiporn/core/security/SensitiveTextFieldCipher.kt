package com.drmohammed.antiporn.core.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.util.SafeAndroidLog
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope encryption for sensitive user text stored in Room (Waqfa reflections and AI Assistant
 * chats/summaries/memory notes).
 *
 * Architecture:
 * - A hardware-backed AndroidKeyStore AES-256-GCM master KEK ([KEK_ALIAS]) wraps a single random
 *   256-bit Data Encryption Key (DEK) stored in private SharedPreferences.
 * - The unwrapped DEK is cached in memory so per-row Room reads/writes execute with fast local
 *   [Cipher] operations and zero per-row KeyStore Binder IPC.
 * - Ciphertexts are tagged with [PREFIX] (`enc:v1:`) followed by Base64(12-byte IV || ciphertext+tag).
 * - Unprefixed legacy plaintext rows pass through [decrypt] untouched for seamless backward
 *   compatibility. Any decryption failure (e.g., tampered ciphertext or invalidated key) logs
 *   safely and returns `""` without crashing Room Flow collectors.
 * - On JVM unit tests where `AndroidKeyStore` is unavailable, transparently falls back to
 *   pass-through mode unless a test DEK is injected via [resetForTesting].
 */
object SensitiveTextFieldCipher {

    private const val TAG = "Hisn_SensitiveCipher"
    const val PREFIX = "enc:v1:"

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEK_ALIAS = "hisn_sensitive_text_kek_v1"
    private const val PREFS_NAME = "hisn_sensitive_text_cipher_prefs"
    private const val KEY_WRAPPED_DEK = "wrapped_dek_v1"

    private const val AES_ALGORITHM = "AES"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val DEK_LENGTH_BYTES = 32
    private const val GCM_IV_LENGTH_BYTES = 12
    private const val GCM_TAG_LENGTH_BITS = 128

    private val lock = Any()
    private val secureRandom = SecureRandom()

    @Volatile
    private var cachedDek: SecretKey? = null

    @Volatile
    private var keyStoreUnavailable: Boolean = false

    fun encrypt(context: Context, plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        if (plaintext.startsWith(PREFIX)) return plaintext
        val dek = resolveDek(context) ?: return plaintext
        return encryptWithKey(plaintext, dek)
    }

    fun encryptNullable(context: Context, plaintext: String?): String? {
        if (plaintext == null) return null
        if (plaintext.isEmpty()) return ""
        return encrypt(context, plaintext)
    }

    fun decrypt(context: Context, value: String): String {
        if (!value.startsWith(PREFIX)) return value
        val dek = resolveDek(context) ?: return ""
        return decryptWithKey(value, dek)
    }

    fun decryptNullable(context: Context, value: String?): String? {
        if (value == null) return null
        if (!value.startsWith(PREFIX)) return value
        val dek = resolveDek(context) ?: return ""
        return decryptWithKey(value, dek)
    }

    internal fun encryptWithKey(plaintext: String, key: SecretKey): String {
        if (plaintext.isEmpty()) return ""
        if (plaintext.startsWith(PREFIX)) return plaintext
        return try {
            val iv = ByteArray(GCM_IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            PREFIX + encodeBase64(combined)
        } catch (t: Throwable) {
            SafeAndroidLog.w(TAG, "Sensitive text encryption failed: ${t.javaClass.simpleName}")
            plaintext
        }
    }

    internal fun decryptWithKey(value: String, key: SecretKey): String {
        if (!value.startsWith(PREFIX)) return value
        return try {
            val encoded = value.removePrefix(PREFIX)
            val combined = decodeBase64(encoded)
            if (combined.size <= GCM_IV_LENGTH_BYTES) {
                SafeAndroidLog.w(TAG, "Truncated encrypted field payload")
                return ""
            }
            val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            SafeAndroidLog.w(TAG, "Sensitive text authentication tag mismatch")
            ""
        } catch (t: Throwable) {
            SafeAndroidLog.w(TAG, "Sensitive text decryption failed: ${t.javaClass.simpleName}")
            ""
        }
    }

    private fun resolveDek(context: Context): SecretKey? {
        cachedDek?.let { return it }
        if (keyStoreUnavailable) return null

        return synchronized(lock) {
            cachedDek?.let { return@synchronized it }
            if (keyStoreUnavailable) return@synchronized null

            val keyStore = try {
                KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            } catch (_: KeyStoreException) {
                // Expected in pure JVM unit tests where AndroidKeyStore does not exist
                keyStoreUnavailable = true
                return@synchronized null
            } catch (t: Throwable) {
                SafeAndroidLog.w(TAG, "AndroidKeyStore unavailable: ${t.javaClass.simpleName}")
                keyStoreUnavailable = true
                return@synchronized null
            }

            try {
                val kek = getOrCreateKek(keyStore) ?: return@synchronized null
                val appContext = context.applicationContext ?: context
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val existingWrapped = prefs.getString(KEY_WRAPPED_DEK, null)

                if (!existingWrapped.isNullOrBlank()) {
                    val unwrapped = unwrapDek(existingWrapped, kek)
                    if (unwrapped != null) {
                        cachedDek = unwrapped
                        return@synchronized unwrapped
                    }
                    SafeAndroidLog.w(TAG, "Stored DEK could not be unwrapped; rotating DEK")
                }

                val rawDek = ByteArray(DEK_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
                val wrapped = wrapDek(rawDek, kek) ?: return@synchronized null
                prefs.edit().putString(KEY_WRAPPED_DEK, wrapped).commit()
                val newDek = SecretKeySpec(rawDek, AES_ALGORITHM)
                rawDek.fill(0)
                cachedDek = newDek
                newDek
            } catch (t: Throwable) {
                SafeAndroidLog.w(TAG, "Failed resolving sensitive text DEK: ${t.javaClass.simpleName}")
                null
            }
        }
    }

    private fun getOrCreateKek(keyStore: KeyStore): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        (keyStore.getKey(KEK_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEK_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun wrapDek(rawDek: ByteArray, kek: SecretKey): String? {
        return try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, kek)
            val iv = cipher.iv
            val wrapped = cipher.doFinal(rawDek)
            val combined = ByteArray(iv.size + wrapped.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(wrapped, 0, combined, iv.size, wrapped.size)
            encodeBase64(combined)
        } catch (t: Throwable) {
            SafeAndroidLog.w(TAG, "Failed wrapping DEK with AndroidKeyStore KEK: ${t.javaClass.simpleName}")
            null
        }
    }

    private fun unwrapDek(wrappedB64: String, kek: SecretKey): SecretKey? {
        return try {
            val combined = decodeBase64(wrappedB64)
            if (combined.size <= GCM_IV_LENGTH_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val rawDek = cipher.doFinal(ciphertext)
            if (rawDek.size != DEK_LENGTH_BYTES) {
                rawDek.fill(0)
                return null
            }
            val key = SecretKeySpec(rawDek, AES_ALGORITHM)
            rawDek.fill(0)
            key
        } catch (t: Throwable) {
            SafeAndroidLog.w(TAG, "Failed unwrapping DEK with AndroidKeyStore KEK: ${t.javaClass.simpleName}")
            null
        }
    }

    @Suppress("NewApi")
    private fun encodeBase64(bytes: ByteArray): String = try {
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    } catch (_: Throwable) {
        java.util.Base64.getEncoder().encodeToString(bytes)
    }

    @Suppress("NewApi")
    private fun decodeBase64(b64: String): ByteArray = try {
        android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
    } catch (_: Throwable) {
        java.util.Base64.getDecoder().decode(b64)
    }

    @VisibleForTesting
    internal fun resetForTesting(testDek: SecretKey? = null) {
        synchronized(lock) {
            cachedDek = testDek
            keyStoreUnavailable = false
        }
    }
}
