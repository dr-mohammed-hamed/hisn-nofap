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

        fun fromIntent(intent: Intent?): WirelessAdbFlowMode {
            val raw = intent?.getStringExtra(EXTRA_FLOW_MODE) ?: return DEVICE_OWNER_PROVISIONING
            return entries.firstOrNull { it.name == raw } ?: DEVICE_OWNER_PROVISIONING
        }

        fun allowDirectEnableFromIntent(intent: Intent?, defaultValue: Boolean = false): Boolean =
            intent?.getBooleanExtra(EXTRA_ALLOW_DIRECT_ENABLE, defaultValue) ?: defaultValue
    }
}
