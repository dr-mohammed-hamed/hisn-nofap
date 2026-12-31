package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.BlockingUserCategory
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.profiles.DeviceActivationProfile
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
            vm.updateDiscoveredPorts(37000, 0)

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
            vm.updateDiscoveredPorts(37000, 0)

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

            // N07: When manual ports are expanded with a valid manualPairingPort, it takes precedence over radar.
            vm.updateDiscoveredPorts(pairingPort = 39000, connectPort = 0)
            assertFalse(vm.uiState.value.isAutoDiscoveryExhausted)
            assertEquals(38123, vm.uiState.value.effectivePairingPort())
            assertEquals(38123, vm.uiState.value.manualPairingPort)

            vm.updateDiscoveredPorts(39000, 41000)
            vm.updateManualPorts(38123, 41234)
            vm.startPairingAndPromotion("123456")
            assertEquals(41234, observedConnect)
            assertEquals(ProvisioningWizardEvent.PromotionSucceeded, vm.events.first())

            // N07: When collapsed, hidden manual ports are completely ignored.
            vm.setManualPortExpanded(false)
            assertEquals(39000, vm.uiState.value.effectivePairingPort())
            assertEquals(41000, vm.uiState.value.effectiveConnectPort())
            assertEquals(0, vm.uiState.value.explicitManualConnectPort())
            vm.startPairingAndPromotion("123456")
            assertEquals(39000, observedPairing)
            assertEquals(0, observedConnect)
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

    @Test
    fun `N07 invalid or equal expanded manual ports block pairing submission`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var calls = 0
            val vm = createViewModel(scope, pairAction = { _, _, _ -> calls++; PromotionResult.Success })
            vm.updateDiscoveredPorts(37000, 41000)
            vm.setManualPortExpanded(true)

            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = true)
            assertTrue(vm.uiState.value.hasInvalidExpandedManualPort())
            vm.startPairingAndPromotion("123456")
            assertEquals(0, calls)

            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
            vm.updateManualPorts(pairingPort = 40000, connectPort = 40000)
            assertTrue(vm.uiState.value.hasMatchingManualPorts())
            vm.startPairingAndPromotion("123456")
            assertEquals(0, calls)

            // Collapsed matching ports do not block radar-based submission
            vm.setManualPortExpanded(false)
            assertFalse(vm.uiState.value.hasMatchingManualPorts())
            vm.startPairingAndPromotion("123456")
            assertEquals(1, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `N08 retryAlreadyPaired and removeSecondaryUsers pass zero for discovered port`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var retryPort = -1
            var removePort = -1
            val vm = createViewModel(
                scope = scope,
                removeAction = { port, _ -> removePort = port; PromotionResult.Success }
            ).apply {
                promoteIfAlreadyPairedAction = { port -> retryPort = port; PromotionResult.Success }
            }
            vm.updateDiscoveredPorts(pairingPort = 37000, connectPort = 41000)
            vm.retryAlreadyPaired()
            assertEquals("Discovered connect port must not be passed as explicitPort", 0, retryPort)

            vm.startRemoveSecondaryUsersAndPromote(setOf(10))
            assertEquals("Discovered connect port must not be passed as explicitPort", 0, removePort)

            vm.setManualPortExpanded(true)
            vm.updateManualPorts(pairingPort = null, connectPort = 42345)
            vm.retryAlreadyPaired()
            assertEquals(42345, retryPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `N13 cancellation invokes non-cancellable cleanup hook before rethrowing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var cleanupPort = -1
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(37000, 41555)
            vm.pairAndPromoteAction = { _, _, _ -> throw kotlinx.coroutines.CancellationException("vm cleared") }
            vm.onCancellationCleanup = { port -> cleanupPort = port }

            vm.startPairingAndPromotion("123456")
            assertEquals(0, cleanupPort)
            assertFalse(vm.uiState.value.isPromoting)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `N13 cancellation cleanup skips stopping service when DO active or flow not owned by DO wizard`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var stopCalls = 0
            val vm = createViewModel(scope).apply {
                isDeviceOwnerCheck = { true }
                stopOwnedServiceAction = { stopCalls++ }
            }
            vm.performCancellationCleanup(41000)
            assertEquals("Must not stop service when Device Owner is already active", 0, stopCalls)

            vm.isDeviceOwnerCheck = { false }
            vm.isPromotionActiveCheck = { true }
            vm.performCancellationCleanup(41000)
            assertEquals("Must not stop service while promotion is active", 0, stopCalls)

            vm.isPromotionActiveCheck = { false }
            vm.performCancellationCleanup(41000)
            assertEquals("Stops owned service when idle and DO not active", 1, stopCalls)

            assertFalse(
                com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService.shouldStopServiceForOwner(
                    isDeviceOwner = false,
                    activeFlowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
                    expectedMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    isServicePromoting = false,
                    isExternalPromotionActive = false
                )
            )
            assertFalse(
                com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService.shouldStopServiceForOwner(
                    isDeviceOwner = true,
                    activeFlowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    expectedMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    isServicePromoting = false,
                    isExternalPromotionActive = false
                )
            )
            assertTrue(
                com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService.shouldStopServiceForOwner(
                    isDeviceOwner = false,
                    activeFlowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    expectedMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    isServicePromoting = false,
                    isExternalPromotionActive = false
                )
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `D11 partial success positive button only launches silent upgrade when offerUpgrade is true on API 30+`() {
        assertTrue(
            ProvisioningWizardActivity.shouldLaunchSilentUpgradeAfterPartialSuccess(
                positiveClicked = true,
                offerUpgrade = true,
                sdkInt = 30
            )
        )
        assertFalse(
            "Continue to App (offerUpgrade=false) must NOT misroute to SilentActivationUpgradeActivity",
            ProvisioningWizardActivity.shouldLaunchSilentUpgradeAfterPartialSuccess(
                positiveClicked = true,
                offerUpgrade = false,
                sdkInt = 34
            )
        )
        assertFalse(
            "Negative button must always continue to MainActivity",
            ProvisioningWizardActivity.shouldLaunchSilentUpgradeAfterPartialSuccess(
                positiveClicked = false,
                offerUpgrade = true,
                sdkInt = 34
            )
        )
        assertFalse(
            "API 29 must never launch Wireless ADB silent upgrade",
            ProvisioningWizardActivity.shouldLaunchSilentUpgradeAfterPartialSuccess(
                positiveClicked = true,
                offerUpgrade = true,
                sdkInt = 29
            )
        )
    }

    @Test
    fun `startPairingAndPromotion cancels hung attempt when scope is cancelled and runs cleanup`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        var cleanupCalled = false
        val vm = createViewModel(
            scope = scope,
            pairAction = { _, _, _ ->
                started.complete(Unit)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        ).apply {
            onCancellationCleanup = { cleanupCalled = true }
        }
        vm.updateDiscoveredPorts(pairingPort = 37123, connectPort = 41234)
        vm.startPairingAndPromotion("123456")
        started.await()
        scope.cancel()
        cancelled.await()
        assertTrue("Cancellation cleanup must run after cancelling hung pairing", cleanupCalled)
    }

    @Test
    fun `shouldShowFastPathCard is true only when saved key exists and wizard is idle without recovery or resume`() {
        val base = ProvisioningWizardUiState(
            hasSavedPairingKey = true,
            isPromoting = false,
            isConnectRecovery = false,
            resumeConnectDiscoveryAttempt = null
        )
        assertTrue(base.shouldShowFastPathCard())
        assertFalse(base.copy(isConnectRecovery = true).shouldShowFastPathCard())
        assertFalse(base.copy(resumeConnectDiscoveryAttempt = 1).shouldShowFastPathCard())
        assertFalse(base.copy(isPromoting = true).shouldShowFastPathCard())
        assertFalse(base.copy(hasSavedPairingKey = false).shouldShowFastPathCard())
    }

    @Test
    fun `isFastPathReadyToActivate accepts wireless debugging enabled or valid connect port`() {
        assertTrue(
            ProvisioningWizardUiState(
                isWirelessDebuggingEnabled = true,
                discoveredConnectPort = 0
            ).isFastPathReadyToActivate()
        )
        assertTrue(
            ProvisioningWizardUiState(
                isWirelessDebuggingEnabled = false,
                discoveredConnectPort = 41234
            ).isFastPathReadyToActivate()
        )
        assertFalse(
            ProvisioningWizardUiState(
                isWirelessDebuggingEnabled = false,
                discoveredConnectPort = 0
            ).isFastPathReadyToActivate()
        )
    }

    @Test
    fun `canRunFastPathNow requires valid wifi, visibility, and readiness`() {
        val ready = ProvisioningWizardUiState(
            hasSavedPairingKey = true,
            isWirelessDebuggingEnabled = true,
            discoveredConnectPort = 0
        )
        assertFalse(ready.canRunFastPathNow(isWifiValid = false))
        assertTrue(ready.canRunFastPathNow(isWifiValid = true))
        assertFalse(ready.copy(isWirelessDebuggingEnabled = false).canRunFastPathNow(isWifiValid = true))
    }

    @Test
    fun `refreshPairingReadiness updates hasSavedPairingKey and isWirelessDebuggingEnabled via hooks`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = true
            var wirelessEnabled = true
            val vm = createViewModel(scope).apply {
                hasSavedPairingKeyCheck = { hasKey }
                isWirelessDebuggingEnabledCheck = { wirelessEnabled }
            }

            vm.refreshPairingReadiness(Application())
            assertTrue(vm.uiState.value.hasSavedPairingKey)
            assertTrue(vm.uiState.value.isWirelessDebuggingEnabled)

            hasKey = false
            wirelessEnabled = false
            vm.refreshPairingReadiness(Application())
            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.isWirelessDebuggingEnabled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryAlreadyPaired rechecks saved key in finally and hides fast path when purged`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = true
            val vm = createViewModel(scope).apply {
                hasSavedPairingKeyCheck = { hasKey }
                isWirelessDebuggingEnabledCheck = { true }
                promoteIfAlreadyPairedAction = {
                    hasKey = false
                    PromotionResult.Failure(
                        message = "Not paired",
                        reason = com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason.NOT_PAIRED
                    )
                }
            }

            vm.refreshPairingReadiness(Application())
            assertTrue(vm.uiState.value.hasSavedPairingKey)
            assertTrue(vm.uiState.value.shouldShowFastPathCard())

            vm.retryAlreadyPaired()
            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.shouldShowFastPathCard())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion refreshes saved key after completion so fast path appears when pairing succeeded`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = false
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _ ->
                    hasKey = true
                    PromotionResult.Failure("Promotion failed after pairing")
                }
            ).apply {
                hasSavedPairingKeyCheck = { hasKey }
                isWirelessDebuggingEnabledCheck = { true }
            }

            vm.refreshPairingReadiness(Application())
            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.shouldShowFastPathCard())

            vm.updateDiscoveredPorts(37000, 0)
            vm.startPairingAndPromotion("123456")
            assertTrue(vm.uiState.value.hasSavedPairingKey)
            assertTrue(vm.uiState.value.shouldShowFastPathCard())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryAlreadyPaired rechecks saved key in finally even when action throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = true
            val vm = createViewModel(scope).apply {
                hasSavedPairingKeyCheck = { hasKey }
                isWirelessDebuggingEnabledCheck = { true }
                promoteIfAlreadyPairedAction = {
                    hasKey = false
                    throw IllegalStateException("Boom after key purge")
                }
            }

            vm.refreshPairingReadiness(Application())
            assertTrue(vm.uiState.value.hasSavedPairingKey)

            vm.retryAlreadyPaired()
            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.shouldShowFastPathCard())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startPairingAndPromotion rechecks saved key in finally even when action throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = false
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _ ->
                    hasKey = true
                    throw IllegalStateException("Boom after pairing wrote key")
                }
            ).apply {
                hasSavedPairingKeyCheck = { hasKey }
                isWirelessDebuggingEnabledCheck = { true }
            }

            vm.refreshPairingReadiness(Application())
            assertFalse(vm.uiState.value.hasSavedPairingKey)

            vm.updateDiscoveredPorts(37000, 0)
            vm.startPairingAndPromotion("123456")
            assertTrue(vm.uiState.value.hasSavedPairingKey)
            assertTrue(vm.uiState.value.shouldShowFastPathCard())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `refreshPairingReadiness clears stale discovered connect port when wireless debugging is off`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope).apply {
                hasSavedPairingKeyCheck = { true }
                isWirelessDebuggingEnabledCheck = { false }
            }
            vm.updateDiscoveredPorts(pairingPort = 0, connectPort = 41234)
            assertEquals(41234, vm.uiState.value.discoveredConnectPort)

            vm.refreshPairingReadiness(Application())
            assertFalse(vm.uiState.value.isWirelessDebuggingEnabled)
            assertEquals(0, vm.uiState.value.discoveredConnectPort)
            assertFalse(vm.uiState.value.isFastPathReadyToActivate())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `acknowledgeUnknownOemStep sets flag and toggleAlternativeMethods flips visibility flag`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            assertFalse(vm.uiState.value.isOemUnknownAcknowledged)
            assertFalse(vm.uiState.value.isAlternativeMethodsExpanded)

            vm.acknowledgeUnknownOemStep()
            assertTrue(vm.uiState.value.isOemUnknownAcknowledged)

            vm.toggleAlternativeMethods()
            assertTrue(vm.uiState.value.isAlternativeMethodsExpanded)

            vm.toggleAlternativeMethods()
            assertFalse(vm.uiState.value.isAlternativeMethodsExpanded)

            vm.restoreChecklistFlags(oemUnknownAcknowledged = false, alternativeMethodsExpanded = true)
            assertFalse(vm.uiState.value.isOemUnknownAcknowledged)
            assertTrue(vm.uiState.value.isAlternativeMethodsExpanded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `warmProfileAndPreFlight sets loaded flag, resets ack on NEEDS_ACTION and profile change, and survives errors`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            val app = Application()
            val samsungProfile = DeviceActivationProfile(
                id = "samsung_oneui_7",
                oemFamily = OemFamily.SAMSUNG,
                displayName = "Samsung OneUI 7",
                evidenceNote = "test"
            )
            val oplusProfile = DeviceActivationProfile(
                id = "oplus_coloros_15",
                oemFamily = OemFamily.OPLUS,
                displayName = "ColorOS 15",
                evidenceNote = "test"
            )

            vm.acknowledgeUnknownOemStep()
            assertTrue(vm.uiState.value.isOemUnknownAcknowledged)
            assertFalse(vm.uiState.value.isPreFlightLoaded)

            vm.profileWarmProvider = {
                samsungProfile to OemPreFlightInspection(OemPreFlightStatus.UNKNOWN, OemPermissionType.SAMSUNG_AUTO_BLOCKER)
            }
            vm.warmProfileAndPreFlight(app)
            assertTrue(vm.uiState.value.isPreFlightLoaded)
            assertEquals("samsung_oneui_7", vm.uiState.value.activationProfile.id)
            assertTrue(vm.uiState.value.isOemUnknownAcknowledged)

            vm.profileWarmProvider = {
                oplusProfile to OemPreFlightInspection(OemPreFlightStatus.UNKNOWN, OemPermissionType.REALME_OPPO_PERMISSION_MONITORING)
            }
            vm.warmProfileAndPreFlight(app)
            assertEquals("oplus_coloros_15", vm.uiState.value.activationProfile.id)
            assertFalse(vm.uiState.value.isOemUnknownAcknowledged)

            vm.acknowledgeUnknownOemStep()
            vm.profileWarmProvider = {
                oplusProfile to OemPreFlightInspection(OemPreFlightStatus.NEEDS_ACTION, OemPermissionType.REALME_OPPO_PERMISSION_MONITORING)
            }
            vm.warmProfileAndPreFlight(app)
            assertFalse(vm.uiState.value.isOemUnknownAcknowledged)

            vm.profileWarmProvider = { error("boom") }
            vm.warmProfileAndPreFlight(app)
            assertTrue(vm.uiState.value.isPreFlightLoaded)
            assertEquals("oplus_coloros_15", vm.uiState.value.activationProfile.id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `u04_u05_wizardViewModel rejects invalid manual fallback and normalizes Arabic leading-zero code`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var submittedCode: String? = null
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, code ->
                    submittedCode = code
                    PromotionResult.Success
                }
            )
            vm.updateDiscoveredPorts(37123, 41234)
            vm.setManualPortExpanded(true)
            vm.updateManualPortValidation(pairingInvalid = true, connectInvalid = false)
            assertEquals("Invalid expanded manual pairing port must not fall back to mDNS", 0, vm.uiState.value.effectivePairingPort())

            // Matching manual connect port with discovered pairing port blocks submission
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
            vm.updateManualPorts(pairingPort = null, connectPort = 37123)
            assertTrue(vm.uiState.value.hasMatchingManualPorts())
            vm.startPairingAndPromotion("٠٠١٢٣٤")
            assertNull("Matching session ports must block startPairingAndPromotion", submittedCode)

            // Distinct valid connect port + Arabic digits with leading zeros succeeds
            vm.updateManualPorts(pairingPort = null, connectPort = 41234)
            assertFalse(vm.uiState.value.hasMatchingManualPorts())
            vm.startPairingAndPromotion("٠٠١٢٣٤")
            assertEquals("001234", submittedCode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `review6_timeoutAndDenialAutoExpandAndDeliverExactPortsToEngineWithoutZeroPortCalls`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val pairCalls = mutableListOf<Triple<Int, Int, String>>()
            val retryCalls = mutableListOf<Int>()
            val coordinator = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator()
            val vm = ProvisioningWizardViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                hasSavedPairingKeyCheck = { true }
                pairAndPromoteAction = { p, c, code ->
                    pairCalls.add(Triple(p, c, code))
                    PromotionResult.Success
                }
                promoteIfAlreadyPairedAction = { c ->
                    retryCalls.add(c)
                    PromotionResult.Success
                }
            }

            // 1. Timeout (setAutoDiscoveryExhausted) performs real one-time expansion in ViewModel state.
            vm.setAutoDiscoveryExhausted(true)
            assertTrue("Timeout must expand manual ports in ViewModel state", vm.uiState.value.isManualPortExpanded)

            val rawPair = "٣٧٠٠١"
            val rawConnect = "٣٧٠٠٢"
            val rawCode = "٠١٢٣٤٥"
            vm.updateManualPorts(
                ActivationInputValidator.validatePort(rawPair).validPortOrNull,
                ActivationInputValidator.validatePort(rawConnect).validPortOrNull
            )
            val timeoutDecision = ActivationActionPolicy.evaluate(
                ActivationActionInput(
                    flowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    screenOwner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI,
                    isWifiConnected = true,
                    isDevOptionsEnabled = true,
                    isWirelessDebuggingEnabled = true,
                    hasSavedPairingKey = true,
                    isConnectRecovery = false,
                    resumeConnectDiscoveryAttempt = null,
                    discoveredPairingPort = 0,
                    discoveredConnectPort = 0,
                    rawPairingCode = rawCode,
                    rawManualPairingPort = rawPair,
                    rawManualConnectPort = rawConnect,
                    isManualPortsExpanded = vm.uiState.value.isManualPortExpanded,
                    isAutoDiscoveryExhausted = vm.uiState.value.isAutoDiscoveryExhausted,
                    operationState = coordinator.state.value
                )
            )
            assertTrue(timeoutDecision.showManualPortsInputs)
            assertTrue(timeoutDecision.primaryActionEnabled)
            assertEquals(37001, timeoutDecision.validation.effectivePairingPort)
            assertEquals(37002, timeoutDecision.validation.effectiveConnectPort)

            vm.startPairingAndPromotion(timeoutDecision.validation.codeResult.validCodeOrNull.orEmpty())
            assertEquals(listOf(Triple(37001, 37002, "012345")), pairCalls)

            // 2. Saved-key fast path in same timeout state delivers explicit manual connect port 37002 (NOT 0).
            assertTrue(timeoutDecision.fastPathEnabled)
            vm.retryAlreadyPaired()
            assertEquals(listOf(37002), retryCalls)

            // 3. Explicit user Hide is respected by BOTH policy and ViewModel, and never submits port 0.
            vm.setManualPortExpanded(false)
            vm.onDiscoveryTerminallyStopped() // Must NOT re-open over user's explicit Hide.
            assertFalse(vm.uiState.value.isManualPortExpanded)
            val hiddenDecision = ActivationActionPolicy.evaluate(
                ActivationActionInput(
                    flowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    screenOwner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI,
                    isWifiConnected = true,
                    isDevOptionsEnabled = true,
                    isWirelessDebuggingEnabled = true,
                    hasSavedPairingKey = false,
                    isConnectRecovery = false,
                    resumeConnectDiscoveryAttempt = null,
                    discoveredPairingPort = 0,
                    discoveredConnectPort = 0,
                    rawPairingCode = rawCode,
                    rawManualPairingPort = rawPair,
                    rawManualConnectPort = rawConnect,
                    isManualPortsExpanded = vm.uiState.value.isManualPortExpanded,
                    isAutoDiscoveryExhausted = vm.uiState.value.isAutoDiscoveryExhausted,
                    operationState = coordinator.state.value
                )
            )
            assertFalse("Hidden manual fields must stay hidden in display policy", hiddenDecision.showManualPortsInputs)
            assertFalse("Hidden manual fields with no mDNS port must disable submit", hiddenDecision.primaryActionEnabled)
            vm.startPairingAndPromotion("012345")
            assertEquals("startPairingAndPromotion must never call engine with pairingPort=0", 1, pairCalls.size)

            // 4. Late discovery arriving while manual fields are open must NOT collapse user's active fields.
            vm.setManualPortExpanded(true)
            vm.updateDiscoveredPorts(pairingPort = 39999, connectPort = 0)
            assertTrue(vm.uiState.value.isManualPortExpanded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `review6_connectRecovery_matchesPolicyForLivePortManualPortMissingAndInvalidInput`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val retryCalls = mutableListOf<Int>()
            val coordinator = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator()
            val vm = ProvisioningWizardViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                promoteIfAlreadyPairedAction = { c ->
                    retryCalls.add(c)
                    PromotionResult.Success
                }
            }

            fun evalPolicy(rawConnect: String) = ActivationActionPolicy.evaluate(
                ActivationActionInput(
                    flowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    screenOwner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI,
                    isWifiConnected = true,
                    isDevOptionsEnabled = true,
                    isWirelessDebuggingEnabled = true,
                    hasSavedPairingKey = true,
                    isConnectRecovery = vm.uiState.value.isConnectRecovery,
                    resumeConnectDiscoveryAttempt = vm.uiState.value.resumeConnectDiscoveryAttempt,
                    discoveredPairingPort = vm.uiState.value.discoveredPairingPort,
                    discoveredConnectPort = vm.uiState.value.discoveredConnectPort,
                    rawPairingCode = "",
                    rawManualPairingPort = "",
                    rawManualConnectPort = rawConnect,
                    isManualPortsExpanded = vm.uiState.value.isManualPortExpanded,
                    operationState = coordinator.state.value
                )
            )

            // Case A: Connect recovery with neither manual nor live port -> disabled & 0 engine calls.
            vm.enterConnectRecovery()
            val missingDecision = evalPolicy("")
            assertFalse(missingDecision.primaryActionEnabled)
            assertEquals(ActivationDisabledReason.MISSING_CONNECT_PORT, missingDecision.primaryDisabledReason)
            vm.retryAlreadyPaired()
            assertTrue(retryCalls.isEmpty())

            // Case B: Live connect port 37003 arrives with empty manual field -> enabled & calls auto path (0) once.
            vm.updateDiscoveredPorts(0, 37003)
            val liveDecision = evalPolicy("")
            assertTrue(liveDecision.primaryActionEnabled)
            assertEquals(37003, liveDecision.validation.effectiveConnectPort)
            assertEquals(0, liveDecision.validation.explicitManualConnectPort)
            vm.retryAlreadyPaired()
            assertEquals(listOf(0), retryCalls)

            // Case C: Invalid manual input while live port 37003 exists -> disabled & 0 engine calls (no silent fallback).
            vm.enterConnectRecovery()
            vm.updateDiscoveredPorts(0, 37003)
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = true)
            val invalidDecision = evalPolicy("192.168.1.5:37003")
            assertFalse(invalidDecision.primaryActionEnabled)
            assertEquals(ActivationDisabledReason.INVALID_CONNECT_PORT_IP, invalidDecision.primaryDisabledReason)
            vm.retryAlreadyPaired()
            assertEquals(1, retryCalls.size)

            // Case D: Valid manual connect port 37002 -> enabled & invokes engine once with explicit port 37002 (no code).
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
            vm.updateManualPorts(null, 37002)
            val manualDecision = evalPolicy("37002")
            assertTrue(manualDecision.primaryActionEnabled)
            assertEquals(37002, manualDecision.validation.explicitManualConnectPort)
            vm.retryAlreadyPaired()
            assertEquals(listOf(0, 37002), retryCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `finalReview_c4_collapsedInvalidManualConnectPort_allowsFastPathAndPassesAutoPort`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val retryCalls = mutableListOf<Int>()
            val coordinator = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator()
            val vm = ProvisioningWizardViewModel(Application(), coordinator).apply {
                ioDispatcher = Dispatchers.Unconfined
                coroutineScopeOverride = scope
                hasSavedPairingKeyCheck = { true }
                promoteIfAlreadyPairedAction = { c ->
                    retryCalls.add(c)
                    PromotionResult.Success
                }
            }
            vm.refreshPairingReadiness(Application())
            vm.setManualPortExpanded(true)
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = true)
            vm.updateManualPorts(null, 41234)
            // Collapse manual fields without clearing stale invalid flag or hidden port.
            vm.setManualPortExpanded(false)

            val decision = ActivationActionPolicy.evaluate(
                ActivationActionInput(
                    flowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    screenOwner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI,
                    isWifiConnected = true,
                    isDevOptionsEnabled = true,
                    isWirelessDebuggingEnabled = true,
                    hasSavedPairingKey = true,
                    isConnectRecovery = false,
                    resumeConnectDiscoveryAttempt = null,
                    discoveredPairingPort = 0,
                    discoveredConnectPort = 0,
                    rawPairingCode = "",
                    rawManualPairingPort = "",
                    rawManualConnectPort = "192.168.1.5:41234",
                    isManualPortsExpanded = vm.uiState.value.isManualPortExpanded,
                    operationState = coordinator.state.value
                )
            )
            assertTrue("Policy must enable Fast-Path when invalid manual field is collapsed", decision.fastPathEnabled)
            vm.retryAlreadyPaired()
            assertEquals("Collapsed invalid/hidden port must invoke engine once with auto port 0", listOf(0), retryCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `finalReview_m1_inScreenCancelKeepsOwnedServiceAliveWhileScopeTeardownStopsIt`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var stopCalls = 0
        val coordinator = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator()
        val started = kotlinx.coroutines.CompletableDeferred<Long>()
        val vm = ProvisioningWizardViewModel(Application(), coordinator).apply {
            ioDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = scope
            isPromotionActiveCheck = { false }
            isDeviceOwnerCheck = { false }
            stopOwnedServiceAction = { stopCalls++ }
        }
        // Simulate an in-screen Cancel request transitioning coordinator to CANCELLED with cancellationRequested=true.
        val opJob = scope.launch(Dispatchers.Default) {
            try {
                coordinator.runExclusive(
                    flowMode = com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                    owner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI,
                    kind = com.drmohammed.antiporn.provisioning.engine.ActivationOperationKind.PROMOTE_EXISTING_KEY,
                    outcomeClassifier = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator::classifyPromotionResult
                ) { handle ->
                    handle.transitionStage(com.drmohammed.antiporn.provisioning.engine.ActivationOperationStage.CONNECTING)
                    started.complete(handle.operationId)
                    kotlinx.coroutines.awaitCancellation()
                }
            } catch (_: CancellationException) {
            }
        }
        val opId = started.await()
        coordinator.requestCancellation(expectedOperationId = opId, requesterOwner = com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner.WIZARD_UI)
        opJob.join()

        // In-screen Cancel leaves workScope active with cancellationRequested=true -> must NOT stop the live mDNS service.
        vm.performCancellationCleanup(connectPortSnapshot = 0)
        assertEquals("In-screen cancel must keep mDNS foreground service alive for immediate retry", 0, stopCalls)

        // When workScope itself is cancelled (onCleared teardown), owned service IS stopped.
        scope.cancel()
        vm.performCancellationCleanup(connectPortSnapshot = 0)
        assertEquals("Scope teardown must stop owned service", 1, stopCalls)
    }

    @Test
    fun `finalReview_m13_staleAsyncRecoveryRead_doesNotOverwriteNewerEnterRecoveryOrManualPort`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val readStarted = java.util.concurrent.CountDownLatch(1)
            val allowReadFinish = java.util.concurrent.CountDownLatch(1)
            val vm = ProvisioningWizardViewModel(Application()).apply {
                ioDispatcher = Dispatchers.IO
                coroutineScopeOverride = scope
                isDeviceOwnerCheck = { false }
                isPromotionActiveCheck = { false }
                connectRecoveryStageReader = {
                    readStarted.countDown()
                    allowReadFinish.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    null
                }
            }

            vm.loadConnectRecoveryStateAsync(Application())
            assertTrue(readStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))

            // Newer notification intent enters Connect Recovery and user enters a valid manual port.
            vm.enterConnectRecovery()
            vm.updateManualPorts(null, 42424)
            allowReadFinish.countDown()
            kotlinx.coroutines.delay(100L)

            assertTrue("Stale recovery read must not exit newer Connect Recovery", vm.uiState.value.isConnectRecovery)
            assertEquals("Stale recovery read must not erase newer manual connect port", 42424, vm.uiState.value.manualConnectPort)
        } finally {
            scope.cancel()
        }
    }
}
