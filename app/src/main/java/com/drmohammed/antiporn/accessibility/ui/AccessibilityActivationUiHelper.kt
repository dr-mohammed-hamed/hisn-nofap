package com.drmohammed.antiporn.accessibility.ui

import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared UI helper for shield settings activities that request silent-first Accessibility activation
 * with in-flight double-tap protection and safe fallback to [AccessibilityOnboardingBottomSheet].
 */
class AccessibilityActivationUiHelper {

    private var activeJob: Job? = null

    fun requestActivationOrShowSheet(
        activity: FragmentActivity,
        reason: String,
        source: String,
        onRefreshStatus: () -> Unit,
        onSheetShown: () -> Unit
    ) {
        if (activeJob?.isActive == true) return
        val appCtx = activity.applicationContext ?: activity
        activeJob = activity.lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    AccessibilityActivationGate.ensureActivatedOrRequireManual(
                        context = appCtx,
                        allowDirectEnableWhenPolicyNotRequired = true,
                        source = source
                    )
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                when (outcome) {
                    AccessibilityActivationOutcome.ENABLED_SILENTLY -> {
                        onRefreshStatus()
                        Toast.makeText(
                            appCtx,
                            R.string.a11y_onboarding_enabled_success_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    AccessibilityActivationOutcome.ALREADY_PROTECTED,
                    AccessibilityActivationOutcome.NOT_REQUIRED,
                    AccessibilityActivationOutcome.CLOAKED -> {
                        onRefreshStatus()
                    }
                    AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION -> {
                        val shown = AccessibilityOnboardingBottomSheet.showIfNotShowing(
                            fragmentManager = activity.supportFragmentManager,
                            reason = reason,
                            allowDirectEnable = true
                        )
                        if (shown) {
                            onSheetShown()
                        }
                    }
                }
            } finally {
                activeJob = null
            }
        }
    }
}
