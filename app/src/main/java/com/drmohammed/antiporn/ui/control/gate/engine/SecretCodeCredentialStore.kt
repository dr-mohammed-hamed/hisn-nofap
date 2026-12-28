package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.locks.RandomSecretCodeGenerator
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal class SecretCodeCredentialStore(
    private val prefs: SharedPreferences,
    private val lockSetGuard: Any,
    private val credentialsEpoch: AtomicLong,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val emergencyHelper: LockEmergencyRecoveryHelper
) {
    private val mutex = Mutex()

    fun hasConfigured(): Boolean =
        !prefs.getString(KEY_SECRET_SALT, null).isNullOrBlank() &&
            !prefs.getString(KEY_SECRET_HASH, null).isNullOrBlank()

    fun isLegacyPinMode(): Boolean = prefs.getBoolean(KEY_SECRET_IS_LEGACY_PIN, false)

    fun isCaseInsensitiveMode(): Boolean =
        !isLegacyPinMode() && prefs.getBoolean(KEY_SECRET_CASE_INSENSITIVE, false)

    suspend fun save(code: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val epochAtStart = credentialsEpoch.get()
            val normalized = RandomSecretCodeGenerator.normalizeInput(code)
            require(normalized.length >= MIN_SECRET_CODE_LENGTH) { "Secret code too short" }
            val saltHex = LockHashUtils.generateSaltHex()
            val storedHash = LockHashUtils.hashSecret(saltHex, normalized)
                ?: throw IllegalStateException("PBKDF2 failed")
            synchronized(lockSetGuard) {
                if (credentialsEpoch.get() != epochAtStart) {
                    throw IllegalStateException("Lock state changed during secret save")
                }
                prefs.edit()
                    .putString(KEY_SECRET_SALT, saltHex)
                    .putString(KEY_SECRET_HASH, storedHash)
                    .putBoolean(KEY_SECRET_IS_LEGACY_PIN, false)
                    .putBoolean(KEY_SECRET_CASE_INSENSITIVE, true)
                    .putInt(KEY_SECRET_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_SECRET_COOLDOWN_UNTIL_MS, 0L)
                    .putLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                    .putLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                    .putLong(KEY_SECRET_COOLDOWN_DURATION_MS, 0L)
                    .commit()
                emergencyHelper.clearKeys(SelfControlLockType.RANDOM_SECRET_CODE)
            }
        }
    }

    suspend fun verify(input: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val epochAtStart = credentialsEpoch.get()
            if (getCooldownSeconds() > 0) return@withLock false
            val snapshot = synchronized(lockSetGuard) {
                val salt = prefs.getString(KEY_SECRET_SALT, null) ?: return@synchronized null
                val expectedHash = prefs.getString(KEY_SECRET_HASH, null) ?: return@synchronized null
                val isLegacy = prefs.getBoolean(KEY_SECRET_IS_LEGACY_PIN, false)
                val isCaseInsensitive = !isLegacy && prefs.getBoolean(KEY_SECRET_CASE_INSENSITIVE, false)
                arrayOf(salt, expectedHash, isLegacy.toString(), isCaseInsensitive.toString())
            } ?: return@withLock false
            val salt = snapshot[0]
            val expectedHash = snapshot[1]
            val isLegacy = snapshot[2].toBoolean()
            val isCaseInsensitive = snapshot[3].toBoolean()
            val candidate = when {
                isLegacy -> input.trim()
                isCaseInsensitive -> RandomSecretCodeGenerator.normalizeInput(input)
                else -> RandomSecretCodeGenerator.normalizeLegacyCaseSensitiveInput(input)
            }
            val matched = LockHashUtils.verifySecret(
                saltHex = salt,
                secret = candidate,
                expectedStoredHash = expectedHash,
                allowLegacySha256 = isLegacy
            )
            val upgradedHash = if (matched && isLegacy && !isPbkdf2Hash(expectedHash)) {
                val newSalt = LockHashUtils.generateSaltHex()
                val newHash = LockHashUtils.hashSecret(newSalt, candidate)
                if (newHash != null) newSalt to newHash else null
            } else {
                null
            }
            synchronized(lockSetGuard) {
                if (credentialsEpoch.get() != epochAtStart) return@synchronized false
                if (matched) {
                    val editor = prefs.edit()
                        .putInt(KEY_SECRET_FAILED_ATTEMPTS, 0)
                        .putLong(KEY_SECRET_COOLDOWN_UNTIL_MS, 0L)
                        .putLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                        .putLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                        .putLong(KEY_SECRET_COOLDOWN_DURATION_MS, 0L)
                    if (upgradedHash != null) {
                        editor
                            .putString(KEY_SECRET_SALT, upgradedHash.first)
                            .putString(KEY_SECRET_HASH, upgradedHash.second)
                    }
                    editor.commit()
                    true
                } else {
                    val attempts = prefs.getInt(KEY_SECRET_FAILED_ATTEMPTS, 0) + 1
                    val editor = prefs.edit().putInt(KEY_SECRET_FAILED_ATTEMPTS, attempts)
                    if (attempts >= MAX_FAILED_ATTEMPTS && attempts % MAX_FAILED_ATTEMPTS == 0) {
                        val exponent = ((attempts - MAX_FAILED_ATTEMPTS) / MAX_FAILED_ATTEMPTS)
                            .coerceIn(0, MAX_BACKOFF_EXPONENT)
                        val durationMs = (BASE_COOLDOWN_MS shl exponent).coerceAtMost(MAX_COOLDOWN_MS)
                        val nowElapsed = elapsedRealtimeProvider()
                        val nowTrusted = trustedTimeProvider()
                        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
                        editor
                            .putLong(KEY_SECRET_COOLDOWN_DURATION_MS, durationMs)
                            .putLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, nowElapsed)
                            .putLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, nowElapsed + durationMs)
                            .putLong(KEY_SECRET_COOLDOWN_UNTIL_MS, if (isTrusted) nowTrusted + durationMs else 0L)
                    }
                    editor.commit()
                    false
                }
            }
        }
    }

    /** Returns remaining cooldown seconds; may re-anchor monotonic timestamps on reboot if trusted time is unavailable. */
    fun getCooldownSeconds(): Int {
        val durationMs = prefs.getLong(KEY_SECRET_COOLDOWN_DURATION_MS, BASE_COOLDOWN_MS)
            .coerceIn(BASE_COOLDOWN_MS, MAX_COOLDOWN_MS)
        val untilElapsed = prefs.getLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
        val startedElapsed = prefs.getLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, 0L)
        val untilTrusted = prefs.getLong(KEY_SECRET_COOLDOWN_UNTIL_MS, 0L)

        var remainingMs = 0L
        if (untilElapsed > 0L) {
            val nowElapsed = elapsedRealtimeProvider()
            if (nowElapsed >= startedElapsed && nowElapsed > 0L) {
                remainingMs = (untilElapsed - nowElapsed).coerceAtLeast(0L)
            } else if (isTrustedTimeProvider() && untilTrusted > 0L) {
                val nowTrusted = trustedTimeProvider()
                remainingMs = if (nowTrusted > 0L) (untilTrusted - nowTrusted).coerceAtLeast(0L) else durationMs
            } else {
                // Reboot detected without trusted time: re-anchor cooldown once on new boot
                if (nowElapsed > 0L && nowElapsed < startedElapsed) {
                    synchronized(lockSetGuard) {
                        val curUntil = prefs.getLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                        val curStarted = prefs.getLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                        if (curUntil > 0L && nowElapsed < curStarted) {
                            prefs.edit()
                                .putLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, nowElapsed)
                                .putLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, nowElapsed + durationMs)
                                .commit()
                        }
                    }
                }
                remainingMs = durationMs
            }
        } else if (untilTrusted > 0L) {
            val nowTrusted = trustedTimeProvider()
            remainingMs = if (isTrustedTimeProvider() && nowTrusted > 0L) {
                (untilTrusted - nowTrusted).coerceAtLeast(0L)
            } else {
                durationMs
            }
        }

        if (remainingMs <= 0L) return 0
        return ((remainingMs.coerceAtMost(MAX_COOLDOWN_MS) + 999L) / 1000L).toInt()
    }

    fun clearKeys(editor: SharedPreferences.Editor) {
        editor
            .remove(KEY_SECRET_SALT)
            .remove(KEY_SECRET_HASH)
            .remove(KEY_SECRET_IS_LEGACY_PIN)
            .remove(KEY_SECRET_CASE_INSENSITIVE)
            .putInt(KEY_SECRET_FAILED_ATTEMPTS, 0)
            .putLong(KEY_SECRET_COOLDOWN_UNTIL_MS, 0L)
            .putLong(KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
            .putLong(KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, 0L)
            .putLong(KEY_SECRET_COOLDOWN_DURATION_MS, 0L)
    }

    private fun isPbkdf2Hash(hash: String): Boolean =
        hash.startsWith(LockHashUtils.PBKDF2_PREFIX) || hash.startsWith(LockHashUtils.PBKDF2_SHA1_PREFIX)

    companion object {
        const val KEY_SECRET_SALT = "secret_salt"
        const val KEY_SECRET_HASH = "secret_hash"
        const val KEY_SECRET_IS_LEGACY_PIN = "secret_is_legacy_pin"
        const val KEY_SECRET_CASE_INSENSITIVE = "secret_case_insensitive"
        const val KEY_SECRET_FAILED_ATTEMPTS = "secret_failed_attempts"
        const val KEY_SECRET_COOLDOWN_UNTIL_MS = "secret_cooldown_until_ms"
        internal const val KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS = "secret_cooldown_until_elapsed_ms"
        internal const val KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS = "secret_cooldown_started_elapsed_ms"
        internal const val KEY_SECRET_COOLDOWN_DURATION_MS = "secret_cooldown_duration_ms"

        private const val MIN_SECRET_CODE_LENGTH = 4
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val MAX_BACKOFF_EXPONENT = 6
        private const val BASE_COOLDOWN_MS = 60_000L
        private const val MAX_COOLDOWN_MS = 60L * 60_000L
    }
}
