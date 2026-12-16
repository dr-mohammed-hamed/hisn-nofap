package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockMode
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.EmergencyDelayBounds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import timber.log.Timber

internal object LegacyLockMigrator {
    private const val TAG = "LegacyLockMigrator"
    const val KEY_LEGACY_MIGRATED_V2 = "legacy_migrated_v2"

    fun migrateIfNeeded(
        prefs: SharedPreferences,
        qrManager: SelfControlQrManager?,
        legacyPrefs: SelfControlLockPrefs,
        rawPrefs: SharedPreferences?,
        elapsedRealtimeProvider: () -> Long
    ) {
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED_V2, false)) return
        val legacyMode = legacyPrefs.getLockMode()
        val migrated = mutableSetOf<SelfControlLockType>()
        val editor = prefs.edit().putBoolean(KEY_LEGACY_MIGRATED_V2, true)

        if (qrManager?.isQrLockEnabled() == true) {
            migrated.add(SelfControlLockType.QR_CODE)
        } else if (legacyMode == SelfControlLockMode.QR) {
            if (qrManager != null && qrManager.hasToken()) {
                qrManager.setQrLockEnabled(true)
                migrated.add(SelfControlLockType.QR_CODE)
                Timber.tag(TAG).w("Synced legacy QR mode to QrManager during v2 migration")
            } else {
                Timber.tag(TAG).w("Legacy QR mode had no token during v2 migration; skipping QR lock")
            }
        }

        if (legacyMode == SelfControlLockMode.TEXT_CHALLENGE) {
            migrated.add(SelfControlLockType.MOTIVATIONAL_PARAGRAPH)
        }

        if (legacyMode == SelfControlLockMode.PIN && legacyPrefs.hasPinConfigured()) {
            val salt = rawPrefs?.getString(SelfControlLockPrefs.KEY_PIN_SALT, null)
            val hash = rawPrefs?.getString(SelfControlLockPrefs.KEY_PIN_HASH, null)
            if (!salt.isNullOrBlank() && !hash.isNullOrBlank()) {
                editor
                    .putString(SecretCodeCredentialStore.KEY_SECRET_SALT, salt)
                    .putString(SecretCodeCredentialStore.KEY_SECRET_HASH, hash)
                    .putBoolean(SecretCodeCredentialStore.KEY_SECRET_IS_LEGACY_PIN, true)
                val failed = rawPrefs.getInt(SelfControlLockPrefs.KEY_PIN_FAILED_ATTEMPTS, 0)
                val cooldownUntil = rawPrefs.getLong(SelfControlLockPrefs.KEY_PIN_COOLDOWN_UNTIL_ELAPSED_MS, 0L)
                if (failed > 0) editor.putInt(SecretCodeCredentialStore.KEY_SECRET_FAILED_ATTEMPTS, failed)
                val nowElapsed = elapsedRealtimeProvider()
                if (cooldownUntil > nowElapsed) {
                    editor
                        .putLong(SecretCodeCredentialStore.KEY_SECRET_COOLDOWN_STARTED_ELAPSED_MS, nowElapsed)
                        .putLong(SecretCodeCredentialStore.KEY_SECRET_COOLDOWN_UNTIL_ELAPSED_MS, cooldownUntil)
                        .putLong(
                            SecretCodeCredentialStore.KEY_SECRET_COOLDOWN_DURATION_MS,
                            (cooldownUntil - nowElapsed).coerceAtMost(60_000L)
                        )
                }

                val legacyRecoveryReqAt = rawPrefs.getLong(SelfControlLockPrefs.KEY_PIN_RECOVERY_REQUESTED_AT_MS, 0L)
                if (legacyRecoveryReqAt > 0L) {
                    val prefix = "emg_${SelfControlLockType.RANDOM_SECRET_CODE.storageKey}"
                    // Treat migrated recovery timestamp conservatively as offline monotonic to avoid clock-bypass
                    editor
                        .putLong("${prefix}_req_at", 0L)
                        .putLong("${prefix}_req_elapsed", elapsedRealtimeProvider())
                        .putLong("${prefix}_accum_elapsed", 0L)
                        .putBoolean("${prefix}_offline", true)
                }
                migrated.add(SelfControlLockType.RANDOM_SECRET_CODE)
            } else {
                Timber.tag(TAG).e("Legacy PIN mode reported configured but salt/hash was blank during v2 migration")
            }
        }

        if (migrated.isNotEmpty()) {
            editor.putStringSet(SelfControlLockStore.KEY_ACTIVE_LOCKS, migrated.map { it.storageKey }.toSet())
        }
        if (qrManager != null) {
            val qrDelay = qrManager.getEmergencyDelayHours()
                .coerceIn(EmergencyDelayBounds.MIN_HOURS, EmergencyDelayBounds.MAX_HOURS)
            editor.putInt(SelfControlLockStore.KEY_EMERGENCY_DELAY_HOURS, qrDelay)
        }
        editor.commit()
    }
}
