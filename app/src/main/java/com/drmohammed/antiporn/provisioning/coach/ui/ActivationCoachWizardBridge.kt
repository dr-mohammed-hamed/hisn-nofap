package com.drmohammed.antiporn.provisioning.coach.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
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
import com.drmohammed.antiporn.provisioning.coach.overlay.ActivationCoachOverlayService
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Coordinates the calm header bubble chip, one-time overlay opt-in bottom sheet,
 * Android 15+ restricted-settings hint, and in-wizard AI error reply sheet for
 * [ProvisioningWizardActivity].
 */
internal class ActivationCoachWizardBridge(
    private val activity: AppCompatActivity,
    private val stateStore: ActivationCoachStateStore,
    private val repository: ActivationCoachRepository
) {
    private val replySheetController = CoachReplySheetController(
        activity = activity,
        stateStore = stateStore,
        onNeedOverlayOptIn = { showOptInSheet(showRestrictedHint = false) }
    )
    private var hasPromptedOptInThisSession = false
    private var awaitingOverlayPermission = false
    private var optInDialog: BottomSheetDialog? = null
    private var optInRestrictedHint: View? = null
    private var errorAskJob: Job? = null
    private var headerChipJob: Job? = null

    fun bindHeaderChip(chip: MaterialButton?) {
        chip ?: return
        chip.setOnClickListener { onHeaderChipClicked() }
        headerChipJob?.cancel()
        headerChipJob = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                stateStore.state.collectLatest { state ->
                    chip.setText(if (state.isBubbleRunning) R.string.coach_chip_on else R.string.coach_chip_off)
                    chip.setIconResource(if (state.isBubbleRunning) R.drawable.ic_check_small else R.drawable.ic_ai_shield)
                    chip.isChecked = state.isBubbleRunning
                }
            }
        }
    }

    fun onWizardEntered() {
        if (isActivityGone()) return
        val state = stateStore.state.value
        if (Settings.canDrawOverlays(activity)) {
            if (!state.isUserDismissedBubble && !state.isBubbleRunning) {
                ActivationCoachOverlayService.start(activity)
            }
        } else if (!hasPromptedOptInThisSession) {
            hasPromptedOptInThisSession = true
            showOptInSheet(showRestrictedHint = false)
        }
    }

    fun onResume() {
        if (!isActivityGone() && awaitingOverlayPermission) {
            onOverlayPermissionResult()
        }
    }

    fun onOverlayPermissionResult() {
        awaitingOverlayPermission = false
        if (Settings.canDrawOverlays(activity)) {
            stateStore.setUserDismissedBubble(false)
            ActivationCoachOverlayService.start(activity)
            dismissOptInSheet()
        } else if (Build.VERSION.SDK_INT >= API_ANDROID_15) {
            val hint = optInRestrictedHint
            if (optInDialog?.isShowing == true && hint != null) hint.visibility = View.VISIBLE
            else showOptInSheet(showRestrictedHint = true)
        }
    }

    fun onLeavingToSettings() {
        if (isActivityGone()) return
        val state = stateStore.state.value
        if (Settings.canDrawOverlays(activity) && !state.isUserDismissedBubble && !state.isBubbleRunning) {
            ActivationCoachOverlayService.start(activity)
        }
    }

    fun onActivationFinished() {
        ActivationCoachOverlayService.stop(activity)
        CoachScreenCaptureService.stop(activity)
        stateStore.resetOnActivationSuccess()
        dismissAll()
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean(KEY_PROMPTED_OPT_IN, hasPromptedOptInThisSession)
        outState.putBoolean(KEY_AWAITING_OVERLAY, awaitingOverlayPermission)
    }

    fun restoreState(savedInstanceState: Bundle) {
        hasPromptedOptInThisSession = savedInstanceState.getBoolean(KEY_PROMPTED_OPT_IN, false)
        awaitingOverlayPermission = savedInstanceState.getBoolean(KEY_AWAITING_OVERLAY, false)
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
        dismissOptInSheet()
        replySheetController.dismiss()
    }

    private fun onHeaderChipClicked() {
        val state = stateStore.state.value
        when {
            state.isBubbleRunning -> {
                stateStore.setUserDismissedBubble(true)
                ActivationCoachOverlayService.stop(activity)
            }
            Settings.canDrawOverlays(activity) -> {
                stateStore.setUserDismissedBubble(false)
                ActivationCoachOverlayService.start(activity)
            }
            else -> showOptInSheet(showRestrictedHint = false)
        }
    }

    private fun showOptInSheet(showRestrictedHint: Boolean) {
        if (isActivityGone()) return
        dismissOptInSheet()
        val sheetView = LayoutInflater.from(activity).inflate(R.layout.sheet_coach_opt_in, null)
        val hintLayout = sheetView.findViewById<View>(R.id.layoutCoachRestrictedHint)
        hintLayout?.visibility = if (showRestrictedHint) View.VISIBLE else View.GONE
        optInRestrictedHint = hintLayout

        val dialog = BottomSheetDialog(activity).apply { setContentView(sheetView) }
        dialog.setOnDismissListener {
            if (optInDialog === dialog) {
                optInDialog = null
                optInRestrictedHint = null
            }
        }
        sheetView.findViewById<MaterialButton>(R.id.btnCoachOptInLater)?.setOnClickListener { dialog.dismiss() }
        sheetView.findViewById<MaterialButton>(R.id.btnCoachOptInEnable)?.setOnClickListener {
            awaitingOverlayPermission = true
            launchOverlayPermissionSettings()
        }
        sheetView.findViewById<MaterialButton>(R.id.btnCoachOpenRestrictedGuide)?.setOnClickListener {
            dialog.dismiss()
            openRestrictedSettingsGuide()
        }
        optInDialog = dialog
        dialog.show()
    }

    private fun launchOverlayPermissionSettings() {
        val pkgUri = Uri.fromParts("package", activity.packageName, null)
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        )
        for (intent in intents) {
            try {
                activity.startActivity(intent)
                return
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed launching overlay intent: %s", intent.action)
            }
        }
        awaitingOverlayPermission = false
        Toast.makeText(activity, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
    }

    private fun openRestrictedSettingsGuide() {
        if (isActivityGone()) return
        activity.supportFragmentManager.showSafely(TAG_RESTRICTED_GUIDE) {
            FeatureGuideBottomSheet.newInstance(
                guideId = FeatureGuideId.ANDROID13_RESTRICTED_SETTINGS,
                mode = FeatureGuideMode.PREVIEW
            )
        }
    }

    private fun dismissOptInSheet() {
        optInRestrictedHint = null
        optInDialog?.let {
            if (it.isShowing) {
                runCatching { it.dismiss() }
                    .onFailure { err -> Timber.tag(TAG).w(err, "Failed dismissing coach opt-in sheet") }
            }
        }
        optInDialog = null
    }

    private fun isActivityGone(): Boolean = activity.isFinishing || activity.isDestroyed

    companion object {
        private const val TAG = "Hisn_CoachWizBridge"
        private const val API_ANDROID_15 = 35
        private const val KEY_PROMPTED_OPT_IN = "key_coach_prompted_opt_in"
        private const val KEY_AWAITING_OVERLAY = "key_coach_awaiting_overlay"
        private const val TAG_RESTRICTED_GUIDE = "tag_coach_restricted_guide"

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
