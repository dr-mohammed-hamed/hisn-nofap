package com.drmohammed.antiporn.provisioning.ui

import android.app.Application
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.PromotionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentActivationUpgradeViewModelTest {

    @Test
    fun `updateDiscoveredPorts preserves existing connect port when zero`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.updateDiscoveredPorts(pairingPort = 37123, connectPort = 41234)
            vm.updateDiscoveredPorts(pairingPort = 37999, connectPort = 0)

            assertEquals(37999, vm.uiState.value.pairingPort)
            assertEquals(41234, vm.uiState.value.connectPort)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `updateManualPorts validates port range and effective ports prefer manual when expanded`() {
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

            vm.toggleManualPortsExpanded()
            assertTrue(vm.uiState.value.isManualPortsExpanded)
            assertEquals(38000, vm.uiState.value.effectivePairingPort())
            assertEquals(42000, vm.uiState.value.effectiveConnectPort())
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
            val vm = createViewModel(
                scope = scope,
                pairAction = { _, _, _, code ->
                    capturedCode = code
                    PromotionResult.Success
                },
                postAction = { _, allowDirectEnable ->
                    capturedAllowDirectEnable = allowDirectEnable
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
            assertEquals(SilentUpgradeEvent.Completed, vm.events.first())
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
                retryAction = { _, _ ->
                    PromotionResult.OemPermissionRequired(
                        OemPermissionType.XIAOMI_SECURITY_SETTINGS,
                        "OEM permission required"
                    )
                },
                postAction = { _, _ -> postCalled = true }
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
    fun `retryWithExistingPairing success runs post processor and emits completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var capturedPort = 0
            var postCalled = false
            val vm = createViewModel(
                scope = scope,
                retryAction = { _, port ->
                    capturedPort = port
                    PromotionResult.Success
                },
                postAction = { _, allowDirect ->
                    postCalled = !allowDirect
                }
            )
            vm.updateWifiConnected(true)
            vm.updateDiscoveredPorts(0, 43210)

            vm.retryWithExistingPairing(Application(), allowDirectEnable = false)

            assertEquals(43210, capturedPort)
            assertTrue(postCalled)
            assertTrue(vm.uiState.value.isCompleted)
            assertEquals(SilentUpgradeEvent.Completed, vm.events.first())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `onExternalResult handles success without re-running post processor, OEM, and failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var postCalled = false
            val vm = createViewModel(
                scope = scope,
                postAction = { _, _ -> postCalled = true }
            )

            vm.onExternalResult(success = false, oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, errorMsg = "ignored")
            assertEquals(OemPermissionType.REALME_OPPO_PERMISSION_MONITORING, vm.uiState.value.oemGuidance)
            assertNull(vm.uiState.value.errorMessage)

            vm.onExternalResult(success = false, oemType = null, errorMsg = "Connection failed")
            assertEquals("Connection failed", vm.uiState.value.errorMessage)
            assertEquals(SilentUpgradeEvent.ShowError("Connection failed"), vm.events.first())

            vm.onExternalResult(success = true, oemType = null, errorMsg = null)
            assertFalse(postCalled)
            assertTrue(vm.uiState.value.isCompleted)
            assertNull(vm.uiState.value.oemGuidance)
            assertNull(vm.uiState.value.errorMessage)
            assertEquals(SilentUpgradeEvent.Completed, vm.events.first())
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
            assertEquals(41555, capturedConnectPort)
            assertEquals("123456", capturedCode)
            assertTrue(serviceStopped)
            assertTrue(vm.uiState.value.isCompleted)
        } finally {
            scope.cancel()
        }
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

    private fun createViewModel(
        scope: CoroutineScope,
        pairAction: suspend (android.content.Context, Int, Int, String) -> PromotionResult =
            { _, _, _, _ -> PromotionResult.Success },
        retryAction: suspend (android.content.Context, Int) -> PromotionResult =
            { _, _ -> PromotionResult.Success },
        postAction: (android.content.Context, Boolean) -> Unit = { _, _ -> },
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
}
