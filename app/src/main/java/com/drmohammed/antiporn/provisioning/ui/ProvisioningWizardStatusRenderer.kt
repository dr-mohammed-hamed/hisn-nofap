package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Renders the 2-step provisioning progress stepper and port-discovery radar indicators
 * across both standard and split-screen layouts.
 */
internal class ProvisioningWizardStatusRenderer(
    private val step1Circle: FrameLayout,
    private val step1Number: TextView,
    private val step1Check: ImageView,
    private val step1Label: TextView,
    private val stepperLine1: View,
    private val step2Circle: FrameLayout,
    private val step2Number: TextView,
    private val step2Label: TextView,
    private val cardStep2: MaterialCardView,
    private val cardStep3: MaterialCardView,
    private val tvRadarStatus: TextView,
    private val ivRadarIcon: ImageView,
    private val tvSplitRadarStatus: TextView,
    private val ivSplitRadarIcon: ImageView,
    private val layoutRadarPill: View? = null
) {

    fun updateStepperUi(
        context: Context,
        portsDiscovered: Boolean,
        isWirelessStepDone: Boolean = false
    ) {
        val colorPrimary = MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(context, R.color.md_theme_light_primary)
        )
        val colorOnPrimary = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnPrimary,
            ContextCompat.getColor(context, R.color.white)
        )
        val colorOnSurfaceVariant = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            ContextCompat.getColor(context, R.color.md_theme_light_onSurfaceVariant)
        )
        val colorOutlineVariant = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOutlineVariant,
            ContextCompat.getColor(context, R.color.md_theme_light_outlineVariant)
        )
        val colorGreen = MaterialColors.getColor(
            context,
            R.attr.colorSuccess,
            ContextCompat.getColor(context, R.color.status_green)
        )
        val step1Done = isWirelessStepDone || portsDiscovered

        step1Circle.setBackgroundResource(
            if (step1Done) R.drawable.bg_stepper_circle_done else R.drawable.bg_stepper_circle_active
        )
        step1Number.visibility = if (step1Done) View.GONE else View.VISIBLE
        step1Check.visibility = if (step1Done) View.VISIBLE else View.GONE
        step1Label.setTextColor(if (step1Done) colorGreen else colorPrimary)
        stepperLine1.setBackgroundColor(if (step1Done) colorGreen else colorOutlineVariant)
        cardStep2.strokeColor = if (step1Done) colorGreen else colorPrimary

        step2Circle.setBackgroundResource(
            if (step1Done) R.drawable.bg_stepper_circle_active else R.drawable.bg_stepper_circle_inactive
        )
        step2Number.setTextColor(if (step1Done) colorOnPrimary else colorOnSurfaceVariant)
        step2Label.setTextColor(if (step1Done) colorPrimary else colorOnSurfaceVariant)
        cardStep3.strokeColor = if (step1Done) colorPrimary else colorOutlineVariant
    }

    fun updateRadarUi(
        context: Context,
        state: ProvisioningWizardUiState,
        isDiscoveryDenied: Boolean = false,
        isDiscoveryUnavailable: Boolean = false
    ) {
        val colorGreen = MaterialColors.getColor(
            context,
            R.attr.colorSuccess,
            ContextCompat.getColor(context, R.color.status_green)
        )
        val colorOrange = MaterialColors.getColor(
            context,
            R.attr.colorCaution,
            ContextCompat.getColor(context, R.color.status_orange)
        )
        val effectivePort = state.effectivePairingPort()
        val isWirelessStepDone = state.isDevOptionsEnabled &&
            (state.isWirelessDebuggingEnabled || effectivePort > 0)
        val hasActionableStatus = state.isConnectRecovery ||
            state.resumeConnectDiscoveryAttempt != null ||
            state.connectDiscoveryAttempt in 1..2 ||
            effectivePort in 1..65535 ||
            isDiscoveryDenied ||
            isDiscoveryUnavailable
        layoutRadarPill?.visibility = if (hasActionableStatus) View.VISIBLE else View.GONE

        val (text, color) = when {
            state.isConnectRecovery -> context.getString(R.string.provisioning_connect_recovery_hint) to colorOrange
            state.resumeConnectDiscoveryAttempt != null -> {
                context.getString(R.string.provisioning_connect_discovery_resume) to colorOrange
            }
            state.connectDiscoveryAttempt in 1..2 && !state.isConnectRecovery -> {
                context.getString(R.string.provisioning_connect_discovery_attempt, state.connectDiscoveryAttempt) to colorOrange
            }
            state.discoveredPairingPort in 1..65535 -> {
                context.getString(R.string.provisioning_radar_port_found, state.discoveredPairingPort) to colorGreen
            }
            effectivePort in 1..65535 -> {
                // N16: Unverified manually entered port uses amber/neutral status, not green success.
                context.getString(R.string.provisioning_radar_port_manual, effectivePort) to colorOrange
            }
            isDiscoveryDenied -> {
                context.getString(R.string.provisioning_radar_discovery_denied) to colorOrange
            }
            isDiscoveryUnavailable -> {
                context.getString(R.string.provisioning_radar_discovery_unavailable) to colorOrange
            }
            else -> {
                context.getString(R.string.provisioning_radar_waiting) to colorOrange
            }
        }
        applyRadarStatus(tvRadarStatus, ivRadarIcon, text, color)
        applyRadarStatus(tvSplitRadarStatus, ivSplitRadarIcon, text, color)
        updateStepperUi(context, effectivePort > 0, isWirelessStepDone)
    }

    private fun applyRadarStatus(statusView: TextView, iconView: ImageView, text: CharSequence, color: Int) {
        statusView.text = text
        statusView.setTextColor(color)
        iconView.setColorFilter(color)
    }
}
