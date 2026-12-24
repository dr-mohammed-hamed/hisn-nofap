package com.drmohammed.antiporn.provisioning.coach.pip

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep

/**
 * Pure Kotlin policy helpers for the Native Picture-in-Picture (PiP) Activation Coach.
 * Kept free of Android framework dependencies so every rule is fast and deterministic to unit test.
 */
object CoachPipPolicy {

    /**
     * Distinguishes true Split-Screen / Multi-Window from Picture-in-Picture mode.
     * Android reports `isInMultiWindowMode == true` while in PiP, so we must exclude PiP.
     */
    fun isSplitScreenMode(isInMultiWindow: Boolean, isInPip: Boolean): Boolean =
        isInMultiWindow && !isInPip

    /**
     * Decides whether `onUserLeaveHint()` should auto-enter Picture-in-Picture mode.
     */
    fun shouldEnterPipOnLeave(
        isArmedForSettings: Boolean,
        isPipSupported: Boolean,
        isPipEnabled: Boolean,
        isSplitScreen: Boolean,
        isAlreadyInPip: Boolean,
        isDeviceOwner: Boolean
    ): Boolean =
        isArmedForSettings &&
            isPipSupported &&
            isPipEnabled &&
            !isSplitScreen &&
            !isAlreadyInPip &&
            !isDeviceOwner

    /**
     * Hides the PiP screenshot help action when a live pairing code dialog is active and
     * MediaProjection is not yet granted, so an accidental tap cannot launch a consent
     * prompt that pauses Settings and invalidates the 6-digit pairing code.
     */
    fun shouldShowAskAiAction(
        hasPairingPort: Boolean,
        isMediaProjectionActive: Boolean
    ): Boolean = !hasPairingPort || isMediaProjectionActive

    /**
     * Resolves the short step badge shown in the top row of the PiP card.
     */
    @StringRes
    fun resolvePipTitleRes(state: ActivationCoachSessionState): Int =
        state.wizardStep.labelRes()

    /**
     * Resolves the high-contrast instruction displayed inside the PiP card.
     * Prefers a live AI reply/status when present, otherwise falls back to the current wizard step.
     */
    fun resolvePipMessage(state: ActivationCoachSessionState): PipMessage {
        return when (val ai = state.aiState) {
            is CoachAiState.Capturing -> PipMessage.Resource(R.string.coach_pip_msg_capturing)
            is CoachAiState.Analyzing -> PipMessage.Resource(R.string.coach_pip_msg_analyzing)
            is CoachAiState.Ready -> {
                val text = ai.reply.cleanText.trim()
                if (text.isNotEmpty()) {
                    PipMessage.DynamicText(text)
                } else {
                    PipMessage.Resource(stepMessageRes(state.wizardStep))
                }
            }
            is CoachAiState.Error -> PipMessage.Resource(ai.messageRes)
            is CoachAiState.Idle -> PipMessage.Resource(stepMessageRes(state.wizardStep))
        }
    }

    @StringRes
    fun stepMessageRes(step: CoachWizardStep): Int = when (step) {
        CoachWizardStep.WIFI_REQUIRED -> R.string.coach_pip_msg_wifi
        CoachWizardStep.DEV_OPTIONS_OFF -> R.string.coach_pip_msg_dev_options
        CoachWizardStep.OEM_PREFLIGHT -> R.string.coach_pip_msg_preflight
        CoachWizardStep.WIRELESS_ADB_OFF -> R.string.coach_pip_msg_wireless
        CoachWizardStep.WAITING_PAIRING_PORT -> R.string.coach_pip_msg_waiting_port
        CoachWizardStep.READY_FOR_PAIRING_CODE -> R.string.coach_pip_msg_ready_code
        CoachWizardStep.PROMOTING -> R.string.coach_pip_msg_promoting
        CoachWizardStep.CONNECT_RECOVERY -> R.string.coach_pip_msg_recovery
        CoachWizardStep.ERROR_ACCOUNTS -> R.string.coach_pip_msg_error_accounts
        CoachWizardStep.ERROR_SECONDARY_USERS -> R.string.coach_pip_msg_error_users
        CoachWizardStep.ERROR_OEM_PERMISSION -> R.string.coach_pip_msg_error_oem
        CoachWizardStep.ERROR_GENERIC -> R.string.coach_pip_msg_error_generic
    }
}

sealed interface PipMessage {
    data class Resource(@param:StringRes val resId: Int) : PipMessage
    data class DynamicText(val text: String) : PipMessage
}
