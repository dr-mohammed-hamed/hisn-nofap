package com.drmohammed.antiporn.ui.control.other

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.shields.KspFeedbackCategory
import com.drmohammed.antiporn.shields.KspFeedbackSnapshot
import com.drmohammed.antiporn.shields.KspFeedbackStore
import com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper
import com.google.android.material.button.MaterialButton
import timber.log.Timber

data class KspUiState(
    val storeLaunchable: Boolean,
    val isBatteryExempt: Boolean,
    val feedback: KspFeedbackSnapshot
)

/**
 * Isolates Samsung Knox Service Plugin (KSP) diagnostics, error banner rendering,
 * battery optimization hints, and direct app/settings launch helpers out of OtherSettingsActivity.
 */
object OtherSettingsKspUiHelper {

    private const val TAG = "OtherSettingsKspUi"

    fun loadLocalKspUiState(context: Context, policyShowGalaxyStore: Boolean = false): KspUiState {
        val appContext = context.applicationContext ?: context
        val storeLaunchable = runCatching {
            appContext.packageManager
                ?.getLaunchIntentForPackage(SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE) != null
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed checking Galaxy Store launch intent")
        }.getOrDefault(false)

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isBatteryExempt = runCatching {
            powerManager?.isIgnoringBatteryOptimizations(SamsungGalaxyStoreHelper.KSP_PACKAGE) ?: true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed checking KSP battery optimization status")
        }.getOrDefault(true)

        val feedback = if (policyShowGalaxyStore && storeLaunchable) {
            SamsungGalaxyStoreHelper.clearDebugModeIfStoreVisible(appContext, true)
            KspFeedbackStore.clear(appContext)
            KspFeedbackSnapshot()
        } else {
            KspFeedbackStore.readLatest(appContext)
        }
        return KspUiState(
            storeLaunchable = storeLaunchable,
            isBatteryExempt = isBatteryExempt,
            feedback = feedback
        )
    }

    fun hideAllDiagnosticsViews(
        btnKspDiagnose: MaterialButton,
        tvKspFeedbackBanner: TextView,
        btnKspRetryWithBypass: MaterialButton,
        tvKspBatteryHint: TextView,
        btnKspBatterySettings: MaterialButton,
        btnKspOpenApp: MaterialButton
    ) {
        btnKspDiagnose.visibility = View.GONE
        tvKspFeedbackBanner.visibility = View.GONE
        btnKspRetryWithBypass.visibility = View.GONE
        tvKspBatteryHint.visibility = View.GONE
        btnKspBatterySettings.visibility = View.GONE
        btnKspOpenApp.visibility = View.GONE
    }

    fun applyLocalDiagnosticsViews(
        context: Context,
        isRemote: Boolean,
        isPolicySavedVisible: Boolean,
        isKspInstalled: Boolean,
        state: KspUiState,
        btnKspDiagnose: MaterialButton,
        tvKspFeedbackBanner: TextView,
        btnKspRetryWithBypass: MaterialButton,
        tvKspBatteryHint: TextView,
        btnKspBatterySettings: MaterialButton,
        btnKspOpenApp: MaterialButton
    ) {
        if (isRemote || !isPolicySavedVisible || !isKspInstalled || state.storeLaunchable) {
            hideAllDiagnosticsViews(
                btnKspDiagnose = btnKspDiagnose,
                tvKspFeedbackBanner = tvKspFeedbackBanner,
                btnKspRetryWithBypass = btnKspRetryWithBypass,
                tvKspBatteryHint = tvKspBatteryHint,
                btnKspBatterySettings = btnKspBatterySettings,
                btnKspOpenApp = btnKspOpenApp
            )
            return
        }

        btnKspDiagnose.visibility = View.VISIBLE
        btnKspOpenApp.visibility = View.VISIBLE

        val showBatteryHint = !state.isBatteryExempt
        tvKspBatteryHint.visibility = if (showBatteryHint) View.VISIBLE else View.GONE
        btnKspBatterySettings.visibility = if (showBatteryHint) View.VISIBLE else View.GONE

        when (state.feedback.category) {
            KspFeedbackCategory.LICENSE_NETWORK_ERROR -> {
                val code = state.feedback.errorCode.ifBlank { "13008" }
                tvKspFeedbackBanner.text = context.getString(R.string.ksp_error_network_13008, code)
                tvKspFeedbackBanner.visibility = View.VISIBLE
                btnKspRetryWithBypass.visibility = View.VISIBLE
            }
            KspFeedbackCategory.SCHEMA_ERROR,
            KspFeedbackCategory.OTHER_ERROR -> {
                val code = state.feedback.errorCode.ifBlank { "?" }
                tvKspFeedbackBanner.text = context.getString(R.string.ksp_error_generic, code)
                tvKspFeedbackBanner.visibility = View.VISIBLE
                btnKspRetryWithBypass.visibility = View.GONE
            }
            KspFeedbackCategory.NONE,
            KspFeedbackCategory.SUCCESS -> {
                tvKspFeedbackBanner.visibility = View.GONE
                btnKspRetryWithBypass.visibility = View.GONE
            }
        }
    }

    fun openKspApp(activity: Activity) {
        val launched = runCatching {
            val intent = activity.packageManager
                ?.getLaunchIntentForPackage(SamsungGalaxyStoreHelper.KSP_PACKAGE)
                ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            if (intent != null) {
                activity.startActivity(intent)
                true
            } else {
                false
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed opening Knox Service Plugin app")
        }.getOrDefault(false)

        if (!launched) {
            Toast.makeText(activity.applicationContext, R.string.toast_unable_to_open_link, Toast.LENGTH_SHORT).show()
        }
    }

    fun openKspBatterySettings(activity: Activity) {
        val opened = runCatching {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${SamsungGalaxyStoreHelper.KSP_PACKAGE}")
            )
            activity.startActivity(intent)
            true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed opening KSP app details settings")
        }.getOrDefault(false)

        if (!opened) {
            Toast.makeText(activity.applicationContext, R.string.toast_unable_to_open_link, Toast.LENGTH_SHORT).show()
        }
    }
}
