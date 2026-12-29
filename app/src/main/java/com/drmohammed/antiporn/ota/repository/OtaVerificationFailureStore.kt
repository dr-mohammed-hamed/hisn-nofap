package com.drmohammed.antiporn.ota.repository

import android.content.Context
import android.content.SharedPreferences
import timber.log.Timber

/**
 * Tracks terminal OTA verification failures (such as UNTRUSTED_SIGNER_CERT) so background
 * auto-updates do not repeatedly re-download the same failing package in a tight loop.
 *
 * Quarantine expires automatically after [DEFAULT_COOLDOWN_MS] (12 hours) and is cleared
 * immediately when the remote versionCode or expected SHA-256 hash changes, or when the
 * user triggers a manual update / retry / re-download.
 */
object OtaVerificationFailureStore {

    private const val TAG = "AntiPorn_OtaVerifyStore"
    private const val PREFS_NAME = "hisn_ota_install_state"
    private const val KEY_FAILED_VERSION_CODE = "verify_failed_version_code"
    private const val KEY_FAILED_SHA256 = "verify_failed_sha256"
    private const val KEY_FAILED_REASON = "verify_failed_reason"
    private const val KEY_FAILED_AT_MS = "verify_failed_at_ms"

    const val DEFAULT_COOLDOWN_MS = 12L * 60L * 60L * 1000L

    private val lock = Any()

    data class FailureRecord(
        val versionCode: Long,
        val expectedSha256: String,
        val reason: String,
        val failedAtMs: Long
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun recordFailure(
        context: Context,
        versionCode: Long,
        expectedSha256: String?,
        reason: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val normalizedHash = expectedSha256?.trim()?.lowercase().orEmpty()
        synchronized(lock) {
            runCatching {
                val committed = prefs(context).edit()
                    .putLong(KEY_FAILED_VERSION_CODE, versionCode)
                    .putString(KEY_FAILED_SHA256, normalizedHash)
                    .putString(KEY_FAILED_REASON, reason)
                    .putLong(KEY_FAILED_AT_MS, nowMs)
                    .commit()
                if (!committed) {
                    Timber.tag(TAG).w("SharedPreferences.commit() returned false when persisting OTA failure")
                }
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed persisting OTA verification failure record")
            }
        }
    }

    fun getFailure(context: Context): FailureRecord? = synchronized(lock) {
        runCatching {
            val sp = prefs(context)
            val versionCode = sp.getLong(KEY_FAILED_VERSION_CODE, -1L)
            if (versionCode <= 0L) return@runCatching null
            FailureRecord(
                versionCode = versionCode,
                expectedSha256 = sp.getString(KEY_FAILED_SHA256, "").orEmpty(),
                reason = sp.getString(KEY_FAILED_REASON, "").orEmpty(),
                failedAtMs = sp.getLong(KEY_FAILED_AT_MS, 0L)
            )
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed reading OTA verification failure record")
        }.getOrNull()
    }

    fun clear(context: Context) {
        synchronized(lock) {
            runCatching {
                val committed = prefs(context).edit()
                    .remove(KEY_FAILED_VERSION_CODE)
                    .remove(KEY_FAILED_SHA256)
                    .remove(KEY_FAILED_REASON)
                    .remove(KEY_FAILED_AT_MS)
                    .commit()
                if (!committed) {
                    Timber.tag(TAG).w("SharedPreferences.commit() returned false when clearing OTA failure")
                }
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed clearing OTA verification failure record")
            }
        }
    }

    /**
     * Pure quarantine check exposed for deterministic JVM unit testing.
     */
    internal fun isQuarantined(
        record: FailureRecord?,
        targetVersionCode: Long,
        targetSha256: String?,
        nowMs: Long,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): Boolean {
        if (record == null) return false
        if (record.versionCode != targetVersionCode) return false
        val normalizedTarget = targetSha256?.trim()?.lowercase().orEmpty()
        if (record.expectedSha256 != normalizedTarget) return false
        val elapsed = nowMs - record.failedAtMs
        // Keep quarantine active on minor backward clock adjustments instead of failing open.
        if (elapsed < 0L) return (-elapsed) < cooldownMs
        return elapsed < cooldownMs
    }

    fun isQuarantined(
        context: Context,
        targetVersionCode: Long,
        targetSha256: String?,
        nowMs: Long = System.currentTimeMillis(),
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): Boolean {
        return isQuarantined(
            record = getFailure(context),
            targetVersionCode = targetVersionCode,
            targetSha256 = targetSha256,
            nowMs = nowMs,
            cooldownMs = cooldownMs
        )
    }

    /**
     * Returns true for non-transient verification failure codes that must not trigger
     * rapid background retries in WorkManager.
     */
    fun isTerminalVerificationReason(reason: String?): Boolean {
        if (reason.isNullOrBlank()) return false
        return reason == "UNTRUSTED_SIGNER_CERT" ||
            reason == "PACKAGE_MISMATCH" ||
            reason == "VERSION_CODE_MISMATCH" ||
            reason == "MISSING_SHA256" ||
            reason == "QUARANTINED"
    }
}
