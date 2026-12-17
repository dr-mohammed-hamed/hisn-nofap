package com.drmohammed.antiporn.core.util

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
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
    private const val KEY_COLOROS_OSTOP_GUIDANCE_DISMISSED = "coloros_ostop_guidance_dismissed"
    private const val KEY_HOME_NOTICE_DISMISSED_PERMANENT = "home_battery_notice_dismissed_permanent"
    private const val KEY_HOME_NOTICE_SUPPRESSED_UNTIL = "home_battery_notice_suppressed_until"
    private const val KEY_OEM_MANUAL_CONFIRMED = "oem_manual_battery_confirmed"
    private const val KEY_HOME_EXEMPTION_NOOP_COUNT = "home_battery_exemption_noop_count"

    const val SUPERVISED_NOTICE_SUPPRESSION_MS = 24L * 60L * 60L * 1000L

    private val COLOROS_FAMILY_MANUFACTURERS = setOf(
        "oppo", "realme", "oneplus"
    )

    private val AGGRESSIVE_OEM_MANUFACTURERS = setOf(
        "xiaomi", "redmi", "poco",
        "huawei", "honor",
        "oppo", "realme", "oneplus",
        "vivo", "iqoo",
        "tecno", "infinix", "itel"
    )

    fun isAggressiveOemRom(manufacturer: String? = manufacturerOverride ?: Build.MANUFACTURER): Boolean {
        val normalized = (manufacturer ?: "").trim().lowercase(java.util.Locale.ROOT)
        return AGGRESSIVE_OEM_MANUFACTURERS.any { normalized.contains(it) }
    }

    fun isColorOsFamily(manufacturer: String? = manufacturerOverride ?: Build.MANUFACTURER): Boolean {
        val normalized = (manufacturer ?: "").trim().lowercase(java.util.Locale.ROOT)
        return COLOROS_FAMILY_MANUFACTURERS.any { normalized.contains(it) }
    }

    @VisibleForTesting
    internal var isIgnoringOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    internal var sdkIntOverride: Int? = null

    @VisibleForTesting
    internal var launchExemptionOverride: ((Activity) -> Boolean)? = null

    @VisibleForTesting
    internal var manufacturerOverride: String? = null

    @VisibleForTesting
    internal var recentOStopExitOverride: ((Context) -> Boolean)? = null

    @VisibleForTesting
    internal var clockOverride: (() -> Long)? = null

    private fun currentSdkInt(): Int = sdkIntOverride ?: Build.VERSION.SDK_INT

    private fun nowMs(): Long = clockOverride?.invoke() ?: System.currentTimeMillis()

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    @SuppressLint("BatteryLife")
    fun buildExemptionIntent(context: Context): Intent? {
        if (currentSdkInt() < Build.VERSION_CODES.M) return null
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    /**
     * Builds a scoped fallback intent for manual battery exemption without ever falling back
     * to general device Settings (`Settings.ACTION_SETTINGS`) to prevent user tampering.
     * Prefers `ACTION_APPLICATION_DETAILS_SETTINGS` for this package so the user lands directly
     * on Hisn's own App Info screen (Battery -> Allow background activity) without searching.
     */
    fun buildScopedBatteryFallbackIntent(context: Context): Intent? {
        val pm = context.packageManager ?: return null
        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
        if (appDetailsIntent.resolveActivity(pm) != null) {
            return appDetailsIntent
        }
        if (currentSdkInt() >= Build.VERSION_CODES.M) {
            val batterySettingsIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            if (batterySettingsIntent.resolveActivity(pm) != null) {
                return batterySettingsIntent
            }
        }
        return null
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
            val intent = buildExemptionIntent(activity) ?: return false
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

    @SuppressLint("NewApi")
    fun hasRecentOStopExit(context: Context): Boolean {
        recentOStopExitOverride?.let { return it(context) }
        if (currentSdkInt() < Build.VERSION_CODES.R) return false
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val reasons = am?.getHistoricalProcessExitReasons(context.packageName, 0, 10) ?: return false
            reasons.any {
                it != null &&
                    it.processName == context.packageName &&
                    it.description?.contains("o-stop", ignoreCase = true) == true
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed querying ActivityManager.getHistoricalProcessExitReasons")
            false
        }
    }

    private fun isColorOsOStopGuidanceDismissed(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COLOROS_OSTOP_GUIDANCE_DISMISSED, false)
    }

    fun markColorOsOStopGuidanceDismissed(context: Context) {
        val appCtx = context.applicationContext ?: context
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COLOROS_OSTOP_GUIDANCE_DISMISSED, true)
            .apply()
    }

    fun shouldShowColorOsOStopGuidance(context: Context): Boolean {
        val manufacturer = manufacturerOverride ?: Build.MANUFACTURER
        if (!isColorOsFamily(manufacturer)) return false
        if (isColorOsOStopGuidanceDismissed(context)) return false
        return hasRecentOStopExit(context)
    }

    fun shouldShowHomeBatteryNotice(
        context: Context,
        needsBackgroundExemption: Boolean,
        isSupervised: Boolean,
        nowMs: Long = this.nowMs(),
        manufacturer: String? = manufacturerOverride ?: Build.MANUFACTURER
    ): Boolean {
        if (!needsBackgroundExemption) return false
        if (isIgnoringBatteryOptimizations(context)) {
            clearHomeNoticeSuppression(context)
            return false
        }
        val sharedPrefs = prefs(context)
        if (!isSupervised && isAggressiveOemRom(manufacturer) &&
            sharedPrefs.getBoolean(KEY_OEM_MANUAL_CONFIRMED, false)
        ) {
            if (hasRecentOStopExit(context)) {
                commitOrApply(sharedPrefs.edit().remove(KEY_OEM_MANUAL_CONFIRMED))
            } else {
                return false
            }
        }
        val suppressedUntil = sharedPrefs.getLong(KEY_HOME_NOTICE_SUPPRESSED_UNTIL, 0L)
        if (suppressedUntil > nowMs && suppressedUntil - nowMs <= SUPERVISED_NOTICE_SUPPRESSION_MS) {
            return false
        }
        return true
    }

    private fun commitOrApply(editor: android.content.SharedPreferences.Editor) {
        val isMainThread = try {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && Looper.myLooper() == mainLooper
        } catch (_: RuntimeException) {
            // JVM unit tests without Robolectric do not mock Looper; fall back to apply().
            true
        }
        if (isMainThread) {
            editor.apply()
        } else {
            @Suppress("UseKtx")
            editor.commit()
        }
    }

    fun recordExemptionAttemptNoOp(
        context: Context,
        manufacturer: String = manufacturerOverride ?: Build.MANUFACTURER
    ): Boolean {
        val sharedPrefs = prefs(context)
        val newCount = sharedPrefs.getInt(KEY_HOME_EXEMPTION_NOOP_COUNT, 0) + 1
        commitOrApply(sharedPrefs.edit().putInt(KEY_HOME_EXEMPTION_NOOP_COUNT, newCount))
        val threshold = if (isAggressiveOemRom(manufacturer)) 1 else 2
        return newCount >= threshold
    }

    fun markHomeNoticeAcknowledged(
        context: Context,
        isSupervised: Boolean,
        nowMs: Long = this.nowMs(),
        manufacturer: String? = manufacturerOverride ?: Build.MANUFACTURER
    ) {
        val editor = prefs(context).edit()
            .remove(KEY_HOME_NOTICE_DISMISSED_PERMANENT)
        if (!isSupervised && isAggressiveOemRom(manufacturer)) {
            editor.putBoolean(KEY_OEM_MANUAL_CONFIRMED, true)
                .remove(KEY_HOME_NOTICE_SUPPRESSED_UNTIL)
        } else {
            editor.putLong(KEY_HOME_NOTICE_SUPPRESSED_UNTIL, nowMs + SUPERVISED_NOTICE_SUPPRESSION_MS)
        }
        commitOrApply(editor)
    }

    fun clearHomeNoticeSuppression(context: Context) {
        val editor = prefs(context).edit()
            .remove(KEY_HOME_NOTICE_DISMISSED_PERMANENT)
            .remove(KEY_HOME_NOTICE_SUPPRESSED_UNTIL)
            .remove(KEY_OEM_MANUAL_CONFIRMED)
            .remove(KEY_HOME_EXEMPTION_NOOP_COUNT)
        commitOrApply(editor)
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        isIgnoringOverride = null
        sdkIntOverride = null
        launchExemptionOverride = null
        manufacturerOverride = null
        recentOStopExitOverride = null
        clockOverride = null
    }
}
