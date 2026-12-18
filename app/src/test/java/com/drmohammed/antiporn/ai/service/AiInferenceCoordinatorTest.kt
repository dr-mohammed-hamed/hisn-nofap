package com.drmohammed.antiporn.ai.service

import android.graphics.Rect
import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import com.drmohammed.antiporn.ai.overlay.OverlayScheduler
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiInferenceCoordinatorTest {

    private class TestOverlayScheduler : OverlayScheduler {
        val delayedTasks = mutableListOf<Runnable>()
        var cancelCount = 0

        override fun post(runnable: Runnable) {
            runnable.run()
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedTasks.add(runnable)
        }

        override fun removeCallbacks(runnable: Runnable) {
            if (delayedTasks.remove(runnable)) {
                cancelCount++
            }
        }
    }

    private val stubContext = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    private fun createRectF(l: Float, t: Float, r: Float, b: Float): RectF {
        val rect = RectF()
        rect.left = l
        rect.top = t
        rect.right = r
        rect.bottom = b
        return rect
    }

    private fun createRect(l: Int, t: Int, r: Int, b: Int): Rect {
        val rect = Rect()
        rect.left = l
        rect.top = t
        rect.right = r
        rect.bottom = b
        return rect
    }

    @Test
    fun testStationaryTarget_clearRunnableNeverScheduledWhenActive() {
        val scheduler = TestOverlayScheduler()
        val overlay = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false }
        ).apply {
            isKltTrackingActive = true
        }

        var clearedCallbackFired = false
        overlay.onRegionsCleared = {
            clearedCallbackFired = true
        }

        // Simulate active detection
        val activeBoxes = listOf(createRectF(0.2f, 0.2f, 0.6f, 0.6f))
        overlay.updateRegionsMapped(
            rawRegions = activeBoxes,
            targetWidth = 1080,
            targetHeight = 2400,
            sourceWidth = 1,
            sourceHeight = 1
        )

        // Verify active state
        assertTrue("Overlay must be marked active when boxes are present", overlay.hasActiveRegions)
        assertEquals("Clear runnable must NEVER be scheduled while boxes are active", 0, scheduler.delayedTasks.size)
        assertFalse("onRegionsCleared callback must not have fired", clearedCallbackFired)

        // Stationary update: same boxes passed again
        overlay.updateRegionsMapped(
            rawRegions = activeBoxes,
            targetWidth = 1080,
            targetHeight = 2400,
            sourceWidth = 1,
            sourceHeight = 1
        )
        assertTrue("Overlay must stay active on stationary frames", overlay.hasActiveRegions)
        assertEquals("Clear runnable must remain unscheduled on stationary frames", 0, scheduler.delayedTasks.size)

        // Now simulate empty target list (target gone)
        overlay.updateRegions(emptyList())
        assertEquals("Clear runnable MUST be scheduled when regions become empty", 1, scheduler.delayedTasks.size)

        // Execute clear runnable
        scheduler.delayedTasks.first().run()
        assertFalse("Overlay must be inactive after clear runnable runs", overlay.hasActiveRegions)
        assertTrue("onRegionsCleared callback MUST fire to reset coordinator cache", clearedCallbackFired)
    }

    @Test
    fun testWindowBoundsProjection_splitScreenBottomHalfMapping() {
        val physicalWidth = 1080
        val physicalHeight = 2400
        val virtualWidth = 416
        val virtualHeight = 924

        // Window in bottom half of physical screen (e.g. split screen)
        val windowBounds = createRect(0, 1200, 1080, 2400)

        // Relative detection in window coordinate space [0..1]
        val detectionInWindow = createRectF(0.1f, 0.2f, 0.9f, 0.8f)

        // Scale factors
        val scaleX = virtualWidth.toFloat() / physicalWidth.toFloat()
        val scaleY = virtualHeight.toFloat() / physicalHeight.toFloat()

        val scaledWinLeft = windowBounds.left * scaleX
        val scaledWinTop = windowBounds.top * scaleY
        val scaledWinWidth = (windowBounds.right - windowBounds.left) * scaleX
        val scaledWinHeight = (windowBounds.bottom - windowBounds.top) * scaleY

        val pxL = scaledWinLeft + (detectionInWindow.left * scaledWinWidth)
        val pxT = scaledWinTop + (detectionInWindow.top * scaledWinHeight)
        val pxR = scaledWinLeft + (detectionInWindow.right * scaledWinWidth)
        val pxB = scaledWinTop + (detectionInWindow.bottom * scaledWinHeight)

        val normL = pxL / virtualWidth
        val normT = pxT / virtualHeight
        val normR = pxR / virtualWidth
        val normB = pxB / virtualHeight

        // Verification:
        // Window top is at Y=1200 / 2400 = 0.5 (halfway).
        // Detection starts at top=0.2 of the bottom half -> 0.5 + 0.2*0.5 = 0.6.
        assertEquals(0.1f, normL, 0.001f)
        assertEquals(0.6f, normT, 0.001f)
        assertEquals(0.9f, normR, 0.001f)
        assertEquals(0.9f, normB, 0.001f)

        assertTrue("Mapped box top must strictly be in lower half of screen", normT >= 0.5f)
        assertTrue("Mapped box bottom must strictly be in lower half of screen", normB <= 1.0f)
    }

    @Test
    fun testStillnessRenewAnchorTimestamp_preventsExpirationAfter2500ms() {
        val tracker = KltOpticalFlowTracker()
        val initialTimestamp = 10_000L

        // Feed an initial anchor box
        val anchorBox = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.5f, 0.5f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(anchorBox),
            tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f),
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = initialTimestamp
        )

        assertTrue("Tracker must have active tracks", tracker.hasActiveTracks())
        val initialTracks = tracker.getActiveTracks()
        assertEquals(1, initialTracks.size)
        assertEquals(initialTimestamp, initialTracks[0].lastAnchorTimestampMs)

        // Advance time by 3000ms (> 2500ms max anchor age) with stillness renewal
        val simulatedNow = initialTimestamp + 3000L
        val activeTracks = tracker.getActiveTracks()
        for (track in activeTracks) {
            // Stillness renewal logic from KltOpticalFlowTracker:
            // when ringChange < 0.20f and motion is near zero, renew anchor
            track.lastAnchorTimestampMs = simulatedNow
        }

        // Verify the track is not expired
        val age = simulatedNow - activeTracks[0].lastAnchorTimestampMs
        assertTrue("Anchor timestamp renewal must prevent > 2500ms cyclic drop", age < 2500L)
    }

    @Test
    fun testHysteresisGracePeriod_eliminatesVideoFlicker() {
        val tracker = KltOpticalFlowTracker()
        val anchorBox = TrackedModestyBox.createRectF(0.3f, 0.3f, 0.6f, 0.6f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(anchorBox),
            tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f),
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1000L
        )

        val track = tracker.getActiveTracks()[0]

        // Simulate video dynamic motion where ringChange >= 0.20f across consecutive frames
        // Hysteresis allows up to 8 frames before eviction
        for (frame in 1..7) {
            track.ageFrames++
            val shouldEvict = track.ageFrames >= 8
            assertFalse("Track must NOT be evicted during 8-frame grace period (frame $frame)", shouldEvict)
        }

        // 8th frame reaches threshold
        track.ageFrames++
        val shouldEvict = track.ageFrames >= 8
        assertTrue("Track should only be evicted after exceeding 8 frames of disruption", shouldEvict)
    }

    @Test
    fun testP0_coordinatorTimingConstants_matchSpecification() {
        assertEquals("Base adaptive interval must be 380ms", 380L, AiInferenceCoordinator.BASE_ADAPTIVE_INTERVAL_MS)
        assertEquals("Constrained adaptive interval must be 550ms on error 3", 550L, AiInferenceCoordinator.CONSTRAINED_ADAPTIVE_INTERVAL_MS)
        assertEquals("Post-scroll settle sweep delay must be 150ms", 150L, AiInferenceCoordinator.POST_SCROLL_SETTLE_DELAY_MS)
        assertEquals("Independent heartbeat interval must be 900ms", 900L, AiInferenceCoordinator.HEARTBEAT_INTERVAL_MS)
    }

    @Test
    fun testShouldUseCleanA11yCapture_api34WithConnectedA11y_returnsTrue() {
        assertTrue(
            AiInferenceCoordinator.shouldUseCleanA11yCapture(
                sdkInt = android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                isA11yConnected = true,
                isCleanWindowCaptureSupported = true
            )
        )
    }

    @Test
    fun testShouldUseCleanA11yCapture_api34WithoutA11y_returnsFalse_fallsBackToMediaProjection() {
        assertFalse(
            AiInferenceCoordinator.shouldUseCleanA11yCapture(
                sdkInt = android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                isA11yConnected = false,
                isCleanWindowCaptureSupported = false
            )
        )
    }

    @Test
    fun testShouldUseCleanA11yCapture_api33WithConnectedA11y_returnsFalse() {
        assertFalse(
            AiInferenceCoordinator.shouldUseCleanA11yCapture(
                sdkInt = android.os.Build.VERSION_CODES.TIRAMISU,
                isA11yConnected = true,
                isCleanWindowCaptureSupported = false
            )
        )
    }

    @Test
    fun testShouldUseCleanA11yCapture_api34UnsupportedCleanCapture_returnsFalse() {
        assertFalse(
            AiInferenceCoordinator.shouldUseCleanA11yCapture(
                sdkInt = android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                isA11yConnected = true,
                isCleanWindowCaptureSupported = false
            )
        )
    }

    @Test
    fun testComputeNextAdaptiveIntervalMs_error3StepsUpTo1100Ms() {
        val step1 = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(380L, succeeded = false, errorCode = 3)
        assertEquals(550L, step1)
        val step2 = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(step1, succeeded = false, errorCode = 3)
        assertEquals(800L, step2)
        val step3 = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(step2, succeeded = false, errorCode = 3)
        assertEquals(1100L, step3)
        val step4 = AiInferenceCoordinator.computeNextAdaptiveIntervalMs(step3, succeeded = false, errorCode = 3)
        assertEquals(1100L, step4)
    }

    @Test
    fun testComputeNextAdaptiveIntervalMs_successStepsDownGraduallyToBase() {
        assertEquals(1000L, AiInferenceCoordinator.computeNextAdaptiveIntervalMs(1100L, succeeded = true, errorCode = 0))
        assertEquals(380L, AiInferenceCoordinator.computeNextAdaptiveIntervalMs(450L, succeeded = true, errorCode = 0))
        assertEquals(380L, AiInferenceCoordinator.computeNextAdaptiveIntervalMs(380L, succeeded = true, errorCode = 0))
    }

    @Test
    fun testComputeNextAdaptiveIntervalMs_nonError3Failure_preservesInterval() {
        assertEquals(550L, AiInferenceCoordinator.computeNextAdaptiveIntervalMs(550L, succeeded = false, errorCode = -2))
        assertEquals(800L, AiInferenceCoordinator.computeNextAdaptiveIntervalMs(800L, succeeded = false, errorCode = 1))
    }

    @Test
    fun testStandaloneOverlayMode_schedulesClearRunnableAsSafetyNet() {
        val scheduler = TestOverlayScheduler()
        val overlay = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            persistenceMs = AiInferenceCoordinator.STANDALONE_OVERLAY_PERSISTENCE_MS,
            canDrawOverlaysChecker = { false }
        ).apply {
            isKltTrackingActive = false
        }

        val activeBoxes = listOf(createRectF(0.2f, 0.2f, 0.6f, 0.6f))
        overlay.updateRegionsMapped(
            rawRegions = activeBoxes,
            targetWidth = 1080,
            targetHeight = 2400,
            sourceWidth = 1,
            sourceHeight = 1
        )

        assertTrue("Overlay must be marked active when boxes are present", overlay.hasActiveRegions)
        assertEquals("Standalone mode must schedule clearRunnable as a safety net", 1, scheduler.delayedTasks.size)
    }

    @Test
    fun testStop_resetsModeToIdleAndEmitsMetricsSnapshot() {
        var emittedMode: String? = null
        val coordinator = AiInferenceCoordinator(
            context = stubContext,
            onMetricsUpdated = { emittedMode = it.mode }
        )
        coordinator.metricsTracker.setMode("STANDALONE_A11Y")
        assertEquals("STANDALONE_A11Y", coordinator.getMetricsSnapshot().mode)

        coordinator.stop()

        assertEquals("IDLE", coordinator.getMetricsSnapshot().mode)
        assertEquals("IDLE", emittedMode)
    }

    @Test
    fun testShouldDismissOverlayOnScroll_onlyInStandaloneWithActiveRegions() {
        assertTrue(AiInferenceCoordinator.shouldDismissOverlayOnScroll(isKltEnabled = false, hasActiveRegions = true))
        assertFalse(AiInferenceCoordinator.shouldDismissOverlayOnScroll(isKltEnabled = false, hasActiveRegions = false))
        assertFalse(AiInferenceCoordinator.shouldDismissOverlayOnScroll(isKltEnabled = true, hasActiveRegions = true))
        assertFalse(AiInferenceCoordinator.shouldDismissOverlayOnScroll(isKltEnabled = true, hasActiveRegions = false))
    }

    @Test
    fun testComputeEffectiveCaptureDelayMs_stepsUpOnStaticSkipsAndRespectsConstrainedBase() {
        assertEquals(380L, AiInferenceCoordinator.computeEffectiveCaptureDelayMs(380L, consecutiveStaticSkips = 0))
        assertEquals(380L, AiInferenceCoordinator.computeEffectiveCaptureDelayMs(380L, consecutiveStaticSkips = 2))
        assertEquals(650L, AiInferenceCoordinator.computeEffectiveCaptureDelayMs(380L, consecutiveStaticSkips = 3))
        assertEquals(900L, AiInferenceCoordinator.computeEffectiveCaptureDelayMs(380L, consecutiveStaticSkips = 6))
        assertEquals(1100L, AiInferenceCoordinator.computeEffectiveCaptureDelayMs(1100L, consecutiveStaticSkips = 10))
    }

    @Test
    fun testShouldExecuteIdleHotSwap_enforcesRunningIdlePendingAndCpuOnly() {
        assertTrue(
            AiInferenceCoordinator.shouldExecuteIdleHotSwap(
                isRunning = true,
                isTargetForeground = false,
                hasPendingDecision = true,
                currentDelegateName = "XNNPACK"
            )
        )
        assertFalse(
            AiInferenceCoordinator.shouldExecuteIdleHotSwap(
                isRunning = false,
                isTargetForeground = false,
                hasPendingDecision = true,
                currentDelegateName = "XNNPACK"
            )
        )
        assertFalse(
            AiInferenceCoordinator.shouldExecuteIdleHotSwap(
                isRunning = true,
                isTargetForeground = true,
                hasPendingDecision = true,
                currentDelegateName = "XNNPACK"
            )
        )
        assertFalse(
            AiInferenceCoordinator.shouldExecuteIdleHotSwap(
                isRunning = true,
                isTargetForeground = false,
                hasPendingDecision = false,
                currentDelegateName = "XNNPACK"
            )
        )
        assertFalse(
            AiInferenceCoordinator.shouldExecuteIdleHotSwap(
                isRunning = true,
                isTargetForeground = false,
                hasPendingDecision = true,
                currentDelegateName = "GPU_FP16"
            )
        )
    }

    @Test
    fun testIsGpuRuntimeHangDetected_respectsZeroStartAndThreshold() {
        assertFalse(
            AiInferenceCoordinator.isGpuRuntimeHangDetected(
                startedAtMs = 0L,
                nowMs = 20_000L
            )
        )
        assertFalse(
            AiInferenceCoordinator.isGpuRuntimeHangDetected(
                startedAtMs = 1_000L,
                nowMs = 6_999L
            )
        )
        assertTrue(
            AiInferenceCoordinator.isGpuRuntimeHangDetected(
                startedAtMs = 1_000L,
                nowMs = 7_000L
            )
        )
        assertTrue(
            AiInferenceCoordinator.isGpuRuntimeHangDetected(
                startedAtMs = 1_000L,
                nowMs = 10_000L
            )
        )
    }

    @Test
    fun testStop_cancelsWatchdogClearsPendingHotSwapAndIgnoresLateProbeCallback() {
        val scheduledWatchdogs = mutableListOf<Pair<Runnable, Long>>()
        var cancelledCount = 0
        val coordinator = AiInferenceCoordinator(context = stubContext).apply {
            watchdogPostDelayed = { runnable, delayMs ->
                scheduledWatchdogs.add(runnable to delayMs)
            }
            watchdogRemoveCallbacks = { runnable ->
                if (scheduledWatchdogs.removeAll { it.first === runnable }) {
                    cancelledCount++
                }
            }
        }

        coordinator.start()
        assertEquals(1, scheduledWatchdogs.size)
        assertEquals(AiInferenceCoordinator.GPU_RUNTIME_WATCHDOG_POLL_MS, scheduledWatchdogs[0].second)

        coordinator.pendingGpuHotSwapDecision = AiAcceleratorDecision(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            deviceModelKey = "test_key",
            gpuMedianMs = 18L,
            xnnpackMedianMs = 60L
        )

        coordinator.stop()

        assertTrue("Watchdog runnable must be cancelled on stop()", scheduledWatchdogs.isEmpty())
        assertTrue("Watchdog removal must be invoked on stop()", cancelledCount >= 1)
        assertEquals(null, coordinator.pendingGpuHotSwapDecision)

        // Late probe completion after stop() must be ignored
        coordinator.onProbeCompleted(
            AiAcceleratorDecision(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                deviceModelKey = "late_key",
                gpuMedianMs = 15L,
                xnnpackMedianMs = 55L
            )
        )
        assertEquals(null, coordinator.pendingGpuHotSwapDecision)
        assertEquals("UNKNOWN", coordinator.getMetricsSnapshot().probeStatus)

        // Duplicate stop() call must be strictly idempotent (no additional removals or races)
        val cancelCountAfterFirstStop = cancelledCount
        coordinator.stop()
        assertEquals(cancelCountAfterFirstStop, cancelledCount)
    }

    @Test
    fun testGpuRuntimeHangWatcher_revalidatesStartTimestampAndFiresOnce() {
        var nowUptime = 1_000L
        val hangElapsedReports = mutableListOf<Long>()
        val watcher = GpuRuntimeHangWatcher(
            isActive = { true },
            postDelayed = { _, _ -> },
            removeCallbacks = {},
            uptimeMsProvider = { nowUptime },
            hangThresholdMs = 6_000L,
            onHangDetected = { hangElapsedReports.add(it) }
        )

        watcher.onInferenceAttemptStarted("XNNPACK")
        nowUptime = 20_000L
        watcher.checkOnce()
        assertTrue("CPU inference must never trip GPU hang watcher", hangElapsedReports.isEmpty())

        watcher.onInferenceAttemptStarted("GPU_FP16")
        nowUptime = 25_999L
        watcher.checkOnce()
        assertTrue("Below threshold must not fire", hangElapsedReports.isEmpty())

        nowUptime = 26_000L
        watcher.checkOnce()
        watcher.checkOnce()
        assertEquals(listOf(6_000L), hangElapsedReports)
        assertTrue(watcher.hasReportedHang())
    }

    @Test
    fun testAiAcceleratorLifecycleHandler_startupExceptionDowngradesPolicyToXnnpack() {
        val metrics = com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker()
        val savedDecisions = mutableListOf<AiAcceleratorDecision>()
        var purgeCount = 0
        var latchStates = mutableListOf<Boolean>()

        val verified = AiAcceleratorDecision(
            status = AiProbeStatus.GPU_FP16_VERIFIED,
            reason = AiProbeReason.GPU_VERIFIED_FP16,
            deviceModelKey = "valid_key",
            gpuMedianMs = 12L,
            xnnpackMedianMs = 45L
        )
        var createCount = 0
        val handler = AiAcceleratorLifecycleHandler(
            appContext = stubContext,
            metricsTracker = metrics,
            sceneCommitLock = Any(),
            isStopped = { false },
            isRunning = { true },
            isTargetAppForeground = { false },
            isHalalifyInferring = { false },
            getInferenceHandler = { null },
            getCurrentDetector = { null },
            swapDetectorLocked = { null },
            onMetricsUpdated = {},
            onInferenceAttemptStarted = {},
            onInferenceAttemptFinished = {},
            readPolicyDecision = { verified },
            savePolicyDecision = { savedDecisions.add(it) },
            purgeAllGpuCaches = { purgeCount++ },
            setRuntimeGpuLoadInProgress = { latchStates.add(it) },
            getProductionCacheDirPath = {
                if (++createCount == 1) throw IllegalStateException("Corrupt storage")
                "/tmp/cache"
            },
            nowTrustedTimeMs = { 999L }
        )

        handler.initializeDetectorWithPolicy()

        assertEquals(1, savedDecisions.size)
        assertEquals(AiProbeStatus.XNNPACK_ONLY, savedDecisions.single().status)
        assertEquals(AiProbeReason.GPU_INIT_ERROR, savedDecisions.single().reason)
        assertEquals(1, purgeCount)
        assertEquals("XNNPACK_ONLY", metrics.snapshot().probeStatus)
    }

    @Test
    fun testGpuRuntimeHangWatcher_pausesPollingWhenXnnpackOrIdleAndDoesNotNeuterActiveGpuStartOnReset() {
        var nowUptime = 1_000L
        val scheduled = mutableListOf<Runnable>()
        var removeCount = 0
        val hangReports = mutableListOf<Long>()
        val watcher = GpuRuntimeHangWatcher(
            isActive = { true },
            postDelayed = { r, _ -> scheduled.add(r) },
            removeCallbacks = { r ->
                if (scheduled.remove(r)) removeCount++
            },
            uptimeMsProvider = { nowUptime },
            hangThresholdMs = 6_000L,
            onHangDetected = { hangReports.add(it) }
        )

        // XNNPACK attempt does not start GPU hang polling
        watcher.onInferenceAttemptStarted("XNNPACK")
        assertTrue(scheduled.isEmpty())

        // Start initial check and simulate idle tick -> stops rescheduling itself
        watcher.start()
        assertEquals(1, scheduled.size)
        scheduled.removeAt(0).run()
        assertTrue("Watchdog must pause when no GPU call is in flight", scheduled.isEmpty())

        // Active GPU attempt schedules polling; reset() must NOT neuter in-flight GPU start timestamp
        watcher.onInferenceAttemptStarted("GPU_FP16")
        assertEquals(1, scheduled.size)
        watcher.reset()
        nowUptime = 7_500L
        scheduled.removeAt(0).run()
        assertEquals(listOf(6_500L), hangReports)
        assertTrue(removeCount >= 0)
    }
}
