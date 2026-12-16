package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal class NfcCredentialStore(
    private val prefs: SharedPreferences,
    private val lockSetGuard: Any,
    private val credentialsEpoch: AtomicLong,
    private val elapsedRealtimeProvider: () -> Long,
    private val emergencyHelper: LockEmergencyRecoveryHelper
) {
    private val mutex = Mutex()

    fun hasConfigured(): Boolean =
        !prefs.getString(KEY_NFC_SALT, null).isNullOrBlank() &&
            !prefs.getString(KEY_NFC_HASH, null).isNullOrBlank()

    fun getLabel(): String? = prefs.getString(KEY_NFC_LABEL, null)

    suspend fun save(uidHex: String, label: String, enableLock: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val epochAtStart = credentialsEpoch.get()
            val normalized = uidHex.trim().lowercase(Locale.ROOT)
            require(HEX_UID_REGEX.matches(normalized)) { "Invalid NFC UID hex format" }
            require(normalized.any { it != '0' }) { "All-zero NFC UID is invalid" }
            val saltHex = LockHashUtils.generateSaltHex()
            val storedHash = LockHashUtils.hashSecret(saltHex, normalized)
                ?: throw IllegalStateException("PBKDF2 failed for NFC UID")
            synchronized(lockSetGuard) {
                if (credentialsEpoch.get() != epochAtStart) {
                    throw IllegalStateException("Lock state changed during NFC save")
                }
                val editor = prefs.edit()
                    .putString(KEY_NFC_SALT, saltHex)
                    .putString(KEY_NFC_HASH, storedHash)
                    .putString(KEY_NFC_LABEL, label.trim())
                    .putInt(KEY_NFC_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                    .putLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                if (enableLock) {
                    val active = prefs.getStringSet(SelfControlLockStore.KEY_ACTIVE_LOCKS, emptySet())
                        .orEmpty()
                        .toMutableSet()
                        .apply { add(SelfControlLockType.NFC_TAG.storageKey) }
                    editor.putStringSet(SelfControlLockStore.KEY_ACTIVE_LOCKS, active)
                }
                editor.commit()
                emergencyHelper.clearKeys(SelfControlLockType.NFC_TAG)
            }
        }
    }

    suspend fun verify(uidHex: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val epochAtStart = credentialsEpoch.get()
            if (getCooldownSeconds() > 0) return@withLock false
            val salt = prefs.getString(KEY_NFC_SALT, null) ?: return@withLock false
            val expectedHash = prefs.getString(KEY_NFC_HASH, null) ?: return@withLock false
            val normalized = uidHex.trim().lowercase(Locale.ROOT)
            val matched = HEX_UID_REGEX.matches(normalized) &&
                normalized.any { it != '0' } &&
                LockHashUtils.verifySecret(salt, normalized, expectedHash, allowLegacySha256 = false)
            synchronized(lockSetGuard) {
                if (credentialsEpoch.get() != epochAtStart) return@synchronized false
                if (matched) {
                    prefs.edit()
                        .putInt(KEY_NFC_FAILED_ATTEMPTS, 0)
                        .putLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                        .putLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                        .commit()
                    true
                } else {
                    val attempts = prefs.getInt(KEY_NFC_FAILED_ATTEMPTS, 0) + 1
                    val editor = prefs.edit().putInt(KEY_NFC_FAILED_ATTEMPTS, attempts)
                    if (attempts >= MAX_FAILED_ATTEMPTS && attempts % MAX_FAILED_ATTEMPTS == 0) {
                        val nowElapsed = elapsedRealtimeProvider()
                        val untilElapsed = nowElapsed + COOLDOWN_DURATION_MS
                        editor
                            .putLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, nowElapsed)
                            .putLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, untilElapsed)
                    }
                    editor.commit()
                    false
                }
            }
        }
    }

    fun getCooldownSeconds(): Int {
        val until = prefs.getLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
        if (until <= 0L) return 0
        val startedElapsed = prefs.getLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, 0L)
        val now = elapsedRealtimeProvider()
        if (now <= 0L) return (COOLDOWN_DURATION_MS / 1000L).toInt()
        if (now < startedElapsed || (until - now) > COOLDOWN_DURATION_MS) {
            synchronized(lockSetGuard) {
                val curUntil = prefs.getLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                val curStarted = prefs.getLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, 0L)
                if (curUntil > 0L && (now < curStarted || (curUntil - now) > COOLDOWN_DURATION_MS)) {
                    prefs.edit()
                        .putLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, now)
                        .putLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, now + COOLDOWN_DURATION_MS)
                        .commit()
                }
            }
            return (COOLDOWN_DURATION_MS / 1000L).toInt()
        }
        if (now >= until) return 0
        val remainingMs = (until - now).coerceAtMost(COOLDOWN_DURATION_MS)
        return ((remainingMs + 999L) / 1000L).toInt()
    }

    fun clearKeys(editor: SharedPreferences.Editor) {
        editor
            .remove(KEY_NFC_SALT)
            .remove(KEY_NFC_HASH)
            .remove(KEY_NFC_LABEL)
            .putInt(KEY_NFC_FAILED_ATTEMPTS, 0)
            .putLong(KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS, 0L)
            .putLong(KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
    }

    companion object {
        private const val KEY_NFC_SALT = "nfc_salt"
        private const val KEY_NFC_HASH = "nfc_hash"
        private const val KEY_NFC_LABEL = "nfc_label"
        private const val KEY_NFC_FAILED_ATTEMPTS = "nfc_failed_attempts"
        private const val KEY_NFC_COOLDOWN_STARTED_ELAPSED_MS = "nfc_cooldown_started_elapsed_ms"
        private const val KEY_NFC_COOLDOWN_UNTIL_ELAPSED_MS = "nfc_cooldown_until_elapsed_ms"

        private val HEX_UID_REGEX = Regex("^[0-9a-f]{8,}$")
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val COOLDOWN_DURATION_MS = 30_000L
    }
}
