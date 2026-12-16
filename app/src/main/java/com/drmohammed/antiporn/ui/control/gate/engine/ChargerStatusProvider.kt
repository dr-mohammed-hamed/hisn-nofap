package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

interface ChargerStatusProvider {
    fun isCharging(): Boolean
}

class AndroidChargerStatusProvider(
    private val context: Context
) : ChargerStatusProvider {

    override fun isCharging(): Boolean {
        val appContext = context.applicationContext ?: context
        val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return (plugged and CHARGING_MASK) != 0
    }

    private companion object {
        private const val CHARGING_MASK =
            BatteryManager.BATTERY_PLUGGED_AC or
                BatteryManager.BATTERY_PLUGGED_USB or
                BatteryManager.BATTERY_PLUGGED_WIRELESS
    }
}
