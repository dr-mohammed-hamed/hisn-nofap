package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.PromotionFailureReason
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentActivationUpgradeViewModelTest {

    @Test
    fun `updateDiscoveredPorts preserves existing connect port when zero and clears on explicit service loss`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(pairingPort = 37123, connectPort = 41234)
            vm.updateDiscoveredPorts(pairingPort = 37999, connectPort = 0)

            assertEquals(37999, vm.uiState.value.pairingPort)
            assertEquals(41234, vm.uiState.value.connectPort)

            // W04: Explicit connect service loss clears stale connectPort.
            vm.updateDiscoveredPorts(pairingPort = 37999, connectPort = 0, connectServiceLost = true)
            assertEquals(0, vm.uiState.value.connectPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `updateManualPorts validates port range, ignores collapsed manual ports, and prefers manual when expanded`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(pairingPort = 37000, connectPort = 41000)
            vm.updateManualPorts(pairingPort = 70000, connectPort = 42000)

            assertEquals(0, vm.uiState.value.manualPairingPort)
            assertEquals(42000, vm.uiState.value.manualConnectPort)

            vm.updateManualPorts(pairingPort = 38000, connectPort = 42000)
            assertEquals(37000, vm.uiState.value.effectivePairingPort())
            assertEquals(41000, vm.uiState.value.effectiveConnectPort())

            // W04: Collapsed manual ports never resurrect even when discovered ports are 0.
            vm.updateDiscoveredPorts(pairingPort = 0, connectPort = 0, connectServiceLost = true)
            assertEquals(0, vm.uiState.value.effectivePairingPort())
            assertEquals(0, vm.uiState.value.effectiveConnectPort())
            assertFalse(vm.uiState.value.isEffectivePairingPortManual())
            assertFalse(vm.uiState.value.isEffectiveConnectPortManual())

            vm.toggleManualPortsExpanded()
            assertTrue(vm.uiState.value.isManualPortsExpanded)
            assertEquals(38000, vm.uiState.value.effectivePairingPort())
            assertEquals(42000, vm.uiState.value.effectiveConnectPort())
            assertTrue(vm.uiState.value.isEffectivePairingPortManual())
            assertTrue(vm.uiState.value.isEffectiveConnectPortManual())

            // W03/W04: During connect recovery, manual connect port stays active even if collapsed.
            vm.enterConnectRecovery()
            vm.toggleManualPortsExpanded()
            assertFalse(vm.uiState.value.isManualPortsExpanded)
            assertTrue(vm.uiState.value.isConnectRecovery)
            assertEquals(42000, vm.uiState.value.effectiveConnectPort())
            assertTrue(vm.uiState.value.isEffectiveConnectPortManual())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitPairingCode validates wifi, code, and port before invoking promoter`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var promoterCalled = false
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _, _ ->
                    promoterCalled = true
                    PromotionResult.Success
                }
            )

            // Wi-Fi off
            vm.submitPairingCode(Application(), "123456", allowDirectEnable = false)
            assertFalse(promoterCalled)
            assertNotNull(vm.uiState.value.errorMessage)

            // Wi-Fi on, invalid code
            vm.clearError()
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(37123, 41234)
            vm.submitPairingCode(Application(), "123", allowDirectEnable = false)
            assertFalse(promoterCalled)
            assertNotNull(vm.uiState.value.errorMessage)

            // Missing port
            vm.clearError()
            vm.updateDiscoveredPorts(0, 41234)
            vm.submitPairingCode(Application(), "123456", allowDirectEnable = false)
            assertFalse(promoterCalled)
            assertNotNull(vm.uiState.value.errorMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitPairingCode success runs post processor and emits completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedAllowDirectEnable: Boolean? = null
            var capturedCode: String? = null
            val expectedPost = defaultPostResult()
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _, code ->
                    capturedCode = code
                    PromotionResult.Success
                },
                postAction = { _, allowDirectEnable ->
                    capturedAllowDirectEnable = allowDirectEnable
                    expectedPost
                }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(37123, 41234)

            vm.submitPairingCode(Application(), " 654321 ", allowDirectEnable = true)

            assertEquals("654321", capturedCode)
            assertEquals(true, capturedAllowDirectEnable)
            assertTrue(vm.uiState.value.isCompleted)
            assertFalse(vm.uiState.value.isPromoting)
            assertNull(vm.uiState.value.errorMessage)
            assertEquals(
                SilentUpgradeEvent.Completed(expectedPost, ranPostProcessorLocally = true),
                vm.events.first()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryWithExistingPairing sets oemGuidance when OEM toggle blocks activation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var postCalled = false
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, _, _ ->
                    PromotionResult.OemPermissionRequired(
                        OemPermissionType.XIAOMI_SECURITY_SETTINGS,
                        "OEM permission required"
                    )
                },
                postAction = { _, _ ->
                    postCalled = true
                    defaultPostResult()
                }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(0, 41234)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertFalse(postCalled)
            assertFalse(vm.uiState.value.isCompleted)
            assertEquals(OemPermissionType.XIAOMI_SECURITY_SETTINGS, vm.uiState.value.oemGuidance)
            assertNull(vm.uiState.value.errorMessage)

            vm.clearOemGuidance()
            assertNull(vm.uiState.value.oemGuidance)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryWithExistingPairing passes resumeAttempt and enters connect recovery on timeout`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedPort = 0
            var capturedResumeAttempt: Int? = null
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, port, resumeAttempt ->
                    capturedPort = port
                    capturedResumeAttempt = resumeAttempt
                    PromotionResult.Failure("connect timeout", reason = PromotionFailureReason.CONNECT_PORT_TIMEOUT)
                }
            )
            vm.updateWifiConnected(true)
            vm.offerConnectDiscoveryResume(2)
            assertTrue(vm.uiState.value.isConnectRecovery)
            assertTrue(vm.uiState.value.isManualPortsExpanded)
            vm.updateManualPorts(pairingPort = 0, connectPort = 43210)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertEquals(43210, capturedPort)
            assertEquals(2, capturedResumeAttempt)
            assertTrue(vm.uiState.value.isConnectRecovery)
            assertNull(vm.uiState.value.resumeConnectDiscoveryAttempt)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryWithExistingPairing success runs post processor and emits completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedPort = 0
            var postCalled = false
            val expectedPost = defaultPostResult()
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, port, _ ->
                    capturedPort = port
                    PromotionResult.Success
                },
                postAction = { _, allowDirect ->
                    postCalled = !allowDirect
                    expectedPost
                }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(0, 43210)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertEquals("Discovered connect port must not override live mDNS/loopback discovery", 0, capturedPort)
            assertTrue(postCalled)
            assertTrue(vm.uiState.value.isCompleted)
            assertEquals(
                SilentUpgradeEvent.Completed(expectedPost, ranPostProcessorLocally = true),
                vm.events.first()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `onExternalResult handles success without re-running post processor, OEM, connectRecovery, and failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var postCalled = false
            val externalPost = defaultPostResult(shouldPromptDevOpts = true)
            val vm = createViewModel(
                scope = scope,
                postAction = { _, _ ->
                    postCalled = true
                    defaultPostResult()
                }
            )

            vm.onExternalResult(success = false, oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, errorMsg = "ignored")
            assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, vm.uiState.value.oemGuidance)
            assertNull(vm.uiState.value.errorMessage)

            vm.onExternalResult(success = false, oemType = null, errorMsg = "Port timed out", connectRecovery = true)
            assertTrue(vm.uiState.value.isConnectRecovery)
            assertTrue(vm.uiState.value.isManualPortsExpanded)
            assertEquals("Port timed out", vm.uiState.value.errorMessage)
            assertEquals(SilentUpgradeEvent.ShowError("Port timed out"), vm.events.first())

            vm.onExternalResult(success = true, oemType = null, errorMsg = null, externalPostResult = externalPost)
            assertFalse(postCalled)
            assertTrue(vm.uiState.value.isCompleted)
            assertFalse(vm.uiState.value.isConnectRecovery)
            assertNull(vm.uiState.value.oemGuidance)
            assertNull(vm.uiState.value.errorMessage)
            assertEquals(
                SilentUpgradeEvent.Completed(externalPost, ranPostProcessorLocally = false),
                vm.events.first()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitPairingCode sanitizes Arabic-Indic digits and preserves discovered connect port when manual connect port is blank`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedPairingPort = 0
            var capturedConnectPort = 0
            var capturedCode: String? = null
            var serviceStopped = false
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, pairingPort, connectPort, code ->
                    capturedPairingPort = pairingPort
                    capturedConnectPort = connectPort
                    capturedCode = code
                    PromotionResult.Success
                },
                stopServiceAction = { serviceStopped = true }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(pairingPort = 37000, connectPort = 41555)
            vm.toggleManualPortsExpanded()
            vm.updateManualPorts(pairingPort = 38111, connectPort = 0)

            assertTrue(vm.uiState.value.canSubmitPairingCode("١٢٣٤٥٦"))
            vm.submitPairingCode(Application(), "١٢٣٤٥٦", allowDirectEnable = false)

            assertEquals(38111, capturedPairingPort)
            assertEquals("Discovered connect port must not be passed as explicitPort", 0, capturedConnectPort)
            assertEquals("123456", capturedCode)
            assertTrue(serviceStopped)
            assertTrue(vm.uiState.value.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitPairingCode cancels hung pairing attempt when scope is cancelled`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var postCalled = false
        val vm = createViewModel(
            scope = scope,
            pairAction = { _, _, _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
            postAction = { _, _ ->
                postCalled = true
                defaultPostResult()
            }
        )
        vm.updateWifiConnected(true)
        vm.updateDiscoveredPorts(37123, 41234)

        val job = launch {
            vm.submitPairingCode(Application(), "123456", allowDirectEnable = false)
        }
        started.await()
        scope.cancel()
        cancelled.await()
        job.join()
        assertFalse("Post processor must not run after cancelled pairing", postCalled)
    }

    @Test
    fun `submitPairingCode masks raw unexpected exception message`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _, _ -> throw IllegalStateException("internal-socket-secret-detail") }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(37123, 41234)

            vm.submitPairingCode(Application(), "123456", allowDirectEnable = false)

            val err = vm.uiState.value.errorMessage
            assertNotNull(err)
            assertFalse(err!!.contains("internal-socket-secret-detail"))
            assertFalse(vm.uiState.value.isPromoting)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `offerConnectDiscoveryResume enables fast path retry even without known connect port and passes 0 explicit port`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedConnectPort = -1
            var capturedResumeAttempt: Int? = -1
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, connectPort, resumeAttempt ->
                    capturedConnectPort = connectPort
                    capturedResumeAttempt = resumeAttempt
                    PromotionResult.Success
                }
            )
            vm.updateWifiConnected(true)
            vm.offerConnectDiscoveryResume(1)

            assertTrue("Resume attempt must enable fast-path button even when connectPort == 0", vm.uiState.value.canFastPathRetry())
            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertEquals(0, capturedConnectPort)
            assertEquals(1, capturedResumeAttempt)
            assertTrue(vm.uiState.value.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `NOT_PAIRED failure exits connect recovery so pairing inputs reappear`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, _, _ ->
                    PromotionResult.Failure("Not paired", reason = PromotionFailureReason.NOT_PAIRED)
                }
            )
            vm.updateWifiConnected(true)
            vm.enterConnectRecovery()
            vm.updateManualPorts(pairingPort = 0, connectPort = 41234)
            assertTrue(vm.uiState.value.isConnectRecovery)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertFalse("NOT_PAIRED must exit connect recovery mode", vm.uiState.value.isConnectRecovery)
            assertEquals(null, vm.uiState.value.resumeConnectDiscoveryAttempt)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `onExternalResult non-recovery failure exits connect recovery`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope = scope)
            vm.enterConnectRecovery()
            assertTrue(vm.uiState.value.isConnectRecovery)

            vm.onExternalResult(success = false, oemType = null, errorMsg = "Session expired", connectRecovery = false)

            assertFalse(vm.uiState.value.isConnectRecovery)
            assertEquals("Session expired", vm.uiState.value.errorMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `canFastPathRetry returns true when wireless debugging is enabled even if connect port is zero`() {
        val state = SilentUpgradeUiState(
            isWifiConnected = true,
            hasSavedPairingKey = true,
            isWirelessDebuggingEnabled = true,
            connectPort = 0,
            isConnectRecovery = false,
            resumeConnectDiscoveryAttempt = null
        )
        assertTrue(state.canFastPathRetry())
    }

    @Test
    fun `canFastPathRetry returns false when wireless debugging is off, connect port is zero, and not in recovery`() {
        val state = SilentUpgradeUiState(
            isWifiConnected = true,
            hasSavedPairingKey = true,
            isWirelessDebuggingEnabled = false,
            connectPort = 0,
            isConnectRecovery = false,
            resumeConnectDiscoveryAttempt = null
        )
        assertFalse(state.canFastPathRetry())
    }

    @Test
    fun `retryWithExistingPairing rechecks saved pairing key in finally and hides fast path when NOT_PAIRED purged it`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = true
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, _, _ ->
                    hasKey = false
                    PromotionResult.Failure("Not paired", reason = PromotionFailureReason.NOT_PAIRED)
                },
                hasKeyCheck = { hasKey }
            ).apply {
                oemPreFlightInspector = {
                    com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection(
                        com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus.NOT_APPLICABLE,
                        null
                    )
                }
            }
            vm.updateWifiConnected(true)
            vm.refreshEnvironmentState(Application())
            vm.updateDiscoveredPorts(pairingPort = 0, connectPort = 41234)
            assertTrue(vm.uiState.value.hasSavedPairingKey)
            assertTrue(vm.uiState.value.canFastPathRetry())

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.canFastPathRetry())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `canFastPathRetry requires valid connect port in connect recovery mode`() {
        val noPort = SilentUpgradeUiState(
            isWifiConnected = true,
            hasSavedPairingKey = false,
            isWirelessDebuggingEnabled = false,
            connectPort = 0,
            manualConnectPort = 0,
            isConnectRecovery = true,
            resumeConnectDiscoveryAttempt = null
        )
        assertFalse(noPort.canFastPathRetry())
        assertTrue(noPort.copy(manualConnectPort = 41234).canFastPathRetry())
    }

    @Test
    fun `retryWithExistingPairing rechecks saved pairing key in finally even when action throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var hasKey = true
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, _, _ ->
                    hasKey = false
                    throw IllegalStateException("Boom after key purge")
                },
                hasKeyCheck = { hasKey }
            ).apply {
                oemPreFlightInspector = {
                    com.drmohammed.antiporn.provisioning.engine.OemPreFlightInspection(
                        com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus.NOT_APPLICABLE,
                        null
                    )
                }
            }
            vm.updateWifiConnected(true)
            vm.refreshEnvironmentState(Application())
            vm.updateDiscoveredPorts(pairingPort = 0, connectPort = 41234)
            assertTrue(vm.uiState.value.hasSavedPairingKey)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertFalse(vm.uiState.value.hasSavedPairingKey)
            assertFalse(vm.uiState.value.canFastPathRetry())
        } finally {
            scope.cancel()
        }
    }

    private fun defaultPostResult(shouldPromptDevOpts: Boolean = false) = SilentUpgradePostResult(
        activationOutcome = AccessibilityActivationOutcome.ENABLED_SILENTLY,
        wirelessAdbDisabled = true,
        freezeLedgerPending = false,
        shouldPromptDisableDevOptions = shouldPromptDevOpts
    )

    private fun createViewModel(
        scope: CoroutineScope,
        pairAction: suspend (android.content.Context, Int, Int, String) -> PromotionResult =
            { _, _, _, _ -> PromotionResult.Success },
        retryAction: suspend (android.content.Context, Int, Int?) -> PromotionResult =
            { _, _, _ -> PromotionResult.Success },
        postAction: (android.content.Context, Boolean) -> SilentUpgradePostResult =
            { _, _ -> defaultPostResult() },
        stopServiceAction: (android.content.Context) -> Unit = { },
        isActiveCheck: () -> Boolean = { false },
        hasKeyCheck: (android.content.Context) -> Boolean = { true }
    ): SilentActivationUpgradeViewModel {
        return SilentActivationUpgradeViewModel(Application()).apply {
            ioDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = scope
            pairAndUpgradeAction = pairAction
            upgradeIfAlreadyPairedAction = retryAction
            postUpgradeAction = postAction
            stopPairingServiceAction = stopServiceAction
            isPromotionActiveCheck = isActiveCheck
            hasSavedPairingKeyCheck = hasKeyCheck
        }
    }

    @Test
    fun `u03_u04_u05_silentUpgrade rejects invalid manual ports, matching ports, and preserves leading zeros`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var submittedCode: String? = null
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _, code ->
                    submittedCode = code
                    PromotionResult.Success
                }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(37123, 41234)
            vm.setManualPortsExpanded(true)
            vm.updateManualPortValidation(pairingInvalid = true, connectInvalid = false)
            assertEquals("Invalid manual pairing port must not fall back to mDNS", 0, vm.uiState.value.effectivePairingPort())
            assertFalse(vm.uiState.value.canSubmitPairingCode("٠٠١٢٣٤"))

            // Matching manual connect port with discovered pairing port blocks submit
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
            vm.updateManualPorts(pairingPort = 0, connectPort = 37123)
            assertTrue(vm.uiState.value.hasMatchingManualPorts())
            assertFalse(vm.uiState.value.canSubmitPairingCode("٠٠١٢٣٤"))
            vm.submitPairingCode(Application(), "٠٠١٢٣٤", allowDirectEnable = false)
            assertNull(submittedCode)

            // Valid distinct ports + >6 digit code rejected without silent truncation
            vm.updateManualPorts(pairingPort = 0, connectPort = 41234)
            assertFalse(vm.uiState.value.canSubmitPairingCode("1234567"))
            assertTrue(vm.uiState.value.canSubmitPairingCode("٠٠١٢٣٤"))
            vm.submitPairingCode(Application(), "٠٠١٢٣٤", allowDirectEnable = false)
            assertEquals("001234", submittedCode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `review6_silentUpgrade_denialAutoExpandsRespectsUserHideAndMatchesConnectRecoveryPolicy`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val retryCalls = mutableListOf<Int>()
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, port, _ ->
                    retryCalls.add(port)
                    PromotionResult.Success
                }
            )
            vm.updateWifiConnected(true)

            // Denial triggers real one-time expansion; explicit Hide is respected afterwards.
            vm.onDiscoveryTerminallyStopped()
            assertTrue(vm.uiState.value.isManualPortsExpanded)
            vm.toggleManualPortsExpanded()
            assertFalse(vm.uiState.value.isManualPortsExpanded)
            vm.onDiscoveryTerminallyStopped()
            assertFalse("Explicit user Hide must not be overridden on subsequent denial emissions", vm.uiState.value.isManualPortsExpanded)

            // Connect recovery without any port refuses retry; live port allows auto path (0); manual port sends explicit port.
            vm.enterConnectRecovery()
            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertTrue("Missing connect port in recovery must not invoke engine", retryCalls.isEmpty())

            vm.updateDiscoveredPorts(0, 37003)
            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertEquals(listOf(0), retryCalls)

            vm.enterConnectRecovery()
            vm.updateManualPorts(0, 37002)
            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertEquals(listOf(0, 37002), retryCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `finalReview_c4_m13_collapsedInvalidManualPortAndStaleRecoveryRead_matchPolicy`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val retryCalls = mutableListOf<Int>()
            val retryCompleted = java.util.concurrent.CountDownLatch(1)
            val readStarted = java.util.concurrent.CountDownLatch(1)
            val allowReadFinish = java.util.concurrent.CountDownLatch(1)
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, port, _ ->
                    retryCalls.add(port)
                    retryCompleted.countDown()
                    PromotionResult.Success
                }
            ).apply {
                ioDispatcher = Dispatchers.Unconfined
                isPromotionActiveCheck = { false }
                hasSavedPairingKeyCheck = { true }
                connectRecoveryStageReader = {
                    readStarted.countDown()
                    allowReadFinish.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    null
                }
            }
            vm.updateWifiConnected(true)
            vm.refreshEnvironmentState(Application())
            vm.updateDiscoveredPorts(0, 44444)
            vm.setManualPortsExpanded(true)
            vm.updateManualPortValidation(pairingInvalid = false, connectInvalid = true)
            vm.updateManualPorts(0, 41234)
            vm.setManualPortsExpanded(false)

            // Collapsed invalid manual connect port must neither block Fast-Path nor send hidden port.
            assertTrue(vm.uiState.value.canFastPathRetry())
            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)
            assertTrue(
                "Collapsed invalid manual port must allow Fast-Path retry to invoke engine",
                retryCompleted.await(2, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(listOf(0), retryCalls)

            // Wait for retryWithExistingPairing's finally block to clear isPromoting before part 2.
            val deadlineMs = System.currentTimeMillis() + 2_000L
            while (vm.uiState.value.isPromoting && System.currentTimeMillis() < deadlineMs) {
                kotlinx.coroutines.delay(5L)
            }
            assertFalse(vm.uiState.value.isPromoting)

            // Stale async recovery read returning null must not overwrite newer enterConnectRecovery or manual port.
            vm.ioDispatcher = Dispatchers.IO
            vm.loadConnectRecoveryStateAsync(Application())
            assertTrue(readStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            vm.enterConnectRecovery()
            vm.updateManualPorts(0, 43333)
            allowReadFinish.countDown()
            kotlinx.coroutines.delay(100L)
            assertTrue("Stale recovery read must not exit Connect Recovery", vm.uiState.value.isConnectRecovery)
            assertEquals("Stale recovery read must not erase manual connect port", 43333, vm.uiState.value.manualConnectPort)
        } finally {
            scope.cancel()
        }
    }
}
