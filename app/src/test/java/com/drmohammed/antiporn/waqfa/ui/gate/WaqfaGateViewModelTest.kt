package com.drmohammed.antiporn.waqfa.ui.gate

import android.app.Application
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaGateViewModelTest {

    private fun createViewModel(
        scope: CoroutineScope,
        tickMs: Long = 1L,
        weeklyCount: Int = 3,
        onRecordRetreat: () -> Unit = {}
    ): WaqfaGateViewModel {
        return WaqfaGateViewModel(
            application = Application(),
            sessionManager = null,
            policyRepository = null,
            appTimerRemainingProvider = null,
            retreatStatsStore = null,
            dailyOpenStatsStore = null
        ).apply {
            coroutineScopeOverride = scope
            breathingTickMs = tickMs
            configLoaderOverride = { WaqfaConfig() }
            weeklyRetreatCountOverride = { weeklyCount }
            recordRetreatOverride = {
                onRecordRetreat()
                weeklyCount + 1
            }
        }
    }

    @Test
    fun `breathing countdown completes and unlocks session options`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.init("com.example.app", "Example")

            delay(20L)

            assertTrue(vm.uiState.value.isBreathingComplete)
            assertEquals(0, vm.uiState.value.breathingSecondsRemaining)
            assertEquals(3, vm.uiState.value.weeklyRetreatCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitSession is blocked while breathing phase is active`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 500L)
            vm.init("com.example.app", "Example")

            var submitted = false
            vm.submitSession { submitted = true }

            assertFalse(submitted)
            assertFalse(vm.uiState.value.isSubmitting)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setIntentType reveals session details`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.init("com.example.app", "Example")
            delay(20L)

            assertFalse(vm.uiState.value.isDetailsRevealed)
            vm.setIntentType(WaqfaIntentType.ESCAPISM)

            assertTrue(vm.uiState.value.isDetailsRevealed)
            assertEquals(WaqfaIntentType.ESCAPISM, vm.uiState.value.intentType)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `init preserves state when forceReset is false and resets when forceReset is true`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.init("com.example.app", "Example")
            delay(20L)
            vm.setIntentType(WaqfaIntentType.ESCAPISM)
            vm.setReasonText("Checking messages")

            // Rotation: forceReset = false for same package should preserve state
            vm.init("com.example.app", "Example", forceReset = false)
            assertTrue(vm.uiState.value.isBreathingComplete)
            assertTrue(vm.uiState.value.isDetailsRevealed)
            assertEquals("Checking messages", vm.uiState.value.reasonText)

            // New intent: forceReset = true should reset breathing & details
            vm.breathingTickMs = 500L
            vm.init("com.example.app", "Example", forceReset = true)
            assertFalse(vm.uiState.value.isBreathingComplete)
            assertFalse(vm.uiState.value.isDetailsRevealed)
            assertEquals("", vm.uiState.value.reasonText)
            assertEquals(WaqfaIntentType.PURPOSEFUL, vm.uiState.value.intentType)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `recordRetreatAndFinish prevents double counting on rapid calls`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var recordCalls = 0
            var doneCalls = 0
            val vm = createViewModel(scope, tickMs = 500L) {
                recordCalls++
            }
            vm.init("com.example.app", "Example")

            vm.recordRetreatAndFinish { doneCalls++ }
            vm.recordRetreatAndFinish { doneCalls++ }

            assertEquals(1, recordCalls)
            assertEquals(1, doneCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `revealSessionOptions requires breathing completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 500L)
            vm.init("com.example.app", "Example")

            vm.revealSessionOptions()
            assertFalse(vm.uiState.value.isDetailsRevealed)

            vm.breathingTickMs = 0L
            vm.init("com.example.app", "Example", forceReset = true)
            delay(20L)

            vm.revealSessionOptions()
            assertTrue(vm.uiState.value.isDetailsRevealed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `recordRetreatAndFinish still calls onDone when recording throws`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var doneCalls = 0
            val vm = createViewModel(scope, tickMs = 500L)
            vm.recordRetreatOverride = { throw IllegalStateException("disk error") }
            vm.init("com.example.app", "Example")

            vm.recordRetreatAndFinish { doneCalls++ }

            assertEquals(1, doneCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `init forceReset cancels stale recordRetreatAndFinish callback`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var doneCalls = 0
            val vm = createViewModel(scope, tickMs = 500L)
            vm.recordRetreatOverride = {
                delay(100L)
                1
            }
            vm.init("com.example.one", "One")

            vm.recordRetreatAndFinish { doneCalls++ }
            vm.init("com.example.two", "Two", forceReset = true)
            delay(150L)

            assertEquals(0, doneCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `computeBreathingDurationSeconds scales progressively when enabled`() {
        assertEquals(4, WaqfaGateViewModel.computeBreathingDurationSeconds(1, true))
        assertEquals(7, WaqfaGateViewModel.computeBreathingDurationSeconds(2, true))
        assertEquals(10, WaqfaGateViewModel.computeBreathingDurationSeconds(3, true))
        assertEquals(12, WaqfaGateViewModel.computeBreathingDurationSeconds(4, true))
        assertEquals(15, WaqfaGateViewModel.computeBreathingDurationSeconds(5, true))
        assertEquals(15, WaqfaGateViewModel.computeBreathingDurationSeconds(10, true))
    }

    @Test
    fun `computeBreathingDurationSeconds stays fixed at 4 seconds when disabled`() {
        assertEquals(4, WaqfaGateViewModel.computeBreathingDurationSeconds(1, false))
        assertEquals(4, WaqfaGateViewModel.computeBreathingDurationSeconds(2, false))
        assertEquals(4, WaqfaGateViewModel.computeBreathingDurationSeconds(5, false))
        assertEquals(4, WaqfaGateViewModel.computeBreathingDurationSeconds(10, false))
    }

    @Test
    fun `init exposes dailyOpenCount and applies progressive breathing duration`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 500L)
            vm.configLoaderOverride = { WaqfaConfig(isProgressiveDelayEnabled = true) }
            vm.recordDailyOpenOverride = { 3 }

            vm.init("com.example.app", "Example")

            assertEquals(3, vm.uiState.value.dailyOpenCount)
            assertEquals(10, vm.uiState.value.breathingTotalSeconds)
            assertEquals(10, vm.uiState.value.breathingSecondsRemaining)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `init does not increment dailyOpenCount on rotation when forceReset is false`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var openCalls = 0
            val vm = createViewModel(scope, tickMs = 500L)
            vm.configLoaderOverride = { WaqfaConfig(isProgressiveDelayEnabled = true) }
            vm.recordDailyOpenOverride = {
                openCalls++
                openCalls
            }

            vm.init("com.example.app", "Example", forceReset = false)
            vm.init("com.example.app", "Example", forceReset = false)

            assertEquals(1, openCalls)
            assertEquals(1, vm.uiState.value.dailyOpenCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `init with forceReset false preserves duration, reason, and breathing state on rotation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.init("com.example.app", "Example")

            vm.setIntentType(WaqfaIntentType.ESCAPISM)
            vm.setDurationMinutes(30)
            vm.setReasonText("Need to reply to a message")

            // Simulate Activity recreation on screen rotation
            vm.init("com.example.app", "Example", forceReset = false)

            val state = vm.uiState.value
            assertTrue(state.isBreathingComplete)
            assertEquals(0, state.breathingSecondsRemaining)
            assertTrue(state.isDetailsRevealed)
            assertEquals(WaqfaIntentType.ESCAPISM, state.intentType)
            assertEquals(30, state.selectedDurationMinutes)
            assertFalse(state.isOpenSession)
            assertEquals("Need to reply to a message", state.reasonText)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `recordRetreatAndFinish sets isRetreated state preserved across rotation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var recordCalls = 0
            val vm = createViewModel(scope, tickMs = 0L) {
                recordCalls++
            }
            vm.init("com.example.app", "Example")

            var doneCalls = 0
            vm.recordRetreatAndFinish { doneCalls++ }
            assertTrue(vm.uiState.value.isRetreated)
            assertEquals(1, recordCalls)
            assertEquals(1, doneCalls)

            // Simulate Activity recreation on rotation after retreat
            vm.init("com.example.app", "Example", forceReset = false)
            assertTrue(vm.uiState.value.isRetreated)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `preview mode uses previewConfig and skips stats and app timer`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var openCalls = 0
            var retreatCountCalls = 0
            var retreatRecordCalls = 0
            val previewConfig = WaqfaConfig(
                isReasonRequired = true,
                quickDurationsMinutes = listOf(5, 20),
                allowOpenSession = true,
                allowCustomDuration = false,
                isProgressiveDelayEnabled = true
            )
            val vm = createViewModel(scope, tickMs = 500L) {
                retreatRecordCalls++
            }
            vm.recordDailyOpenOverride = {
                openCalls++
                5
            }
            vm.weeklyRetreatCountOverride = {
                retreatCountCalls++
                9
            }

            vm.init("preview", "Sample App", previewMode = true, previewConfig = previewConfig)

            val state = vm.uiState.value
            assertTrue(state.isPreviewMode)
            assertEquals(listOf(5, 20), state.availableDurations)
            assertTrue(state.isReasonRequired)
            assertTrue(state.allowOpenSession)
            assertFalse(state.allowCustomDuration)
            assertEquals(0, state.dailyOpenCount)
            assertEquals(0, state.weeklyRetreatCount)
            assertEquals(WaqfaGateViewModel.BREATHING_DURATION_SECONDS, state.breathingTotalSeconds)
            assertEquals(0, openCalls)
            assertEquals(0, retreatCountCalls)
            assertEquals(0, retreatRecordCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `preview mode retreat does not record retreat stats`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var retreatRecordCalls = 0
            var doneCalls = 0
            val vm = createViewModel(scope, tickMs = 500L) {
                retreatRecordCalls++
            }
            vm.init("preview", "Sample App", previewMode = true, previewConfig = WaqfaConfig())

            vm.recordRetreatAndFinish { doneCalls++ }

            assertTrue(vm.uiState.value.isRetreated)
            assertEquals(1, doneCalls)
            assertEquals(0, retreatRecordCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `preview mode submitSession succeeds without starting real session and respects breathing guard`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val previewConfig = WaqfaConfig(
                isReasonRequired = true,
                quickDurationsMinutes = listOf(5, 20)
            )
            val vm = createViewModel(scope, tickMs = 500L)
            vm.init("preview", "Sample App", previewMode = true, previewConfig = previewConfig)
            vm.setReasonText("Previewing flow")

            var successCalls = 0
            vm.submitSession { successCalls++ }
            assertEquals(0, successCalls)
            assertFalse(vm.uiState.value.isSessionStarted)

            vm.breathingTickMs = 0L
            vm.init(
                packageName = "preview",
                appName = "Sample App",
                forceReset = true,
                previewMode = true,
                previewConfig = previewConfig
            )
            delay(20L)
            vm.setReasonText("Previewing flow")

            vm.submitSession { successCalls++ }

            assertTrue(vm.uiState.value.isSessionStarted)
            assertEquals(1, successCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transitioning from preview mode to real mode resets preview flag and enables stats`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var openCalls = 0
            var retreatCountCalls = 0
            val vm = createViewModel(scope, tickMs = 0L, weeklyCount = 4)
            vm.recordDailyOpenOverride = {
                openCalls++
                openCalls
            }
            vm.weeklyRetreatCountOverride = {
                retreatCountCalls++
                4
            }

            vm.init("preview", "Sample App", previewMode = true, previewConfig = WaqfaConfig())
            delay(20L)
            vm.recordRetreatAndFinish {}
            assertTrue(vm.uiState.value.isPreviewMode)
            assertTrue(vm.uiState.value.isRetreated)
            assertEquals(0, openCalls)
            assertEquals(0, retreatCountCalls)

            vm.init("com.example.real", "Real App", forceReset = true, previewMode = false)
            delay(20L)

            val state = vm.uiState.value
            assertFalse(state.isPreviewMode)
            assertFalse(state.isRetreated)
            assertFalse(state.isSessionStarted)
            assertEquals(1, openCalls)
            assertEquals(1, retreatCountCalls)
            assertEquals(1, state.dailyOpenCount)
            assertEquals(4, state.weeklyRetreatCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `submitSession is ignored after retreat starts`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.init("preview", "Sample App", previewMode = true, previewConfig = WaqfaConfig())
            delay(20L)

            vm.recordRetreatAndFinish {}
            var successCalls = 0
            vm.submitSession { successCalls++ }

            assertTrue(vm.uiState.value.isRetreated)
            assertFalse(vm.uiState.value.isSessionStarted)
            assertEquals(0, successCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setReasonText clamps input to MAX_REASON_LENGTH`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 500L)
            vm.init("preview", "Sample App", previewMode = true, previewConfig = WaqfaConfig())

            val oversized = "x".repeat(WaqfaGateViewModel.MAX_REASON_LENGTH + 250)
            vm.setReasonText(oversized)

            assertEquals(WaqfaGateViewModel.MAX_REASON_LENGTH, vm.uiState.value.reasonText.length)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `switching from real mode to preview mode clears inFlightOpenPackage on cancellation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            var openCalls = 0
            val vm = createViewModel(scope, tickMs = 0L)
            vm.recordDailyOpenOverride = {
                val callNum = ++openCalls
                if (callNum == 1) {
                    firstStarted.complete(Unit)
                    gate.await()
                }
                callNum
            }

            vm.init("com.example.real", "Real App", forceReset = true, previewMode = false)
            firstStarted.await()

            // Cancel mid-flight by switching to preview mode
            vm.init("preview", "Sample App", forceReset = true, previewMode = true, previewConfig = WaqfaConfig())
            delay(20L)

            // Re-enter real mode for the same package; must NOT skip incrementing daily open count
            vm.init("com.example.real", "Real App", forceReset = true, previewMode = false)
            delay(20L)

            assertEquals(2, openCalls)
            assertEquals(2, vm.uiState.value.dailyOpenCount)
        } finally {
            scope.cancel()
        }
    }
}
