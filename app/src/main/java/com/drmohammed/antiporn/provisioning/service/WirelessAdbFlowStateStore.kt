package com.drmohammed.antiporn.provisioning.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import timber.log.Timber

/**
 * Persists and restores the active wireless ADB flow mode, direct-enable flag, and attempt token
 * for [AdbPairingNotificationService], and cancels superseded mode reply [PendingIntent]s.
 */
internal object WirelessAdbFlowStateStore {

    private const val TAG = "AntiPorn_FlowStore"
    private const val FLOW_STATE_PREFS = "adb_pairing_flow_state_prefs"
    private const val KEY_PERSISTED_FLOW_MODE = "persisted_flow_mode"
    private const val KEY_PERSISTED_ALLOW_DIRECT_ENABLE = "persisted_allow_direct_enable"
    private const val KEY_PERSISTED_ATTEMPT_TOKEN = "persisted_attempt_token"

    data class PersistedFlowState(
        val flowMode: WirelessAdbFlowMode,
        val allowDirectEnable: Boolean,
        val attemptToken: String
    )

    fun persist(context: Context, mode: WirelessAdbFlowMode, allowDirectEnable: Boolean, attemptToken: String) {
        try {
            context.getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PERSISTED_FLOW_MODE, mode.name)
                .putBoolean(KEY_PERSISTED_ALLOW_DIRECT_ENABLE, allowDirectEnable)
                .putString(KEY_PERSISTED_ATTEMPT_TOKEN, attemptToken)
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting wireless ADB flow state")
        }
    }

    fun restore(context: Context): PersistedFlowState? = try {
        val prefs = context.getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
        val savedName = prefs.getString(KEY_PERSISTED_FLOW_MODE, null)
        val flowMode = savedName?.let { raw ->
            WirelessAdbFlowMode.entries.firstOrNull { it.name == raw }
        } ?: WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING
        val allowDirectEnable = prefs.getBoolean(KEY_PERSISTED_ALLOW_DIRECT_ENABLE, false)
        val attemptToken = prefs.getString(KEY_PERSISTED_ATTEMPT_TOKEN, "").orEmpty()
        PersistedFlowState(flowMode, allowDirectEnable, attemptToken)
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed restoring persisted wireless ADB flow state")
        null
    }

    fun clear(context: Context) {
        try {
            context.getSharedPreferences(FLOW_STATE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing persisted wireless ADB flow state")
        }
    }

    fun cancelPendingIntentForMode(context: Context, mode: WirelessAdbFlowMode) {
        try {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = AdbPairingNotificationService.submitActionForMode(mode)
            }
            val requestCode = AdbPairingNotificationService.replyRequestCodeForMode(mode)
            val flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_MUTABLE
            val existing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, requestCode, intent, flags)
            } else {
                PendingIntent.getService(context, requestCode, intent, flags)
            }
            existing?.cancel()
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Unable to cancel previous mode PendingIntent (mode=%s)", mode.name)
        }
    }
}
