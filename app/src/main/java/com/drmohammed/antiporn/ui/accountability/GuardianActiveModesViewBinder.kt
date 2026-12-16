package com.drmohammed.antiporn.ui.accountability

import android.os.Build
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.ui.home.HomeFortressesViewBinder
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * In-screen view binder inside [GuardianControlActivity] displaying the ward's active
 * Fortress and Night Curfew telemetry with 1-tap confirmed remote unlock controls.
 */
internal class GuardianActiveModesViewBinder(
    private val activity: AppCompatActivity,
    private val onUnlockModeRequested: (target: String) -> Unit
) {
    private val cardBanner: MaterialCardView? = activity.findViewById(R.id.cardWardActiveModesBanner)
    private val tvWardActiveModesSummary: TextView? = activity.findViewById(R.id.tvWardActiveModesSummary)
    private val btnUnlockFortressGuardian: MaterialButton? = activity.findViewById(R.id.btnUnlockFortressGuardian)
    private val btnUnlockCurfewGuardian: MaterialButton? = activity.findViewById(R.id.btnUnlockCurfewGuardian)
    private val cardCapabilityAlert: MaterialCardView? = activity.findViewById(R.id.cardWardCapabilityAlert)
    private val ivCapabilityIcon: ImageView? = activity.findViewById(R.id.ivWardCapabilityAlertIcon)
    private val tvCapabilityTitle: TextView? = activity.findViewById(R.id.tvWardCapabilityAlertTitle)
    private val tvCapabilityMsg: TextView? = activity.findViewById(R.id.tvWardCapabilityAlertMsg)

    private var confirmDialog: AlertDialog? = null
    private var latestState: GuardianControlUiState = GuardianControlUiState()

    init {
        btnUnlockFortressGuardian?.setOnClickListener {
            confirmAndUnlock(
                DevicePolicyBundle.REMOTE_MODE_UNLOCK_FORTRESS,
                R.string.guardian_confirm_unlock_fortress_msg
            )
        }
        btnUnlockCurfewGuardian?.setOnClickListener {
            confirmAndUnlock(
                DevicePolicyBundle.REMOTE_MODE_UNLOCK_CURFEW,
                R.string.guardian_confirm_unlock_curfew_msg
            )
        }
    }

    fun render(state: GuardianControlUiState) {
        latestState = state
        val nowMs = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(activity.applicationContext)
        val remainingMs = (state.wardActiveFortressEndsAtWall - nowMs).coerceAtLeast(0L)
        val isFortressActive = !state.wardActiveFortressId.isNullOrBlank() && remainingMs > 0L
        val isCurfewActive = state.wardIsCurfewActiveNow

        if (!isFortressActive && !isCurfewActive) {
            cardBanner?.visibility = View.GONE
            return
        }

        cardBanner?.visibility = View.VISIBLE

        val summaryParts = mutableListOf<String>()
        if (isFortressActive) {
            val resolvedName = state.wardActiveFortressName?.takeIf { it.isNotBlank() }
                ?: if (state.wardActiveFortressIsEmergency || state.wardActiveFortressId == FortressProfile.EMERGENCY_FORTRESS_ID) {
                    activity.getString(R.string.fortress_emergency_default_name)
                } else {
                    state.wardActiveFortressId.orEmpty()
                }
            val countdown = HomeFortressesViewBinder.formatCountdown(activity, remainingMs)
            summaryParts.add(
                activity.getString(
                    R.string.guardian_active_fortress_status,
                    resolvedName,
                    countdown
                )
            )
        }
        if (isCurfewActive) {
            summaryParts.add(activity.getString(R.string.guardian_active_curfew_status))
        }
        tvWardActiveModesSummary?.isVisible = summaryParts.isNotEmpty()
        tvWardActiveModesSummary?.text = summaryParts.joinToString(activity.getString(R.string.fortress_meta_separator))

        val enabled = !state.isSaving && !state.isLoading
        btnUnlockFortressGuardian?.isVisible = isFortressActive
        btnUnlockFortressGuardian?.isEnabled = enabled
        btnUnlockCurfewGuardian?.isVisible = isCurfewActive
        btnUnlockCurfewGuardian?.isEnabled = enabled
    }

    fun hasActiveCountdown(state: GuardianControlUiState): Boolean =
        !state.wardActiveFortressId.isNullOrBlank() &&
            (state.wardActiveFortressEndsAtWall > com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis(activity.applicationContext) ||
                btnUnlockFortressGuardian?.isVisible == true)

    fun needsCountdownTick(state: GuardianControlUiState): Boolean = hasActiveCountdown(state)

    private fun confirmAndUnlock(target: String, msgRes: Int) {
        if (activity.isFinishing || activity.isDestroyed || confirmDialog?.isShowing == true ||
            latestState.isSaving || latestState.isLoading) return
        val displayName = latestState.wardName.trim().ifBlank {
            activity.getString(R.string.status_ward_badge)
        }
        confirmDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.guardian_confirm_unlock_title)
            .setMessage(activity.getString(msgRes, displayName))
            .setPositiveButton(android.R.string.ok) { d, _ ->
                d.dismiss()
                if (activity.isFinishing || activity.isDestroyed || latestState.isSaving || latestState.isLoading) {
                    return@setPositiveButton
                }
                onUnlockModeRequested(target)
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .setOnDismissListener { confirmDialog = null }
            .show()
    }

    fun renderWardCapabilityAlert(state: GuardianControlUiState) {
        val card = cardCapabilityAlert ?: return
        val currentPolicy = state.currentPolicy
        val wardSdk = state.wardSdkInt ?: Build.VERSION.SDK_INT
        val isA11yRequired = AccessibilityPolicyCoordinator.isAccessibilityRequired(currentPolicy, sdkInt = wardSdk)
        val isUsageRequired = AccessibilityPolicyCoordinator.isUsageAccessRequired(
            currentPolicy,
            isA11yActive = state.wardHasAccessibilityService == true,
            sdkInt = wardSdk
        )
        when {
            state.wardA11yTamperAt > 0L && state.wardHasAccessibilityService == false && isA11yRequired -> {
                val red = MaterialColors.getColor(card, R.attr.colorDanger, ContextCompat.getColor(activity, R.color.status_red))
                val redBg = MaterialColors.getColor(card, R.attr.colorDangerContainer, ContextCompat.getColor(activity, R.color.status_red_bg))
                val onRedBg = MaterialColors.getColor(card, R.attr.colorOnDangerContainer, red)
                applyCapabilityStyle(
                    card = card,
                    strokeAndTint = red,
                    bgColor = redBg,
                    textColor = onRedBg,
                    titleRes = R.string.guardian_alert_a11y_tamper_title,
                    msgRes = R.string.guardian_alert_a11y_tamper_msg
                )
            }
            state.wardHasAccessibilityService == false && state.wardCanWriteSecureSettings == false && isA11yRequired -> {
                val amber = MaterialColors.getColor(card, R.attr.colorCaution, ContextCompat.getColor(activity, R.color.shield_amber_calm))
                val amberBg = MaterialColors.getColor(card, R.attr.colorCautionContainer, ContextCompat.getColor(activity, R.color.shield_amber_soft_bg))
                applyCapabilityStyle(
                    card = card,
                    strokeAndTint = amber,
                    bgColor = amberBg,
                    textColor = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOnSurface, amber),
                    titleRes = R.string.guardian_alert_a11y_pending_qr_title,
                    msgRes = R.string.guardian_alert_a11y_pending_qr_msg
                )
            }
            state.wardHasUsageStats == false && isUsageRequired -> {
                val amber = MaterialColors.getColor(card, R.attr.colorCaution, ContextCompat.getColor(activity, R.color.shield_amber_calm))
                val amberBg = MaterialColors.getColor(card, R.attr.colorCautionContainer, ContextCompat.getColor(activity, R.color.shield_amber_soft_bg))
                applyCapabilityStyle(
                    card = card,
                    strokeAndTint = amber,
                    bgColor = amberBg,
                    textColor = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOnSurface, amber),
                    titleRes = R.string.guardian_alert_usage_access_pending_title,
                    msgRes = R.string.guardian_alert_usage_access_pending_msg
                )
            }
            else -> card.visibility = View.GONE
        }
    }

    private fun applyCapabilityStyle(
        card: MaterialCardView,
        strokeAndTint: Int,
        bgColor: Int,
        textColor: Int,
        titleRes: Int,
        msgRes: Int
    ) {
        card.visibility = View.VISIBLE
        card.setCardBackgroundColor(bgColor)
        card.strokeColor = strokeAndTint
        ivCapabilityIcon?.setColorFilter(strokeAndTint)
        tvCapabilityTitle?.setTextColor(textColor)
        tvCapabilityMsg?.setTextColor(textColor)
        tvCapabilityTitle?.setText(titleRes)
        tvCapabilityMsg?.setText(msgRes)
    }

    fun onDestroy() {
        confirmDialog?.dismiss()
        confirmDialog = null
    }
}
