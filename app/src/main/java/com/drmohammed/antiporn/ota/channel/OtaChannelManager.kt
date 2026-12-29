package com.drmohammed.antiporn.ota.channel

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * Manages the user's OTA release channel preference (Stable vs Beta) and
 * anonymous telemetry upload tracking state.
 */
object OtaChannelManager {

    private const val PREFS_NAME = "hisn_ota_channel_prefs"
    private const val KEY_IS_BETA_ENABLED = "is_beta_enabled"
    private const val KEY_BETA_CONSENT_TIMESTAMP_MS = "beta_consent_timestamp_ms"
    private const val KEY_ANONYMOUS_INSTALL_ID = "anonymous_install_id"
    private const val KEY_LAST_UPLOADED_CRASH_TIME_MS = "last_uploaded_crash_time_ms"
    private const val KEY_LAST_UPLOADED_FAILURE_EVENT_ID = "last_uploaded_failure_event_id"

    enum class OtaChannel(val wireName: String) {
        STABLE("stable"),
        BETA("beta")
    }

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getChannel(context: Context): OtaChannel {
        return if (isBetaEnabled(context)) OtaChannel.BETA else OtaChannel.STABLE
    }

    fun isBetaEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_IS_BETA_ENABLED, false)
    }

    fun setBetaEnabled(context: Context, enabled: Boolean) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_IS_BETA_ENABLED, enabled)
        if (enabled) {
            editor.putLong(KEY_BETA_CONSENT_TIMESTAMP_MS, System.currentTimeMillis())
        }
        editor.apply()
    }

    fun getOrCreateAnonymousInstallId(context: Context): String {
        val sharedPrefs = prefs(context)
        val existing = sharedPrefs.getString(KEY_ANONYMOUS_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val generated = UUID.randomUUID().toString()
        sharedPrefs.edit().putString(KEY_ANONYMOUS_INSTALL_ID, generated).apply()
        return generated
    }

    fun getLastUploadedCrashTimeMs(context: Context): Long {
        return prefs(context).getLong(KEY_LAST_UPLOADED_CRASH_TIME_MS, 0L)
    }

    fun setLastUploadedCrashTimeMs(context: Context, timeMs: Long) {
        prefs(context).edit().putLong(KEY_LAST_UPLOADED_CRASH_TIME_MS, timeMs).apply()
    }

    fun getLastUploadedFailureEventId(context: Context): Long {
        return prefs(context).getLong(KEY_LAST_UPLOADED_FAILURE_EVENT_ID, 0L)
    }

    private val watermarkLock = Any()

    fun setLastUploadedFailureEventId(context: Context, eventId: Long) {
        synchronized(watermarkLock) {
            val current = getLastUploadedFailureEventId(context)
            if (eventId > current) {
                prefs(context).edit().putLong(KEY_LAST_UPLOADED_FAILURE_EVENT_ID, eventId).apply()
            }
        }
    }
}
