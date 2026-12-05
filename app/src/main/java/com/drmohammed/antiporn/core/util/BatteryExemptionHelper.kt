package com.drmohammed.antiporn.core.util

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Coordinates standard Android Battery Optimization Exemption checks, safe system-dialog prompts
 * (without opening full OEM Settings screens), and one-time remote Guardian prompt tracking.
 */
object BatteryExemptionHelper {

    private const val TAG = "AntiPorn_BatteryExempt"
    private const val PREFS_NAME = "hisn_battery_exemption_prefs"
    private const val KEY_PENDING_REMOTE_PROMPT = "pending_remote_battery_prompt"

    private val AGGRESSIVE_OEM_MANUFACTURERS = setOf(
        "xiaomi", "redmi", "poco",
        "huawei", "honor",
        "oppo", "realme", "oneplus",
        "vivo", "iqoo",
        "tecno", "infinix", "itel"
    )

    fun isAggressiveOemRom(manufacturer: String = Build.MANUFACTURER): Boolean {
        val normalized = manufacturer.trim().lowercase(java.util.Locale.ROOT)
        return AGGRESSIVE_OEM_MANUFACTURERS.any { normalized.contains(it) }
    }

    @VisibleForTesting
    internal var isIgnoringOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    internal var sdkIntOverride: Int? = null

    @VisibleForTesting
    internal var launchExemptionOverride: ((Activity) -> Boolean)? = null

    private fun currentSdkInt(): Int = sdkIntOverride ?: Build.VERSION.SDK_INT

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        isIgnoringOverride?.let { return it(context) }
        if (currentSdkInt() < Build.VERSION_CODES.M) return true
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed querying PowerManager.isIgnoringBatteryOptimizations")
            false
        }
    }

    /**
     * Launches the standard Android system dialog (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`)
     * containing only Allow/Deny. Never opens full system Settings to prevent user tampering.
     * Returns true if the dialog intent was launched, false if already exempt or launch failed.
     */
    @SuppressLint("BatteryLife")
    fun requestExemptionIfNeeded(activity: Activity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (currentSdkInt() < Build.VERSION_CODES.M) return false
        if (isIgnoringBatteryOptimizations(activity)) return false

        launchExemptionOverride?.let { return it(activity) }

        return runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
            true
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed launching ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS dialog")
        }.getOrDefault(false)
    }

    fun markPendingRemotePrompt(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (isIgnoringBatteryOptimizations(appCtx)) {
            clearPendingRemotePrompt(appCtx)
            return
        }
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_REMOTE_PROMPT, true)
            .apply()
    }

    fun hasPendingRemotePrompt(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PENDING_REMOTE_PROMPT, false)
    }

    fun clearPendingRemotePrompt(context: Context) {
        val appCtx = context.applicationContext ?: context
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_REMOTE_PROMPT)
            .apply()
    }

    /**
     * Atomically consumes the one-time remote prompt flag and launches the system dialog
     * if the device is not already exempt.
     */
    fun consumePendingRemotePromptIfNeeded(activity: Activity): Boolean {
        val appCtx = activity.applicationContext ?: activity
        if (!hasPendingRemotePrompt(appCtx)) return false
        if (isIgnoringBatteryOptimizations(appCtx)) {
            clearPendingRemotePrompt(appCtx)
            return false
        }
        val launched = requestExemptionIfNeeded(activity)
        if (launched) {
            clearPendingRemotePrompt(appCtx)
        }
        return launched
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        isIgnoringOverride = null
        sdkIntOverride = null
        launchExemptionOverride = null
    }
}
