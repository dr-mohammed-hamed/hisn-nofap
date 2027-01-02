package com.drmohammed.antiporn.banking

import android.app.Activity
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

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var settingsIntentFactoryOverride: (() -> Intent)? = null

    fun openPostSessionRecoveryUi(
        context: Context,
        isSilentEligible: Boolean? = null,
        launchToken: String? = null,
        requireLiveActivity: Boolean = false
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val liveActivity = context as? Activity
        val useLiveActivity = liveActivity != null && !liveActivity.isFinishing && !liveActivity.isDestroyed
        if (requireLiveActivity && !useLiveActivity) {
            Timber.tag(TAG).w("Caller activity is no longer live on Main; skipping post-banking recovery UI")
            return false
        }
        val launchContext: Context = if (useLiveActivity) liveActivity else appContext

        val eligible = isSilentEligible ?: SilentActivationEligibility.isEligible(appContext)
        if (eligible && !launchToken.isNullOrBlank()) {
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
                        launchToken
                    )
                }
                launchContext.startActivity(onboardingIntent)
                Timber.tag(TAG).i("Opened MainActivity A11y onboarding after banking session (fromActivity=$useLiveActivity)")
                return true
            } catch (e: Exception) {
                Timber.tag(TAG).w(
                    e,
                    "Failed opening MainActivity A11y onboarding after banking session; falling back to Settings"
                )
            }
        }

        return try {
            val settingsIntent = settingsIntentFactoryOverride?.invoke()
                ?: Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    // Always launch in a separate task so Android Settings is never trapped inside
                    // SafeBankingLauncherActivity's excludeFromRecents="true" root task.
                    // Android 14-16 BAL exemption comes from calling liveActivity.startActivity(...).
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            launchContext.startActivity(settingsIntent)
            Timber.tag(TAG).i("Opened Android Accessibility Settings after banking session (fromActivity=$useLiveActivity)")
            true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening Android Accessibility Settings after banking session")
            false
        }
    }
}
