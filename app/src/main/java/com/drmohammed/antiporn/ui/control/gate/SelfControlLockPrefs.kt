package com.drmohammed.antiporn.ui.control.gate

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Persists multi-level Self-Control lock mode (None, Typing Challenge, PIN, QR),
 * salted SHA-256 PIN credentials, cooldown tracking, and typing challenge phrase.
 */
class SelfControlLockPrefs @VisibleForTesting internal constructor(
    private val prefs: SharedPreferences,
    private val qrLockEnabledProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val defaultPhraseProvider: () -> String,
    private val trustedTimeProvider: () -> Long = elapsedRealtimeProvider
) {
    constructor(context: Context) : this(
        prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        qrLockEnabledProvider = {
            SelfControlQrManager.getInstance(context.applicationContext ?: context).isQrLockEnabled()
        },
        elapsedRealtimeProvider = { SystemClock.elapsedRealtime() },
        defaultPhraseProvider = {
            (context.applicationContext ?: context).withAppLocale().getString(R.string.gate_text_challenge_default_phrase)
        },
        trustedTimeProvider = {
            TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
        }
    )

    @Volatile
    private var sessionUnlocked: Boolean = false

    @Volatile
    private var unlockedAtElapsedMs: Long = 0L

    private val pinMutex = Mutex()

    fun isSessionUnlocked(): Boolean {
        if (!sessionUnlocked) return false
        val elapsed = elapsedRealtimeProvider() - unlockedAtElapsedMs
        if (elapsed < 0L || elapsed >= SESSION_UNLOCK_TIMEOUT_MS) {
            sessionUnlocked = false
            unlockedAtElapsedMs = 0L
            return false
        }
        return true
    }

    fun unlockSession() {
        unlockedAtElapsedMs = elapsedRealtimeProvider()
        sessionUnlocked = true
    }

    fun lockSession() {
        sessionUnlocked = false
        unlockedAtElapsedMs = 0L
    }

    fun getLockMode(): SelfControlLockMode {
        val raw = prefs.getString(KEY_LOCK_MODE, null)
        if (raw == null) {
            if (qrLockEnabledProvider()) {
                prefs.edit().putString(KEY_LOCK_MODE, SelfControlLockMode.QR.storageKey).apply()
                return SelfControlLockMode.QR
            }
            return SelfControlLockMode.NONE
        }
        return SelfControlLockMode.fromKey(raw)
    }

    fun setLockMode(mode: SelfControlLockMode) {
        prefs.edit().putString(KEY_LOCK_MODE, mode.storageKey).apply()
        if (mode == SelfControlLockMode.NONE) {
            sessionUnlocked = false
        }
    }

    fun hasPinConfigured(): Boolean {
        val salt = prefs.getString(KEY_PIN_SALT, null)
        val hash = prefs.getString(KEY_PIN_HASH, null)
        return !salt.isNullOrBlank() && !hash.isNullOrBlank()
    }

    suspend fun savePin(pin: String) = withContext(Dispatchers.IO) {
        pinMutex.withLock {
            val trimmed = pin.trim()
            require(isValidPinFormat(trimmed)) { "PIN must be $MIN_PIN_LENGTH..$MAX_PIN_LENGTH digits" }
            val saltBytes = ByteArray(16)
            SecureRandom().nextBytes(saltBytes)
            val saltHex = saltBytes.toHexString()
            val hashHex = pbkdf2Hex(saltBytes, trimmed)
            prefs.edit()
                .putString(KEY_PIN_SALT, saltHex)
                .putString(KEY_PIN_HASH, "$PBKDF2_PREFIX$hashHex")
                .putInt(KEY_PIN_FAILED_ATTEMPTS, 0)
                .putLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                .remove(KEY_PIN_RECOVERY_REQUESTED_AT_MS)
                .commit()
        }
    }

    suspend fun verifyPin(pin: String): Boolean = withContext(Dispatchers.IO) {
        pinMutex.withLock {
            if (getRemainingCooldownSeconds() > 0) return@withLock false
            val salt = prefs.getString(KEY_PIN_SALT, null) ?: return@withLock false
            val expectedHash = prefs.getString(KEY_PIN_HASH, null) ?: return@withLock false
            val trimmed = pin.trim()
            val candidateHash = if (expectedHash.startsWith(PBKDF2_PREFIX)) {
                val saltBytes = hexToBytes(salt) ?: return@withLock false
                "$PBKDF2_PREFIX${pbkdf2Hex(saltBytes, trimmed)}"
            } else {
                sha256Hex("$salt:$trimmed")
            }
            val matched = MessageDigest.isEqual(
                expectedHash.toByteArray(Charsets.UTF_8),
                candidateHash.toByteArray(Charsets.UTF_8)
            )
            if (matched) {
                prefs.edit()
                    .putInt(KEY_PIN_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                    .commit()
                true
            } else {
                val attempts = prefs.getInt(KEY_PIN_FAILED_ATTEMPTS, 0) + 1
                val editor = prefs.edit()
                if (attempts >= MAX_FAILED_ATTEMPTS) {
                    editor.putInt(KEY_PIN_FAILED_ATTEMPTS, 0)
                    editor.putLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, trustedTimeProvider() + COOLDOWN_DURATION_MS)
                } else {
                    editor.putInt(KEY_PIN_FAILED_ATTEMPTS, attempts)
                }
                editor.commit()
                false
            }
        }
    }

    fun getRemainingCooldownSeconds(): Int {
        val until = prefs.getLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
        if (until <= 0L) return 0
        val now = trustedTimeProvider()
        val diff = until - now
        if (diff <= 0L) {
            prefs.edit().putLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L).apply()
            return 0
        }
        val bounded = diff.coerceAtMost(COOLDOWN_DURATION_MS)
        return ((bounded + 999L) / 1000L).toInt()
    }

    fun getChallengePhrase(): String {
        val stored = prefs.getString(KEY_CHALLENGE_PHRASE, null)?.trim()
        return if (!stored.isNullOrBlank() && stored.length >= MIN_CHALLENGE_PHRASE_LENGTH) {
            stored
        } else {
            defaultPhraseProvider().trim()
        }
    }

    fun saveChallengePhrase(phrase: String): Boolean {
        val trimmed = phrase.trim()
        if (trimmed.length < MIN_CHALLENGE_PHRASE_LENGTH) return false
        prefs.edit().putString(KEY_CHALLENGE_PHRASE, trimmed).apply()
        return true
    }

    fun verifyChallengePhrase(input: String): Boolean {
        val expected = normalizePhrase(getChallengePhrase())
        val actual = normalizePhrase(input)
        return expected.length >= MIN_CHALLENGE_PHRASE_LENGTH && actual == expected
    }

    fun requestPinRecovery(): Boolean {
        if (prefs.getLong(KEY_PIN_RECOVERY_REQUESTED_AT_MS, 0L) > 0L) return false
        prefs.edit().putLong(KEY_PIN_RECOVERY_REQUESTED_AT_MS, trustedTimeProvider()).apply()
        return true
    }

    fun cancelPinRecovery() {
        prefs.edit().remove(KEY_PIN_RECOVERY_REQUESTED_AT_MS).apply()
    }

    fun getPinRecoveryRemainingMs(): Long {
        val requestedAt = prefs.getLong(KEY_PIN_RECOVERY_REQUESTED_AT_MS, 0L)
        if (requestedAt <= 0L) return 0L
        val elapsed = trustedTimeProvider() - requestedAt
        if (elapsed < 0L) return PIN_RECOVERY_DELAY_MS
        return (PIN_RECOVERY_DELAY_MS - elapsed).coerceAtLeast(0L)
    }

    fun isPinRecoveryElapsed(): Boolean {
        val requestedAt = prefs.getLong(KEY_PIN_RECOVERY_REQUESTED_AT_MS, 0L)
        return requestedAt > 0L && getPinRecoveryRemainingMs() == 0L
    }

    fun completePinRecovery() {
        prefs.edit()
            .remove(KEY_PIN_SALT)
            .remove(KEY_PIN_HASH)
            .remove(KEY_PIN_RECOVERY_REQUESTED_AT_MS)
            .putInt(KEY_PIN_FAILED_ATTEMPTS, 0)
            .putLong(KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
            .putString(KEY_LOCK_MODE, SelfControlLockMode.NONE.storageKey)
            .apply()
        sessionUnlocked = false
        unlockedAtElapsedMs = 0L
        SelfControlAccessGateRegistry.setActiveGate(OpenAccessGate)
    }

    fun resolveActiveGate(): SelfControlAccessGate = when (getLockMode()) {
        SelfControlLockMode.NONE, SelfControlLockMode.QR -> OpenAccessGate
        SelfControlLockMode.PIN -> PinAccessGate(this)
        SelfControlLockMode.TEXT_CHALLENGE -> TextChallengeAccessGate(this)
    }

    companion object {
        const val PREFS_NAME = "hisn_self_control_lock_prefs"
        const val KEY_LOCK_MODE = "lock_mode"
        const val KEY_PIN_SALT = "pin_salt"
        const val KEY_PIN_HASH = "pin_hash"
        const val KEY_CHALLENGE_PHRASE = "challenge_phrase"
        const val KEY_PIN_FAILED_ATTEMPTS = "pin_failed_attempts"
        const val KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS = "pin_cooldown_until_elapsed_ms"
        const val KEY_PIN_RECOVERY_REQUESTED_AT_MS = "pin_recovery_requested_at_ms"

        const val MIN_PIN_LENGTH = 4
        const val MAX_PIN_LENGTH = 6
        const val MIN_CHALLENGE_PHRASE_LENGTH = 20
        const val MAX_FAILED_ATTEMPTS = 5
        const val COOLDOWN_DURATION_MS = 60_000L
        const val SESSION_UNLOCK_TIMEOUT_MS = 15 * 60_000L
        const val PIN_RECOVERY_DELAY_MS = 24 * 60 * 60_000L
        private const val PBKDF2_PREFIX = "pbkdf2v1:"
        private const val PBKDF2_ITERATIONS = 100_000
        private const val PBKDF2_KEY_BITS = 256

        fun isValidPinFormat(pin: String): Boolean =
            pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH && pin.all { it.isDigit() }

        fun normalizePhrase(raw: String): String =
            raw.trim()
                .replace(Regex("\\s+"), " ")
                .lowercase(Locale.ROOT)

        private fun ByteArray.toHexString(): String =
            joinToString("") { "%02x".format(it) }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            return try {
                ByteArray(hex.length / 2) { i ->
                    hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            } catch (_: NumberFormatException) {
                null
            }
        }

        private fun pbkdf2Hex(salt: ByteArray, pin: String): String {
            val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
            return try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.toHexString()
            } finally {
                spec.clearPassword()
            }
        }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.toHexString()
        }
    }
}
