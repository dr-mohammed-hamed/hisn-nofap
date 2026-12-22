package com.drmohammed.antiporn.provisioning.coach.ui

import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.capture.CoachScreenCaptureService
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Coordinates the PiP Setup Guide toggle chip and in-wizard AI error reply sheet
 * for [ProvisioningWizardActivity]. Uses zero `SYSTEM_ALERT_WINDOW` permission.
 */
internal class ActivationCoachWizardBridge(
    private val activity: AppCompatActivity,
    private val stateStore: ActivationCoachStateStore,
    private val repository: ActivationCoachRepository,
    private val onFocusPairingCode: () -> Unit = {}
) {
    private val replySheetController = CoachReplySheetController(
        activity = activity,
        stateStore = stateStore,
        onFocusPairingCode = onFocusPairingCode
    )
    private var errorAskJob: Job? = null
    private var headerChipJob: Job? = null

    fun bindHeaderChip(chip: MaterialButton?) {
        chip ?: return
        chip.setOnClickListener {
            val nextEnabled = !stateStore.state.value.isPipGuideEnabled
            stateStore.setPipGuideEnabled(nextEnabled)
        }
        headerChipJob?.cancel()
        headerChipJob = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                stateStore.state.collectLatest { state ->
                    val enabled = state.isPipGuideEnabled
                    chip.setText(if (enabled) R.string.coach_chip_pip_on else R.string.coach_chip_pip_off)
                    chip.setIconResource(if (enabled) R.drawable.ic_check_small else R.drawable.ic_ai_shield)
                    chip.isChecked = enabled
                }
            }
        }
    }

    fun onWizardEntered() {
        // No overlay permission opt-in sheet is shown; PiP works natively with zero extra permissions.
    }

    fun onResume() {
        // Kept for lifecycle symmetry with ProvisioningWizardActivity.
    }

    fun onLeavingToSettings(onArmPip: () -> Unit = {}) {
        if (isActivityGone()) return
        if (stateStore.state.value.isPipGuideEnabled) {
            onArmPip()
        }
    }

    fun onActivationFinished() {
        CoachScreenCaptureService.stop(activity)
        stateStore.resetOnActivationSuccess()
        dismissAll()
    }

    fun updateConflictProfile(hasConflictingProfile: Boolean) {
        stateStore.updateWizardProgress(hasConflictingProfile = hasConflictingProfile)
    }

    fun syncWizardState(
        isWifiConnected: Boolean,
        isDevOptionsEnabled: Boolean,
        notifReadinessTag: String,
        hasConflictingProfile: Boolean,
        isPromoting: Boolean,
        isConnectRecovery: Boolean,
        hasPairingPort: Boolean,
        pairingPort: Int = 0,
        connectPort: Int = 0
    ) {
        if (pairingPort in 1..65535 || connectPort in 1..65535) {
            val current = stateStore.state.value
            val nextPair = if (pairingPort in 1..65535) pairingPort else current.pairingPort
            val nextConn = if (connectPort in 1..65535) connectPort else current.connectPort
            if (nextPair != current.pairingPort || nextConn != current.connectPort) {
                stateStore.updateAdbPorts(
                    pairingPort = nextPair,
                    connectPort = nextConn,
                    attemptToken = current.attemptToken,
                    flowMode = current.flowMode
                )
            }
        }
        val currentStep = stateStore.state.value.wizardStep
        val isActiveErrorStep = currentStep == CoachWizardStep.ERROR_ACCOUNTS ||
            currentStep == CoachWizardStep.ERROR_SECONDARY_USERS ||
            currentStep == CoachWizardStep.ERROR_OEM_PERMISSION ||
            currentStep == CoachWizardStep.ERROR_GENERIC
        val step = if (isActiveErrorStep && !isPromoting && !hasPairingPort && !isConnectRecovery) {
            currentStep
        } else {
            computeWizardStep(
                isWifiConnected = isWifiConnected,
                isDevOptionsEnabled = isDevOptionsEnabled,
                hasConflictingProfile = hasConflictingProfile,
                isWirelessAdbEnabled = stateStore.state.value.isWirelessAdbEnabled,
                isPromoting = isPromoting,
                isConnectRecovery = isConnectRecovery,
                hasPairingPort = hasPairingPort || pairingPort in 1..65535
            )
        }
        stateStore.updateWizardProgress(
            step = step,
            isWifiConnected = isWifiConnected,
            isDevOptionsEnabled = isDevOptionsEnabled,
            notifReadinessTag = notifReadinessTag,
            hasConflictingProfile = hasConflictingProfile
        )
    }

    fun notifyErrorWithAiOption(
        errorCode: CoachErrorCode,
        message: String,
        showToastFallback: Boolean = false
    ) {
        stateStore.recordError(errorCode)
        if (isActivityGone()) return
        if (showToastFallback) {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            return
        }
        val anchor = activity.findViewById<View>(android.R.id.content) ?: return
        Snackbar.make(anchor, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.coach_btn_ask_ai_error) { askAiForError(errorCode) }
            .show()
    }

    fun askAiForError(errorCode: CoachErrorCode) {
        if (isActivityGone()) return
        stateStore.recordError(errorCode)
        replySheetController.show()
        errorAskJob?.cancel()
        errorAskJob = activity.lifecycleScope.launch { repository.askForCurrentError(errorCode) }
    }

    fun dismissAll() {
        errorAskJob?.cancel()
        errorAskJob = null
        replySheetController.dismiss()
    }

    private fun isActivityGone(): Boolean = activity.isFinishing || activity.isDestroyed

    companion object {
        internal fun computeWizardStep(
            isWifiConnected: Boolean,
            isDevOptionsEnabled: Boolean,
            hasConflictingProfile: Boolean,
            isWirelessAdbEnabled: Boolean,
            isPromoting: Boolean,
            isConnectRecovery: Boolean,
            hasPairingPort: Boolean
        ): CoachWizardStep = when {
            isPromoting -> CoachWizardStep.PROMOTING
            !isWifiConnected -> CoachWizardStep.WIFI_REQUIRED
            !isDevOptionsEnabled -> CoachWizardStep.DEV_OPTIONS_OFF
            isConnectRecovery -> CoachWizardStep.CONNECT_RECOVERY
            hasPairingPort -> CoachWizardStep.READY_FOR_PAIRING_CODE
            hasConflictingProfile -> CoachWizardStep.OEM_PREFLIGHT
            isWirelessAdbEnabled -> CoachWizardStep.WAITING_PAIRING_PORT
            else -> CoachWizardStep.WIRELESS_ADB_OFF
        }
    }
}
