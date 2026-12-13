package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.BlockingUserCategory
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisioningWizardViewModelTest {

    @Test
    fun `interrupted discovery waits for user and resumes the saved attempt once`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            var observedAttempt = 0
            vm.resumeConnectDiscoveryAction = { attempt ->
                observedAttempt = attempt
                PromotionResult.Success
            }
            vm.offerConnectDiscoveryResume(2)
            assertEquals(0, observedAttempt)
            assertEquals(2, vm.uiState.value.resumeConnectDiscoveryAttempt)
            vm.retryAlreadyPaired()
            assertEquals(2, observedAttempt)
            assertNull(vm.uiState.value.resumeConnectDiscoveryAttempt)
            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed resume allows new pairing and clears progress`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.resumeConnectDiscoveryAction = { PromotionResult.Failure("Missing key") }
            vm.offerConnectDiscoveryResume(2)
            vm.setConnectDiscoveryAttempt(2)
            vm.retryAlreadyPaired()
            assertNull(vm.uiState.value.resumeConnectDiscoveryAttempt)
            assertFalse(vm.uiState.value.isConnectRecovery)
            assertEquals(0, vm.uiState.value.connectDiscoveryAttempt)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `expiry releases manual recovery and clears its port`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.enterConnectRecovery()
            vm.updateManualPorts(null, 41234)
            vm.exitConnectRecovery()
            assertFalse(vm.uiState.value.isConnectRecovery)
            assertNull(vm.uiState.value.manualConnectPort)
        } finally {
            scope.cancel()
        }
    }

    private fun createViewModel(
        scope: CoroutineScope,
        pairAction: suspend (Int, Int, String) -> PromotionResult = { _, _, _ -> PromotionResult.Success },
        removeAction: suspend (Int, Set<Int>) -> PromotionResult = { _, _ -> PromotionResult.Success },
        isActiveCheck: () -> Boolean = { false }
    ): ProvisioningWizardViewModel {
        return ProvisioningWizardViewModel(Application()).apply {
            ioDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = scope
            pairAndPromoteAction = pairAction
            removeSecondaryUsersAndPromoteAction = removeAction
            isPromotionActiveCheck = isActiveCheck
        }
    }

    @Test
    fun `updateDiscoveredPorts preserves existing connect port when new connect port is zero`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(pairingPort = 37000, connectPort = 41000)
            vm.updateDiscoveredPorts(pairingPort = 37001, connectPort = 0)

            assertEquals(37001, vm.uiState.value.discoveredPairingPort)
            assertEquals(41000, vm.uiState.value.discoveredConnectPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `confirmed connect service loss clears stale port while partial updates preserve it`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(37000, 41000)
            vm.updateDiscoveredPorts(37000, 0)
            assertEquals(41000, vm.uiState.value.discoveredConnectPort)
            vm.updateDiscoveredPorts(37000, 0, connectServiceLost = true)
            assertEquals(0, vm.uiState.value.discoveredConnectPort)
            vm.updateDiscoveredPorts(37000, 42000)
            assertEquals(42000, vm.uiState.value.discoveredConnectPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion emits PromotionSucceeded and clears promoting flag`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                pairAction = { pairing, connect, code ->
                    assertEquals(37000, pairing)
                    assertEquals("Automatic discovery must allow fallback", 0, connect)
                    assertEquals("123456", code)
                    PromotionResult.Success
                }
            )
            vm.updateDiscoveredPorts(37000, 41000)

            vm.startPairingAndPromotion("123456")

            assertFalse(vm.uiState.value.isPromoting)
            assertNull(vm.uiState.value.pendingBlockingUsersJson)
            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion stores pending users JSON on SecondaryUsersBlocking`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val users = listOf(
                BlockingSecondaryUser(
                    userId = 10,
                    rawName = "Work",
                    flagsHex = "0x30",
                    category = BlockingUserCategory.WORK_PROFILE,
                    installedAppNames = emptyList(),
                    installedPackageNames = emptyList(),
                    isAppsInspectionBlocked = false
                )
            )
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _ -> PromotionResult.SecondaryUsersBlocking(users) }
            )

            vm.startPairingAndPromotion("654321")

            assertFalse(vm.uiState.value.isPromoting)
            assertFalse(vm.uiState.value.pendingBlockingUsersJson.isNullOrBlank())
            assertEquals(ProvisioningWizardEvent.SecondaryUsersBlocking(users), vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion ignores duplicate calls while promotion is active`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _ ->
                    calls++
                    gate.await()
                    PromotionResult.Success
                }
            ).apply {
                ioDispatcher = Dispatchers.IO
            }

            vm.startPairingAndPromotion("111111")
            assertTrue(vm.uiState.value.isPromoting)

            vm.startPairingAndPromotion("222222")
            gate.complete(Unit)

            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())
            assertEquals(1, calls)
            assertFalse(vm.uiState.value.isPromoting)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startRemoveSecondaryUsersAndPromote emits UnexpectedError when action throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                removeAction = { _, _ -> throw IllegalStateException("adb dropped") }
            )
            vm.updateDiscoveredPorts(37000, 41000)

            vm.startRemoveSecondaryUsersAndPromote(setOf(10))

            assertFalse(vm.uiState.value.isPromoting)
            assertFalse(vm.uiState.value.isCleaningSecondaryUsers)
            assertEquals(
                ProvisioningWizardEvent.UnexpectedError("IllegalStateException", "adb dropped"),
                vm.events.first()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion uses manual ports when radar failed and allows zero connectPort`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var observedPairing = -1
            var observedConnect = -1
            val vm = createViewModel(
                scope = scope,
                pairAction = { pairing, connect, _ ->
                    observedPairing = pairing
                    observedConnect = connect
                    PromotionResult.Success
                }
            )
            vm.setAutoDiscoveryExhausted(true)
            vm.setManualPortExpanded(true)
            vm.updateManualPorts(pairingPort = 38123, connectPort = null)

            vm.startPairingAndPromotion("123456")

            assertEquals(38123, observedPairing)
            assertEquals(0, observedConnect)
            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())

            // Radar discovery clears exhausted flag without wiping manual ports
            vm.updateDiscoveredPorts(pairingPort = 39000, connectPort = 0)
            assertFalse(vm.uiState.value.isAutoDiscoveryExhausted)
            assertEquals(39000, vm.uiState.value.effectivePairingPort())
            assertEquals(38123, vm.uiState.value.manualPairingPort)

            vm.updateDiscoveredPorts(39000, 41000)
            vm.updateManualPorts(38123, 41234)
            vm.startPairingAndPromotion("123456")
            assertEquals(41234, observedConnect)
            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `manual ports validate range, override stale connect port when expanded, and external outcome does not unlock active local promotion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                isActiveCheck = { true },
                pairAction = { _, _, _ -> PromotionResult.Success }
            )
            // Out-of-range ports normalize to null
            vm.updateManualPorts(pairingPort = 0, connectPort = 70000)
            assertNull(vm.uiState.value.manualPairingPort)
            assertNull(vm.uiState.value.manualConnectPort)

            // When manual ports are expanded, manualConnectPort overrides stale discoveredConnectPort
            vm.updateDiscoveredPorts(pairingPort = 0, connectPort = 35000)
            vm.updateManualPorts(pairingPort = 37111, connectPort = 41234)
            vm.setManualPortExpanded(true)
            assertEquals(41234, vm.uiState.value.effectiveConnectPort())

            // Verify concurrent external outcome broadcast does not clear isPromoting during active local promotion
            var duringPromotionPromotingState = false
            val concurrentVm = createViewModel(scope = scope)
            concurrentVm.updateDiscoveredPorts(37000, 41000)
            concurrentVm.pairAndPromoteAction = { _, _, _ ->
                concurrentVm.isPromotionActiveCheck = { true }
                concurrentVm.onExternalBroadcastFailureWithOutcome(
                    blockingUsers = emptyList(),
                    oemType = com.drmohammed.antiporn.provisioning.engine.OemPermissionType.XIAOMI_SECURITY_SETTINGS,
                    accountsPayload = null,
                    errorMessage = "oem"
                )
                duringPromotionPromotingState = concurrentVm.uiState.value.isPromoting
                PromotionResult.Success
            }
            concurrentVm.startPairingAndPromotion("123456")
            assertTrue("Concurrent external outcome broadcast must not clear isPromoting during local promotion", duringPromotionPromotingState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `shouldSuggestSplitScreenFallback triggers at 2 captures, respects dismiss, and resets on promotion`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gate = CompletableDeferred<Unit>()
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _ ->
                    gate.await()
                    PromotionResult.Success
                }
            ).apply {
                ioDispatcher = Dispatchers.IO
            }

            assertFalse(vm.uiState.value.shouldSuggestSplitScreenFallback())

            vm.updateUnsubmittedPortCaptureCount(1)
            assertFalse(vm.uiState.value.shouldSuggestSplitScreenFallback())

            vm.updateUnsubmittedPortCaptureCount(2)
            assertTrue(vm.uiState.value.shouldSuggestSplitScreenFallback())

            vm.dismissSplitScreenEscalation()
            assertFalse(vm.uiState.value.shouldSuggestSplitScreenFallback())

            // Test reset when promotion starts
            val vm2 = createViewModel(
                scope = scope,
                pairAction = { _, _, _ ->
                    gate.await()
                    PromotionResult.Success
                }
            ).apply {
                ioDispatcher = Dispatchers.IO
            }
            vm2.updateDiscoveredPorts(pairingPort = 37000, connectPort = 41000, unsubmittedCaptureCount = 2)
            assertTrue(vm2.uiState.value.shouldSuggestSplitScreenFallback())

            vm2.startPairingAndPromotion("123456")
            assertEquals(0, vm2.uiState.value.unsubmittedPortCaptureCount)
            assertFalse(vm2.uiState.value.shouldSuggestSplitScreenFallback())

            gate.complete(Unit)
        } finally {
            scope.cancel()
        }
    }
}
