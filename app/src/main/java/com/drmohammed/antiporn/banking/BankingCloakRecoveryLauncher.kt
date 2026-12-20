package com.drmohammed.antiporn.banking

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import timber.log.Timber

/**
 * Launches the post-banking-session Accessibility recovery UI:
 * prefers the Silent Activation onboarding flow when eligible, falling back
 * to Android Accessibility Settings.
 */
internal object BankingCloakRecoveryLauncher {

    private const val TAG = "AntiPorn_BankingRecovery"

    fun openPostSessionRecoveryUi(context: Context) {
        val appContext = context.applicationContext ?: context
        if (SilentActivationEligibility.isEligible(appContext)) {
            try {
                val onboardingIntent = Intent(appContext, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(
                        MainActivity.EXTRA_OPEN_A11Y_ONBOARDING_REASON,
                        AccessibilityOnboardingBottomSheet.REASON_GENERAL
                    )
                    putExtra(
                        BankingShortcutHelper.EXTRA_LAUNCH_TOKEN,
                        BankingShortcutHelper.getOrCreateLaunchToken(appContext)
                    )
                }
                appContext.startActivity(onboardingIntent)
                Timber.tag(TAG).i("Opened MainActivity A11y onboarding after banking session")
                return
            } catch (e: Exception) {
                Timber.tag(TAG).w(
                    e,
                    "Failed opening MainActivity A11y onboarding after banking session; falling back to Settings"
                )
            }
        }

        try {
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(settingsIntent)
            Timber.tag(TAG).i("Opened Android Accessibility Settings after banking session")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening Android Accessibility Settings after banking session")
        }
    }
}
