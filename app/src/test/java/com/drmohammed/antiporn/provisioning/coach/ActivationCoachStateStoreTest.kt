package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.coach.model.CoachPanelMode
import com.drmohammed.antiporn.provisioning.coach.model.CoachWizardStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationCoachStateStoreTest {

    @Test
    fun updateWizardProgress_changesStepAndResetsRetryCountAndHistory() {
        val store = ActivationCoachStateStore()
        store.incrementRetryCountOnStep()
        store.appendTurn("user 1", "assistant 1")

        store.updateWizardProgress(
            step = CoachWizardStep.DEV_OPTIONS_OFF,
            isWifiConnected = true,
            isDevOptionsEnabled = false,
            notifReadinessTag = "READY",
            hasConflictingProfile = true
        )

        val state = store.state.value
        assertEquals(CoachWizardStep.DEV_OPTIONS_OFF, state.wizardStep)
        assertTrue(state.isWifiConnected)
        assertFalse(state.isDevOptionsEnabled)
        assertTrue(state.hasConflictingProfile)
        assertEquals(0, state.retryCountOnStep)
        assertTrue(store.getMiniHistory().isEmpty())
    }

    @Test
    fun updateAdbPorts_validPairingPortTransitionsToReadyAndKeypad() {
        val store = ActivationCoachStateStore()
        store.updateAdbPorts(pairingPort = 41234, connectPort = 39876, attemptToken = "tok-1")

        val state = store.state.value
        assertEquals(41234, state.pairingPort)
        assertEquals(39876, state.connectPort)
        assertTrue(state.hasPairingPort)
        assertEquals(CoachWizardStep.READY_FOR_PAIRING_CODE, state.wizardStep)
        assertEquals(CoachPanelMode.PAIRING_KEYPAD, state.panelMode)
    }

    @Test
    fun updateAdbPorts_duringPromotionKeepsPromotingStep() {
        val store = ActivationCoachStateStore()
        store.updatePromotionState(true)
        store.updateAdbPorts(pairingPort = 41234, connectPort = 39876, attemptToken = "tok-2")

        assertEquals(CoachWizardStep.PROMOTING, store.state.value.wizardStep)
        assertTrue(store.state.value.isPromoting)
    }

    @Test
    fun miniHistory_keepsAtMostTwoTurns() {
        val store = ActivationCoachStateStore()
        store.appendTurn("u1", "a1")
        store.appendTurn("u2", "a2")
        store.appendTurn("u3", "a3")

        val history = store.getMiniHistory()
        assertEquals(4, history.size)
        assertEquals(AssistantMessageEntity.ROLE_USER, history[0].role)
        assertEquals("u2", history[0].content)
        assertEquals("a2", history[1].content)
        assertEquals("u3", history[2].content)
        assertEquals("a3", history[3].content)
    }

    @Test
    fun recordError_mapsStepAndClearsHistory() {
        val store = ActivationCoachStateStore()
        store.appendTurn("u1", "a1")
        store.incrementRetryCountOnStep()

        store.recordError(CoachErrorCode.XIAOMI_SECURITY_SETTINGS)
        assertEquals(CoachWizardStep.ERROR_OEM_PERMISSION, store.state.value.wizardStep)
        assertEquals(CoachErrorCode.XIAOMI_SECURITY_SETTINGS, store.state.value.lastErrorCode)
        assertEquals(0, store.state.value.retryCountOnStep)
        assertTrue(store.getMiniHistory().isEmpty())

        store.recordError(CoachErrorCode.ACCOUNTS_BLOCKING)
        assertEquals(CoachWizardStep.ERROR_ACCOUNTS, store.state.value.wizardStep)
    }

    @Test
    fun incrementRetryCount_capsAtTen() {
        val store = ActivationCoachStateStore()
        repeat(15) { store.incrementRetryCountOnStep() }
        assertEquals(10, store.state.value.retryCountOnStep)
    }

    @Test
    fun resetOnActivationSuccess_clearsAllStateAndHistory() {
        val store = ActivationCoachStateStore()
        store.updateAdbPorts(pairingPort = 41234, connectPort = 39876, attemptToken = "tok-3")
        store.setBubbleRunning(true)
        store.setUserDismissedBubble(true)
        store.setMediaProjectionActive(true)
        store.recordError(CoachErrorCode.PAIRING_FAILED)
        store.appendTurn("u1", "a1")

        store.resetOnActivationSuccess()

        val state = store.state.value
        assertEquals(CoachWizardStep.OEM_PREFLIGHT, state.wizardStep)
        assertEquals(0, state.pairingPort)
        assertEquals(0, state.connectPort)
        assertEquals(CoachErrorCode.NONE, state.lastErrorCode)
        assertFalse(state.isBubbleRunning)
        assertFalse(state.isUserDismissedBubble)
        assertFalse(state.isMediaProjectionActive)
        assertEquals(CoachAiState.Idle, state.aiState)
        assertTrue(store.getMiniHistory().isEmpty())
    }

    @Test
    fun resetAiStateIfCapturing_onlyResetsCapturingState() {
        val store = ActivationCoachStateStore()
        store.setAiState(CoachAiState.Capturing)
        store.resetAiStateIfCapturing()
        assertEquals(CoachAiState.Idle, store.state.value.aiState)

        store.setAiState(CoachAiState.Analyzing)
        store.resetAiStateIfCapturing()
        assertEquals(CoachAiState.Analyzing, store.state.value.aiState)
    }
}
