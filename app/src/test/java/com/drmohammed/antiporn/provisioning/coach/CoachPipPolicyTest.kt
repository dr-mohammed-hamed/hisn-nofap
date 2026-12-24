package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachReply
import com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep
import com.drmohammed.antiporn.provisioning.coach.pip.CoachPipPolicy
import com.drmohammed.antiporn.provisioning.coach.pip.PipMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachPipPolicyTest {

    @Test
    fun `isSplitScreenMode distinguishes split screen from PiP`() {
        assertTrue(CoachPipPolicy.isSplitScreenMode(isInMultiWindow = true, isInPip = false))
        assertFalse(CoachPipPolicy.isSplitScreenMode(isInMultiWindow = true, isInPip = true))
        assertFalse(CoachPipPolicy.isSplitScreenMode(isInMultiWindow = false, isInPip = false))
        assertFalse(CoachPipPolicy.isSplitScreenMode(isInMultiWindow = false, isInPip = true))
    }

    @Test
    fun `shouldEnterPipOnLeave only returns true when every precondition is satisfied`() {
        assertTrue(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = true,
                isPipEnabled = true,
                isSplitScreen = false,
                isAlreadyInPip = false,
                isDeviceOwner = false
            )
        )

        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = false,
                isPipSupported = true,
                isPipEnabled = true,
                isSplitScreen = false,
                isAlreadyInPip = false,
                isDeviceOwner = false
            )
        )
        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = false,
                isPipEnabled = true,
                isSplitScreen = false,
                isAlreadyInPip = false,
                isDeviceOwner = false
            )
        )
        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = true,
                isPipEnabled = false,
                isSplitScreen = false,
                isAlreadyInPip = false,
                isDeviceOwner = false
            )
        )
        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = true,
                isPipEnabled = true,
                isSplitScreen = true,
                isAlreadyInPip = false,
                isDeviceOwner = false
            )
        )
        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = true,
                isPipEnabled = true,
                isSplitScreen = false,
                isAlreadyInPip = true,
                isDeviceOwner = false
            )
        )
        assertFalse(
            CoachPipPolicy.shouldEnterPipOnLeave(
                isArmedForSettings = true,
                isPipSupported = true,
                isPipEnabled = true,
                isSplitScreen = false,
                isAlreadyInPip = false,
                isDeviceOwner = true
            )
        )
    }

    @Test
    fun `resolvePipMessage maps every wizard step when AI is idle`() {
        val expected = mapOf(
            CoachWizardStep.WIFI_REQUIRED to R.string.coach_pip_msg_wifi,
            CoachWizardStep.DEV_OPTIONS_OFF to R.string.coach_pip_msg_dev_options,
            CoachWizardStep.OEM_PREFLIGHT to R.string.coach_pip_msg_preflight,
            CoachWizardStep.WIRELESS_ADB_OFF to R.string.coach_pip_msg_wireless,
            CoachWizardStep.WAITING_PAIRING_PORT to R.string.coach_pip_msg_waiting_port,
            CoachWizardStep.READY_FOR_PAIRING_CODE to R.string.coach_pip_msg_ready_code,
            CoachWizardStep.PROMOTING to R.string.coach_pip_msg_promoting,
            CoachWizardStep.CONNECT_RECOVERY to R.string.coach_pip_msg_recovery,
            CoachWizardStep.ERROR_ACCOUNTS to R.string.coach_pip_msg_error_accounts,
            CoachWizardStep.ERROR_SECONDARY_USERS to R.string.coach_pip_msg_error_users,
            CoachWizardStep.ERROR_OEM_PERMISSION to R.string.coach_pip_msg_error_oem,
            CoachWizardStep.ERROR_GENERIC to R.string.coach_pip_msg_error_generic
        )
        for ((step, resId) in expected) {
            val state = ActivationCoachSessionState(wizardStep = step, aiState = CoachAiState.Idle)
            assertEquals(PipMessage.Resource(resId), CoachPipPolicy.resolvePipMessage(state))
            assertEquals(step.labelRes(), CoachPipPolicy.resolvePipTitleRes(state))
        }
    }

    @Test
    fun `resolvePipMessage prefers live AI states`() {
        val capturing = ActivationCoachSessionState(aiState = CoachAiState.Capturing)
        assertEquals(PipMessage.Resource(R.string.coach_pip_msg_capturing), CoachPipPolicy.resolvePipMessage(capturing))

        val analyzing = ActivationCoachSessionState(aiState = CoachAiState.Analyzing)
        assertEquals(PipMessage.Resource(R.string.coach_pip_msg_analyzing), CoachPipPolicy.resolvePipMessage(analyzing))

        val ready = ActivationCoachSessionState(
            aiState = CoachAiState.Ready(CoachReply(cleanText = "اضغط على الزر الأخضر", action = null))
        )
        assertEquals(PipMessage.DynamicText("اضغط على الزر الأخضر"), CoachPipPolicy.resolvePipMessage(ready))

        val error = ActivationCoachSessionState(
            aiState = CoachAiState.Error(messageRes = R.string.coach_pip_msg_capture_blank)
        )
        assertEquals(PipMessage.Resource(R.string.coach_pip_msg_capture_blank), CoachPipPolicy.resolvePipMessage(error))
    }

    @Test
    fun `shouldShowAskAiAction hides screenshot consent trigger while pairing code dialog is open`() {
        assertTrue(CoachPipPolicy.shouldShowAskAiAction(hasPairingPort = false, isMediaProjectionActive = false))
        assertTrue(CoachPipPolicy.shouldShowAskAiAction(hasPairingPort = false, isMediaProjectionActive = true))
        assertFalse(CoachPipPolicy.shouldShowAskAiAction(hasPairingPort = true, isMediaProjectionActive = false))
        assertTrue(CoachPipPolicy.shouldShowAskAiAction(hasPairingPort = true, isMediaProjectionActive = true))
    }
}
