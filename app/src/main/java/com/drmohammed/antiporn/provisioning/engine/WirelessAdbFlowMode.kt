package com.drmohammed.antiporn.provisioning.engine

import android.content.Intent

/**
 * Distinguishes between full Device Owner provisioning and the non-destructive
 * Silent Permission Upgrade flow over Wireless Debugging.
 */
enum class WirelessAdbFlowMode {
    DEVICE_OWNER_PROVISIONING,
    SILENT_PERMISSION_UPGRADE;

    companion object {
        const val EXTRA_FLOW_MODE = "extra_wireless_adb_flow_mode"
        const val EXTRA_ALLOW_DIRECT_ENABLE = "extra_allow_direct_enable"
        const val EXTRA_ATTEMPT_TOKEN = "extra_wireless_adb_attempt_token"

        /**
         * Strictly parses [WirelessAdbFlowMode] from [intent], returning `null` for missing or
         * unknown values so security-sensitive routing paths never fail open to Device Owner.
         */
        fun fromIntentOrNull(intent: Intent?): WirelessAdbFlowMode? {
            val raw = intent?.getStringExtra(EXTRA_FLOW_MODE) ?: return null
            return entries.firstOrNull { it.name == raw }
        }

        fun fromIntent(intent: Intent?): WirelessAdbFlowMode =
            fromIntentOrNull(intent) ?: DEVICE_OWNER_PROVISIONING

        fun allowDirectEnableFromIntent(intent: Intent?, defaultValue: Boolean = false): Boolean =
            intent?.getBooleanExtra(EXTRA_ALLOW_DIRECT_ENABLE, defaultValue) ?: defaultValue
    }
}
