package com.drmohammed.antiporn.pageshield.ui

import android.content.res.ColorStateList
import android.view.View
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus
import com.drmohammed.antiporn.databinding.ActivityPageShieldSettingsBinding
import com.google.android.material.color.MaterialColors

/**
 * Renders the PageShield engine runtime status banner and hides the legacy remote warning card
 * using semantic Material / Hisn theme attributes.
 */
internal object PageShieldEngineStatusBinder {

    fun bind(binding: ActivityPageShieldSettingsBinding, state: PageShieldSettingsUiState) {
        val root = binding.root
        val greenColor = MaterialColors.getColor(root, R.attr.colorSuccess)
        val greenBg = MaterialColors.getColor(root, R.attr.colorSuccessContainer)
        val amberColor = MaterialColors.getColor(root, R.attr.colorCaution)
        val amberBg = MaterialColors.getColor(root, R.attr.colorCautionContainer)
        val onSecondaryContainer = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val secondaryBg = MaterialColors.getColor(root, com.google.android.material.R.attr.colorSecondaryContainer)

        if (state.isRemote) {
            when {
                state.wardHasAccessibilityService == true -> {
                    applyStyle(binding, R.string.page_shield_engine_status_remote_active, greenColor, greenBg)
                }
                state.wardCanWriteSecureSettings == true -> {
                    applyStyle(binding, R.string.page_shield_engine_status_remote_auto_ready, onSecondaryContainer, secondaryBg)
                }
                else -> {
                    applyStyle(binding, R.string.guardian_alert_a11y_pending_title, amberColor, amberBg)
                }
            }
        } else {
            val runtimeStatus = resolveAccessibilityShieldStatus(
                isEnabledInPolicy = state.config.isEnabled,
                hasRules = state.config.appPolicies.values.any { it.enabledPageIds.isNotEmpty() },
                isServiceBoundNow = state.isServiceBoundNow,
                isEnabledInSystemSettings = state.isEnabledInSystemSettings,
                isStandbyHealthy = state.isStandbyHealthy,
                canWriteSecureSettings = state.canWriteSecureSettings
            )
            when (runtimeStatus) {
                ShieldRuntimeStatus.ACTIVE -> {
                    applyStyle(binding, R.string.shield_status_running_now, greenColor, greenBg)
                }
                ShieldRuntimeStatus.READY_ON_DEMAND -> {
                    applyStyle(binding, R.string.shield_status_ready_on_demand, onSecondaryContainer, secondaryBg)
                }
                ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> {
                    applyStyle(binding, R.string.shield_status_saved_pending_a11y, amberColor, amberBg)
                }
                ShieldRuntimeStatus.OFF -> {
                    val neutralTint = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    val neutralBg = MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
                    applyStyle(binding, R.string.shield_status_off, neutralTint, neutralBg)
                }
            }
        }

        // Unified into cardPageShieldEngineStatus so remote mode shows a single clear alert.
        binding.cardPageShieldRemoteWarning.visibility = View.GONE
    }

    private fun applyStyle(
        binding: ActivityPageShieldSettingsBinding,
        textRes: Int,
        tintColor: Int,
        bgColor: Int
    ) {
        binding.tvPageShieldEngineStatus.setText(textRes)
        binding.tvPageShieldEngineStatus.setTextColor(tintColor)
        binding.ivPageShieldEngineStatus.imageTintList = ColorStateList.valueOf(tintColor)
        binding.cardPageShieldEngineStatus.setCardBackgroundColor(bgColor)
        binding.cardPageShieldEngineStatus.strokeColor = tintColor
    }
}
