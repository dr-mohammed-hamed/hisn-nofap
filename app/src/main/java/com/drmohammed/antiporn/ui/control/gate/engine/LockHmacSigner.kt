package com.drmohammed.antiporn.ui.control.gate.engine

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import timber.log.Timber
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Signs and verifies the serialized v3 [OptionLockRegistry] payload using an HMAC-SHA256 key
 * stored in AndroidKeyStore. Gracefully degrades without crashing when AndroidKeyStore is
 * unavailable (e.g. JVM unit tests or corrupted hardware key).
 */
interface LockPayloadSigner {
    fun sign(payload: String): String?
    fun verify(payload: String, expectedMac: String?): VerificationResult

    enum class VerificationResult {
        VALID,
        TAMPERED,
        UNAVAILABLE
    }
}

class AndroidKeyStoreLockHmacSigner(
    private val keyAlias: String = KEY_ALIAS
) : LockPayloadSigner {

    private val keyLock = Any()

    @Volatile
    private var cachedKey: SecretKey? = null

    override fun sign(payload: String): String? {
        return try {
            val key = getOrCreateKey() ?: return null
            signWithKey(key, payload)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "KeyStore HMAC sign failed; invalidating cached key and retrying once")
            synchronized(keyLock) { cachedKey = null }
            try {
                val retryKey = getOrCreateKey() ?: return null
                signWithKey(retryKey, payload)
            } catch (retryError: Throwable) {
                Timber.tag(TAG).w(retryError, "Failed signing lock registry payload with KeyStore HMAC")
                null
            }
        }
    }

    override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult {
        val actual = sign(payload) ?: return LockPayloadSigner.VerificationResult.UNAVAILABLE
        if (expectedMac.isNullOrBlank()) return LockPayloadSigner.VerificationResult.TAMPERED
        val a = actual.toByteArray(StandardCharsets.UTF_8)
        val b = expectedMac.toByteArray(StandardCharsets.UTF_8)
        return if (MessageDigest.isEqual(a, b)) {
            LockPayloadSigner.VerificationResult.VALID
        } else {
            LockPayloadSigner.VerificationResult.TAMPERED
        }
    }

    private fun signWithKey(key: SecretKey, payload: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(key)
        val digest = mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    private fun getOrCreateKey(): SecretKey? {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey?.let { return@synchronized it }
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(keyAlias, null) as? SecretKey
            val resolved = existing ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
            cachedKey = resolved
            resolved
        }
    }

    companion object {
        private const val TAG = "LockHmacSigner"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        const val KEY_ALIAS = "hisn_self_control_lock_hmac_v1"
    }
}

object NoOpLockPayloadSigner : LockPayloadSigner {
    override fun sign(payload: String): String? = null
    override fun verify(payload: String, expectedMac: String?): LockPayloadSigner.VerificationResult =
        LockPayloadSigner.VerificationResult.UNAVAILABLE
}
