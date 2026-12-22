package com.drmohammed.antiporn.waqfa.ui.gate

import android.app.Application
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaGateDhikrViewModelTest {

    private fun createViewModel(scope: CoroutineScope): WaqfaGateViewModel {
        return WaqfaGateViewModel(
            application = Application(),
            sessionManager = null,
            policyRepository = null,
            appTimerRemainingProvider = null,
            retreatStatsStore = null,
            dailyOpenStatsStore = null,
            dhikrStatsStore = null
        ).apply {
            coroutineScopeOverride = scope
            breathingTickMs = 0L
            weeklyRetreatCountOverride = { 3 }
        }
    }

    @Test
    fun `rapid tap with IGNORE_RAPID_TAP does not increment count and shows warning`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 1000L
            val vm = createViewModel(scope)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.init("com.example.app", "Example")

            vm.onDhikrTap() // 1
            nowMs += 100L
            vm.onDhikrTap() // 2 (streak = 1, still counted)
            assertEquals(2, vm.uiState.value.dhikrCurrentCount)
            assertFalse(vm.uiState.value.dhikrLastTapIgnored)

            nowMs += 100L
            vm.onDhikrTap() // 3 (streak = 2 -> ignored!)
            assertEquals(2, vm.uiState.value.dhikrCurrentCount)
            assertTrue(vm.uiState.value.dhikrLastTapIgnored)
            assertTrue(vm.uiState.value.showDhikrSlowDownHint)
            assertEquals(1, vm.uiState.value.dhikrWarningToken)

            // Slow tap recovers
            nowMs += 600L
            vm.onDhikrTap()
            assertEquals(3, vm.uiState.value.dhikrCurrentCount)
            assertFalse(vm.uiState.value.dhikrLastTapIgnored)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rapid tap with RESET_COUNT resets dhikr count to zero and increments reset token`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 1000L
            val vm = createViewModel(scope)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.RESET_COUNT
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.init("com.example.app", "Example")

            vm.onDhikrTap() // 1
            nowMs += 600L
            vm.onDhikrTap() // 2
            nowMs += 100L
            vm.onDhikrTap() // 3 (streak = 1)
            nowMs += 100L
            vm.onDhikrTap() // rapid -> reset!

            assertEquals(0, vm.uiState.value.dhikrCurrentCount)
            assertEquals(1, vm.uiState.value.dhikrResetToken)
            assertTrue(vm.uiState.value.showDhikrSlowDownHint)
            assertEquals(1, vm.uiState.value.dhikrWarningToken)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rapid tap with RETREAT_HOME sets pendingRapidTapRetreat flag`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 1000L
            val vm = createViewModel(scope)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.RETREAT_HOME
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.init("com.example.app", "Example")

            vm.onDhikrTap() // 1
            nowMs += 100L
            vm.onDhikrTap() // 2 (streak = 1)
            nowMs += 100L
            vm.onDhikrTap() // rapid -> retreat!

            assertEquals(2, vm.uiState.value.dhikrCurrentCount)
            assertTrue(vm.uiState.value.pendingRapidTapRetreat)
            assertTrue(vm.uiState.value.showDhikrSlowDownHint)
            assertEquals(1, vm.uiState.value.dhikrWarningToken)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `custom warning message and showGateStatsDuringPause propagate from WaqfaConfig`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrHapticEnabled = false,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY,
                    dhikrRapidTapMessage = "اذكر الله بهدوء",
                    showGateStatsDuringPause = true
                )
            }
            vm.init("com.example.app", "Example")

            val state = vm.uiState.value
            assertFalse(state.dhikrHapticEnabled)
            assertEquals(WaqfaRapidTapAction.WARN_ONLY, state.dhikrRapidTapAction)
            assertEquals("اذكر الله بهدوء", state.dhikrRapidTapMessage)
            assertTrue(state.showGateStatsDuringPause)
        } finally {
            scope.cancel()
        }
    }
}
