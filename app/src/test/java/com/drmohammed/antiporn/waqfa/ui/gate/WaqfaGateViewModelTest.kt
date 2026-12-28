package com.drmohammed.antiporn.waqfa.ui.gate

import android.app.Application
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStats
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
            dailyOpenStatsStore = null,
            dhikrStatsStore = null
        ).apply {
            coroutineScopeOverride = scope
            breathingTickMs = tickMs
            configLoaderOverride = { WaqfaConfig(pauseMode = WaqfaPauseMode.TIMED_BREATHING) }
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
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.TIMED_BREATHING,
                    isProgressiveDelayEnabled = true
                )
            }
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
                pauseMode = WaqfaPauseMode.TIMED_BREATHING,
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

    @Test
    fun `dhikr mode initializes phrase and target and skips timed breathing countdown`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var openCalls = 0
            val vm = createViewModel(scope, tickMs = 0L)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 15,
                    dhikrOptionId = WaqfaDhikrOption.ALHAMDULILLAH.id
                )
            }
            vm.recordDailyOpenOverride = {
                openCalls++
                2
            }
            vm.dhikrPhraseResolver = { option -> "LOC:${option.id}" }

            vm.init("com.example.app", "Example")
            delay(30L)

            val state = vm.uiState.value
            assertEquals(WaqfaPauseMode.DHIKR_COUNTER, state.pauseMode)
            assertEquals("LOC:alhamdulillah", state.dhikrPhrase)
            assertEquals(0, state.dhikrCurrentCount)
            assertEquals(15, state.dhikrTargetCount)
            assertTrue(state.isBreathingReady)
            assertFalse(state.isBreathingComplete)
            assertEquals(1, openCalls)
            assertEquals(2, state.dailyOpenCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `dhikr random mode picks one phrase per gate opening and keeps it fixed across taps`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nextIndex = 2 // LA_ILAHA_ILLALLAH
            var nowMs = 1000L
            val vm = createViewModel(scope, tickMs = 0L)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.RANDOM.id
                )
            }
            vm.dhikrRandomIndexProvider = { nextIndex++ }
            vm.dhikrPhraseResolver = { it.id }
            vm.elapsedRealtimeProvider = { nowMs }

            vm.init("com.example.app", "Example")
            val initialPhrase = vm.uiState.value.dhikrPhrase
            assertEquals(WaqfaDhikrOption.LA_ILAHA_ILLALLAH.id, initialPhrase)

            repeat(5) {
                nowMs += 600L
                vm.onDhikrTap()
                assertEquals(initialPhrase, vm.uiState.value.dhikrPhrase)
            }

            // Re-opening gate picks next phrase
            vm.init("com.example.app", "Example", forceReset = true)
            assertEquals(WaqfaDhikrOption.ALLAHU_AKBAR.id, vm.uiState.value.dhikrPhrase)
            assertEquals(0, vm.uiState.value.dhikrCurrentCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `dhikr custom phrase trims whitespace and falls back to subhanallah when blank`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, tickMs = 0L)
            vm.dhikrPhraseResolver = { it.defaultPhrase }
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.CUSTOM.id,
                    dhikrCustomPhrase = "   أستغفر الله العظيم   "
                )
            }

            vm.init("com.example.app", "Example")
            assertEquals("أستغفر الله العظيم", vm.uiState.value.dhikrPhrase)

            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.CUSTOM.id,
                    dhikrCustomPhrase = "    "
                )
            }
            vm.init("com.example.app", "Example", forceReset = true)
            assertEquals(WaqfaDhikrOption.SUBHANALLAH.defaultPhrase, vm.uiState.value.dhikrPhrase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `onDhikrTap increments count completes gate at target and ignores extra taps`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            val recordedDeltas = mutableListOf<Int>()
            val vm = createViewModel(scope, tickMs = 0L)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                recordedDeltas += delta
                WaqfaDhikrStats(todayCount = delta, totalCount = delta)
            }

            vm.init("com.example.app", "Example")
            repeat(9) {
                nowMs += 600L
                vm.onDhikrTap()
                assertFalse(vm.uiState.value.isBreathingComplete)
            }
            assertEquals(9, vm.uiState.value.dhikrCurrentCount)
            assertTrue(recordedDeltas.isEmpty())

            nowMs += 600L
            vm.onDhikrTap()
            assertEquals(10, vm.uiState.value.dhikrCurrentCount)
            assertTrue(vm.uiState.value.isBreathingComplete)
            assertEquals(listOf(10), recordedDeltas)

            // Extra taps after completion are ignored
            nowMs += 600L
            vm.onDhikrTap()
            assertEquals(10, vm.uiState.value.dhikrCurrentCount)
            assertEquals(listOf(10), recordedDeltas)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rapid dhikr tapping shows gentle warning still counts and auto hides`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 1000L
            val vm = createViewModel(scope, tickMs = 0L)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.dhikrSlowDownHideDelayMs = 40L

            vm.init("com.example.app", "Example")

            // First tap establishes baseline
            vm.onDhikrTap()
            assertFalse(vm.uiState.value.showDhikrSlowDownHint)
            assertEquals(0, vm.uiState.value.dhikrWarningToken)

            // Second rapid tap (streak = 1)
            nowMs += 100L
            vm.onDhikrTap()
            assertFalse(vm.uiState.value.showDhikrSlowDownHint)

            // Third rapid tap (streak = 2 -> triggers warning, STILL increments count!)
            nowMs += 100L
            vm.onDhikrTap()
            assertEquals(3, vm.uiState.value.dhikrCurrentCount)
            assertTrue(vm.uiState.value.showDhikrSlowDownHint)
            assertEquals(1, vm.uiState.value.dhikrWarningToken)

            // Auto-hides after delay
            delay(80L)
            assertFalse(vm.uiState.value.showDhikrSlowDownHint)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `preview mode dhikr never writes stats on completion or retreat`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            var dhikrWrites = 0
            var retreatWrites = 0
            val previewConfig = WaqfaConfig(
                pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                dhikrTargetCount = 10,
                dhikrOptionId = WaqfaDhikrOption.SALAWAT.id,
                dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
            )
            val vm = createViewModel(scope, tickMs = 0L) {
                retreatWrites++
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                dhikrWrites += delta
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("preview", "Sample App", previewMode = true, previewConfig = previewConfig)
            repeat(10) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            assertTrue(vm.uiState.value.isBreathingComplete)
            assertEquals(0, dhikrWrites)

            vm.recordRetreatAndFinish {}
            assertEquals(0, dhikrWrites)
            assertEquals(0, retreatWrites)

            // Also verify partial preview retreat never writes
            vm.init("preview", "Sample App", forceReset = true, previewMode = true, previewConfig = previewConfig)
            repeat(4) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            vm.recordRetreatAndFinish {}
            assertEquals(0, dhikrWrites)
            assertEquals(0, retreatWrites)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `real mode dhikr completion followed by retreat does not double count`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            val recordedDeltas = mutableListOf<Int>()
            var retreatCalls = 0
            val vm = createViewModel(scope, tickMs = 0L) {
                retreatCalls++
            }
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                recordedDeltas += delta
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("com.example.app", "Example")
            repeat(10) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            assertEquals(listOf(10), recordedDeltas)

            var done = false
            vm.recordRetreatAndFinish { done = true }
            assertTrue(done)
            assertEquals(1, retreatCalls)
            assertEquals(listOf(10), recordedDeltas)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `real mode partial dhikr flushes exact partial count on retreat`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            val recordedDeltas = mutableListOf<Int>()
            var retreatCalls = 0
            val vm = createViewModel(scope, tickMs = 0L) {
                retreatCalls++
            }
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 33,
                    dhikrOptionId = WaqfaDhikrOption.ALLAHU_AKBAR.id
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                recordedDeltas += delta
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("com.example.app", "Example")
            repeat(12) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            assertTrue(recordedDeltas.isEmpty())

            var done = false
            vm.recordRetreatAndFinish { done = true }
            assertTrue(done)
            assertEquals(1, retreatCalls)
            assertEquals(listOf(12), recordedDeltas)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `forceReset init flushes partial dhikr count from previous session`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            val recordedDeltas = mutableListOf<Int>()
            val vm = createViewModel(scope, tickMs = 0L)
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 33,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                recordedDeltas += delta
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("com.example.one", "One")
            repeat(7) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            assertTrue(recordedDeltas.isEmpty())

            vm.init("com.example.two", "Two", forceReset = true)
            assertEquals(listOf(7), recordedDeltas)
            assertEquals(0, vm.uiState.value.dhikrCurrentCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed dhikr flush rolls back so retreat retries pending delta`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            var shouldFail = true
            val persisted = mutableListOf<Int>()
            var retreatCalls = 0
            val vm = createViewModel(scope, tickMs = 0L) {
                retreatCalls++
            }
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 10,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                if (shouldFail) throw RuntimeException("disk error")
                persisted += delta
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("com.example.app", "Example")
            repeat(10) {
                nowMs += 500L
                vm.onDhikrTap()
            }
            assertTrue(persisted.isEmpty())

            shouldFail = false
            var done = false
            vm.recordRetreatAndFinish { done = true }
            assertTrue(done)
            assertEquals(1, retreatCalls)
            assertEquals(listOf(10), persisted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `slow dhikr flush on retreat does not starve recordRetreat`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var nowMs = 0L
            var retreatCalls = 0
            val vm = createViewModel(scope, tickMs = 0L) {
                retreatCalls++
            }
            vm.configLoaderOverride = {
                WaqfaConfig(
                    pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrTargetCount = 33,
                    dhikrOptionId = WaqfaDhikrOption.SUBHANALLAH.id
                )
            }
            vm.elapsedRealtimeProvider = { nowMs }
            vm.addDhikrCountOverride = { delta ->
                delay(400L)
                WaqfaDhikrStats(delta, delta)
            }

            vm.init("com.example.app", "Example")
            repeat(5) {
                nowMs += 500L
                vm.onDhikrTap()
            }

            var done = false
            vm.recordRetreatAndFinish { done = true }
            withTimeoutOrNull(2_000L) {
                while (!done) delay(10L)
            }
            assertTrue(done)
            assertEquals(1, retreatCalls)
        } finally {
            scope.cancel()
        }
    }
}
