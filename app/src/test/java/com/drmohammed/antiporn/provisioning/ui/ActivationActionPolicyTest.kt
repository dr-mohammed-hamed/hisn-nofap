package com.drmohammed.antiporn.provisioning.ui

import com.drmohammed.antiporn.provisioning.engine.ActivationBlockReason
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationKind
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.DiscoveryStopReason
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6 regression tests for [ActivationActionPolicy] covering U01, U02, U05, U06, U07
 * across both Device Owner Wizard and Silent Permission Upgrade screens.
 */
class ActivationActionPolicyTest {

    private fun baseInput(
        flowMode: WirelessAdbFlowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
        owner: ActivationOperationOwner = ActivationOperationOwner.WIZARD_UI
    ) = ActivationActionInput(
        flowMode = flowMode,
        screenOwner = owner,
        isWifiConnected = true,
        isDevOptionsEnabled = true,
        isWirelessDebuggingEnabled = true,
        hasSavedPairingKey = false,
        isConnectRecovery = false,
        resumeConnectDiscoveryAttempt = null,
        hasPendingFreezeRecovery = false,
        discoveredPairingPort = 0,
        discoveredConnectPort = 0,
        rawPairingCode = "",
        rawManualPairingPort = "",
        rawManualConnectPort = "",
        isManualPortsExpanded = false
    )

    @Test
    fun u01_validSixDigitCodeWithoutPairingPort_explainsMissingPortAndKeepsFastPathSeparate() {
        val decision = ActivationActionPolicy.evaluate(
            baseInput().copy(
                hasSavedPairingKey = true,
                rawPairingCode = "012345",
                discoveredPairingPort = 0
            )
        )
        assertFalse(decision.primaryActionEnabled)
        assertEquals(ActivationDisabledReason.MISSING_PAIRING_PORT, decision.primaryDisabledReason)
        assertTrue(decision.showManualPortsToggle)
        assertTrue("Saved-key fast path has independent decision", decision.showFastPathCard)
        assertEquals(FastPathActionMode.TRY_CONNECT, decision.fastPathMode)
        assertTrue(decision.fastPathEnabled)
        assertTrue(decision.showFastPathManualPortAction)
    }

    @Test
    fun u02_discoveryDenied_opensBothManualSectionAndManualPortsImmediatelyWithoutWaiting() {
        val deniedOpState = ActivationOperationState(
            pairingDiscoveryStopReason = DiscoveryStopReason.PERMISSION_DENIED,
            connectDiscoveryStopReason = DiscoveryStopReason.PERMISSION_DENIED,
            blockReason = ActivationBlockReason.DISCOVERY_DENIED
        )
        listOf(
            WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING to ActivationOperationOwner.WIZARD_UI,
            WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE to ActivationOperationOwner.SILENT_UPGRADE_UI
        ).forEach { (mode, owner) ->
            val decision = ActivationActionPolicy.evaluate(
                baseInput(mode, owner).copy(
                    hasSavedPairingKey = true,
                    isAutoDiscoveryExhausted = false,
                    isManualPortsExpanded = false,
                    operationState = deniedOpState
                )
            )
            assertTrue("$mode must signal auto-expand manual ports immediately on denial", decision.shouldAutoExpandManualPorts)
            assertFalse("$mode must not visually force fields when ViewModel collapsed state is false", decision.showManualPortsInputs)
            assertTrue(decision.isPairingDiscoveryDenied)
            assertTrue(decision.isConnectDiscoveryDenied)
            assertTrue("Saved-key connect attempt stays available", decision.fastPathEnabled)

            val expandedDecision = ActivationActionPolicy.evaluate(
                baseInput(mode, owner).copy(
                    hasSavedPairingKey = true,
                    isManualPortsExpanded = true,
                    operationState = deniedOpState
                )
            )
            assertTrue("$mode expanded state shows manual inputs and manual section", expandedDecision.showManualPortsInputs)
            assertTrue(expandedDecision.shouldAutoExpandManualSection)
        }
    }

    @Test
    fun u02_connectRecovery_requiresOnlyConnectPortAndAllowsSubmitWithoutPairingCode() {
        val waitingConnect = ActivationActionPolicy.evaluate(
            baseInput().copy(
                isConnectRecovery = true,
                rawPairingCode = "",
                rawManualPairingPort = "",
                rawManualConnectPort = ""
            )
        )
        assertFalse(waitingConnect.primaryActionEnabled)
        assertEquals(ActivationDisabledReason.MISSING_CONNECT_PORT, waitingConnect.primaryDisabledReason)
        assertTrue(waitingConnect.shouldAutoExpandManualPorts)
        assertFalse(waitingConnect.showFastPathCard)

        val readyConnect = ActivationActionPolicy.evaluate(
            baseInput().copy(
                isConnectRecovery = true,
                rawManualConnectPort = "٤١٢٣٤"
            )
        )
        assertTrue(readyConnect.primaryActionEnabled)
        assertEquals(ActivationDisabledReason.NONE, readyConnect.primaryDisabledReason)
        assertEquals(41234, readyConnect.validation.explicitManualConnectPort)
    }

    @Test
    fun u02_pairingWithOnlyPairingPortAndCode_succeedsWithoutRequiringConnectPort() {
        val decision = ActivationActionPolicy.evaluate(
            baseInput().copy(
                isManualPortsExpanded = true,
                rawPairingCode = "٠٠١٢٣٤",
                rawManualPairingPort = "37123",
                rawManualConnectPort = ""
            )
        )
        assertTrue(decision.primaryActionEnabled)
        assertEquals(ActivationDisabledReason.NONE, decision.primaryDisabledReason)
        assertEquals("001234", decision.validation.codeResult.validCodeOrNull)
        assertEquals(37123, decision.validation.effectivePairingPort)
        assertEquals(0, decision.validation.explicitManualConnectPort)
    }

    @Test
    fun u05_invalidManualPortInFastPath_blocksFastPathWithExplicitIpError() {
        val decision = ActivationActionPolicy.evaluate(
            baseInput().copy(
                hasSavedPairingKey = true,
                isManualPortsExpanded = true,
                rawManualConnectPort = "192.168.1.4:41234"
            )
        )
        assertFalse(decision.fastPathEnabled)
        assertEquals(ActivationDisabledReason.INVALID_CONNECT_PORT_IP, decision.fastPathDisabledReason)
    }

    @Test
    fun u06_u07_activeNotificationOperationDisablesBothScreensAndReEnablesOnTerminalState() {
        val activeFromNotif = ActivationOperationState(
            operationId = 42L,
            flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
            owner = ActivationOperationOwner.NOTIFICATION_SERVICE,
            kind = ActivationOperationKind.PAIR_AND_PROMOTE,
            stage = ActivationOperationStage.PAIRING,
            isCancellable = true
        )
        val wizardWhileNotifBusy = ActivationActionPolicy.evaluate(
            baseInput().copy(
                rawPairingCode = "123456",
                discoveredPairingPort = 37123,
                hasSavedPairingKey = true,
                operationState = activeFromNotif
            )
        )
        assertTrue(wizardWhileNotifBusy.isBusy)
        assertFalse(wizardWhileNotifBusy.primaryActionEnabled)
        assertEquals(ActivationDisabledReason.OPERATION_IN_PROGRESS_OTHER, wizardWhileNotifBusy.primaryDisabledReason)
        assertFalse("Notification-owned operation must not show Wizard cancel button", wizardWhileNotifBusy.showCancelAction)
        assertFalse(wizardWhileNotifBusy.showFastPathCard)

        val terminalCompleted = activeFromNotif.copy(
            stage = ActivationOperationStage.COMPLETED,
            isCancellable = false
        )
        val wizardAfterNotifComplete = ActivationActionPolicy.evaluate(
            baseInput().copy(
                rawPairingCode = "123456",
                discoveredPairingPort = 37123,
                hasSavedPairingKey = true,
                operationState = terminalCompleted
            )
        )
        assertFalse(wizardAfterNotifComplete.isBusy)
        assertTrue(wizardAfterNotifComplete.primaryActionEnabled)
        assertTrue(wizardAfterNotifComplete.fastPathEnabled)
    }

    @Test
    fun u06_u07_ownedOperationExposesCancelOnlyBeforeSystemMutationAndBindsOperationId() {
        val pairingOwned = ActivationOperationState(
            operationId = 77L,
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            owner = ActivationOperationOwner.SILENT_UPGRADE_UI,
            kind = ActivationOperationKind.PAIR_AND_SILENT_UPGRADE,
            stage = ActivationOperationStage.PAIRING,
            isCancellable = true
        )
        val beforeMutation = ActivationActionPolicy.evaluate(
            baseInput(
                WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                ActivationOperationOwner.SILENT_UPGRADE_UI
            ).copy(operationState = pairingOwned)
        )
        assertTrue(beforeMutation.showCancelAction)
        assertEquals(77L, beforeMutation.cancelOperationId)
        assertFalse(beforeMutation.showNonCancellableProgressNote)

        val mutatingOwned = pairingOwned.copy(
            stage = ActivationOperationStage.MUTATING_SYSTEM,
            isCancellable = false
        )
        val duringMutation = ActivationActionPolicy.evaluate(
            baseInput(
                WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                ActivationOperationOwner.SILENT_UPGRADE_UI
            ).copy(operationState = mutatingOwned)
        )
        assertFalse(duringMutation.showCancelAction)
        assertEquals(0L, duringMutation.cancelOperationId)
        assertTrue(duringMutation.showNonCancellableProgressNote)
    }
}
