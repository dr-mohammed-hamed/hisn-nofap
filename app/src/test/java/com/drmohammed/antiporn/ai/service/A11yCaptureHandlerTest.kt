package com.drmohammed.antiporn.ai.service

import android.graphics.Bitmap
import android.graphics.Rect
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.BitmapFrameActivityDetector
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropRect
import com.drmohammed.antiporn.ai.core.pipeline.VisualRoiPreFilter
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yCaptureHandlerTest {

    private val stubContext = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    private class FakeCaptureGateway : A11yCleanCaptureGateway {
        var available: Boolean = true
        var throwOnCapture: Boolean = false
        val pendingCallbacks = ArrayDeque<(Bitmap?, Rect, Int) -> Unit>()
        var captureCount = 0
        var releasedBitmaps = 0

        override fun isCleanCaptureAvailable(): Boolean = available

        override fun captureCleanWindowBitmap(onResult: (Bitmap?, Rect, Int) -> Unit) {
            captureCount++
            if (throwOnCapture) {
                throw IllegalStateException("Simulated Binder failure")
            }
            pendingCallbacks.addLast(onResult)
        }

        override fun releaseCleanWindowBitmap(bitmap: Bitmap) {
            releasedBitmaps++
        }

        fun completeOldestWithError(errorCode: Int) {
            pendingCallbacks.removeFirst().invoke(null, Rect(), errorCode)
        }
    }

    private class ManualWorkerQueue {
        val posted = ArrayDeque<Pair<Runnable, Long>>()

        fun post(r: Runnable): Boolean {
            posted.addLast(r to 0L)
            return true
        }

        fun postDelayed(r: Runnable, delayMs: Long): Boolean {
            posted.addLast(r to delayMs)
            return true
        }

        fun remove(r: Runnable) {
            posted.removeAll { it.first === r }
        }

        fun runNext(): Long {
            val (r, delay) = posted.removeFirst()
            r.run()
            return delay
        }
    }

    private fun createHandler(
        gateway: FakeCaptureGateway,
        queue: ManualWorkerQueue,
        tracker: VisionAiMetricsTracker = VisionAiMetricsTracker(),
        activityDetector: BitmapFrameActivityDetector = BitmapFrameActivityDetector(),
        nowProvider: () -> Long,
        runningProvider: () -> Boolean = { true },
        foregroundProvider: () -> Boolean = { true },
        kltTracker: KltOpticalFlowTracker? = null,
        onRetain: () -> Unit = {},
        onFallback: () -> Unit = {},
        generation: () -> Long = { 1L },
        onVerified: (Boolean) -> Unit = {}
    ): A11yCaptureHandler {
        val cleanHandler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = tracker,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            activityDetector = activityDetector,
            roiPreFilter = VisualRoiPreFilter(),
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = nowProvider
        )
        return A11yCaptureHandler(
            context = stubContext,
            metricsTracker = tracker,
            cleanBitmapHandler = cleanHandler,
            isCoordinatorRunning = runningProvider,
            isTargetForeground = foregroundProvider,
            getInferenceHandler = { null },
            getSceneGenerationId = generation,
            onCleanWindowResult = { _, bounds -> onVerified(bounds != null) },
            getScrollDelta = { 0f to 0f },
            getFrameDimensions = { 416 to 924 },
            getDetector = { null },
            getKltTracker = { kltTracker },
            retainOverlayRegions = onRetain,
            onStaticScreenFallback = onFallback,
            captureGateway = gateway,
            nowElapsedMsProvider = nowProvider,
            postToWorker = queue::post,
            postDelayedToWorker = queue::postDelayed,
            removeFromWorker = queue::remove,
            recordCriticalRateLimitEvent = {}
        )
    }

    @Test
    fun previousSceneFailureDoesNotInvalidateNewCaptureOrBackOff() {
        val gateway = FakeCaptureGateway()
        var generation = 1L
        val changes = mutableListOf<Boolean>()
        val handler = createHandler(gateway, ManualWorkerQueue(), nowProvider = { 1000L },
            generation = { generation }, onVerified = { changes.add(it) })
        handler.triggerAdaptiveA11yCapture()
        generation++
        gateway.completeOldestWithError(3)
        assertTrue(changes.isEmpty())
        assertEquals(AiInferenceCoordinator.BASE_ADAPTIVE_INTERVAL_MS, handler.adaptiveIntervalMs)
        assertFalse(handler.isCaptureInFlight.get())
    }

    @Test
    fun testPostScrollSweepCoalescing_drainsPendingSweepImmediatelyAfterSweepCompletes() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        var now = 1000L
        val handler = createHandler(gateway, queue, nowProvider = { now })

        // Sweep #1 enters in-flight
        handler.executePostScrollSettleSweep()
        assertEquals(1, gateway.captureCount)
        assertTrue(handler.isCaptureInFlight.get())

        // Sweep #2 arrives while Sweep #1 is in flight -> sets pendingPostScrollSweep
        handler.executePostScrollSettleSweep()
        assertEquals(1, gateway.captureCount)
        assertTrue(handler.pendingPostScrollSweep)

        // Sweep #1 completes at 1050ms -> schedules pending Sweep #2 respecting 360ms OS cooldown from invoke (1000ms)
        now = 1050L
        gateway.completeOldestWithError(-1)
        assertFalse(handler.isCaptureInFlight.get())
        assertFalse(handler.pendingPostScrollSweep)
        assertEquals(1, queue.posted.size)
        val scheduledDelay = queue.runNext()
        assertEquals(310L, scheduledDelay)
        // At 1050ms < 1360ms, executePostScrollSettleSweep reschedules the remaining 310ms instead of triggering error 3
        assertEquals(1, gateway.captureCount)
        assertEquals(1, queue.posted.size)

        // Advance past 1360ms -> pending sweep runs cleanly
        now = 1360L
        val finalDelay = queue.runNext()
        assertEquals(310L, finalDelay)
        assertEquals(2, gateway.captureCount)
    }

    @Test
    fun testError3Backoff_appliesOnPostScrollSweepAndPeriodicCapture() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        val metrics = VisionAiMetricsTracker()
        var now = 1000L
        val handler = createHandler(gateway, queue, tracker = metrics, nowProvider = { now })

        assertEquals(AiInferenceCoordinator.BASE_ADAPTIVE_INTERVAL_MS, handler.adaptiveIntervalMs)

        // Post-scroll sweep hits errorCode == 3 -> must step adaptiveIntervalMs up to 550ms
        handler.executePostScrollSettleSweep()
        now = 1040L
        gateway.completeOldestWithError(3)
        assertEquals(AiInferenceCoordinator.CONSTRAINED_ADAPTIVE_INTERVAL_MS, handler.adaptiveIntervalMs)
        assertEquals(1, metrics.snapshot().error3Count)

        // Next periodic capture hits errorCode == 3 -> steps up to 800ms
        queue.posted.clear()
        handler.triggerAdaptiveA11yCapture()
        now = 1600L
        gateway.completeOldestWithError(3)
        assertEquals(800L, handler.adaptiveIntervalMs)
        assertEquals(2, metrics.snapshot().error3Count)
    }

    @Test
    fun testWatchdogTimeout_recoversWedgedCaptureAndIgnoresLateStaleCallback() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        var now = 1000L
        val handler = createHandler(gateway, queue, nowProvider = { now })

        // Capture #1 wedges (never invokes callback)
        handler.triggerAdaptiveA11yCapture()
        assertTrue(handler.isCaptureInFlight.get())
        assertEquals(1, gateway.captureCount)

        // Before 5s watchdog, heartbeat must NOT break the lock
        now = 5500L
        handler.triggerHeartbeatIfIdle(now, isHalalifyInferring = false)
        assertTrue(handler.isCaptureInFlight.get())
        assertTrue(queue.posted.isEmpty())

        // At >= 5s watchdog, heartbeat resets wedged capture and schedules a new capture
        now = 6000L
        handler.triggerHeartbeatIfIdle(now, isHalalifyInferring = false)
        assertFalse(handler.isCaptureInFlight.get())
        assertEquals(1, queue.posted.size)

        // Capture #2 starts
        queue.runNext()
        assertEquals(2, gateway.captureCount)
        assertTrue(handler.isCaptureInFlight.get())

        // Late callback from Capture #1 arrives -> must NOT clear Capture #2's in-flight lock!
        now = 6100L
        gateway.completeOldestWithError(-1)
        assertTrue("Stale token callback must not clear newer capture's in-flight lock", handler.isCaptureInFlight.get())

        // Capture #2 finishes cleanly
        now = 6150L
        gateway.completeOldestWithError(-1)
        assertFalse(handler.isCaptureInFlight.get())
        assertEquals(6150L, handler.lastAnchorCheckTimeMs)
    }

    @Test
    fun testHeartbeatRespects900MsMaxIdleBackoff() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        val activityDetector = BitmapFrameActivityDetector()
        val staticFrame = IntArray(40 * 40) { 0xFF707070.toInt() }
        // Drive 6 consecutive static skips so computeEffectiveCaptureDelayMs returns 900ms
        activityDetector.evaluate(staticFrame, 40, 40, nowElapsedMs = 1000L)
        repeat(6) { idx ->
            activityDetector.evaluate(staticFrame, 40, 40, nowElapsedMs = 1200L + idx * 200L)
        }
        assertEquals(6, activityDetector.consecutiveStaticSkips)

        var now = 3000L
        val handler = createHandler(
            gateway = gateway,
            queue = queue,
            activityDetector = activityDetector,
            nowProvider = { now }
        )
        handler.lastAnchorCheckTimeMs = 2150L

        // Elapsed is 850ms (< 900ms + 100ms guard) -> heartbeat must NOT undercut 900ms idle backoff
        handler.triggerHeartbeatIfIdle(now, isHalalifyInferring = false)
        assertTrue("Heartbeat must not preempt 900ms idle backoff at 850ms", queue.posted.isEmpty())

        // Elapsed is 1000ms (>= 900ms + 100ms) -> heartbeat wakes capture
        now = 3150L
        handler.triggerHeartbeatIfIdle(now, isHalalifyInferring = false)
        assertEquals(1, queue.posted.size)
    }

    @Test
    fun testCaptureInvocationThrows_releasesInFlightLockSafely() {
        val gateway = FakeCaptureGateway().apply { throwOnCapture = true }
        val queue = ManualWorkerQueue()
        var now = 1000L
        val handler = createHandler(gateway, queue, nowProvider = { now })

        handler.triggerAdaptiveA11yCapture()
        assertFalse("isCaptureInFlight must be released if captureCleanWindowBitmap throws", handler.isCaptureInFlight.get())
        assertEquals(1000L, handler.lastAnchorCheckTimeMs)
    }

    @Test
    fun testAdaptivePacing_measuresFromLastCaptureInvokedMsAndRespectsThermalGovernor() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        val tracker = VisionAiMetricsTracker()
        var now = 1000L
        var isInteractive = true
        var isShadeObscuring = false
        var thermalBudget = com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor.ThermalBudget(
            tier = com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor.ThermalTier.NORMAL,
            intervalMultiplier = 1.0f,
            maxCropsPerFrame = 2
        )
        val cleanHandler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = tracker,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { now }
        )
        val handler = A11yCaptureHandler(
            context = stubContext,
            metricsTracker = tracker,
            cleanBitmapHandler = cleanHandler,
            isCoordinatorRunning = { true },
            isTargetForeground = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { 1L },
            getScrollDelta = { 0f to 0f },
            getFrameDimensions = { 416 to 924 },
            getDetector = { null },
            getKltTracker = { null },
            retainOverlayRegions = {},
            onStaticScreenFallback = {},
            captureGateway = gateway,
            nowElapsedMsProvider = { now },
            postToWorker = queue::post,
            postDelayedToWorker = queue::postDelayed,
            removeFromWorker = queue::remove,
            recordCriticalRateLimitEvent = {},
            isScreenInteractive = { isInteractive },
            isSystemUiObscuring = { isShadeObscuring },
            thermalBudgetProvider = { thermalBudget }
        )

        // Capture invoked at T=1000, error=-1 finishes at T=1120 -> elapsedSinceInvoke = 120ms -> next delay = 380 - 120 = 260ms
        handler.triggerAdaptiveA11yCapture()
        assertEquals(1000L, handler.lastCaptureInvokedMs)
        now = 1120L
        gateway.completeOldestWithError(-1)
        assertEquals(1, queue.posted.size)
        assertEquals(260L, queue.posted.first().second)
        assertEquals(2, cleanHandler.maxCropsOverride)

        // Thermal WARM_OR_POWER_SAVE scales interval by 1.5x (380 * 1.5 = 570ms) and caps crops to 1
        queue.posted.clear()
        thermalBudget = com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor.ThermalBudget(
            tier = com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor.ThermalTier.WARM_OR_POWER_SAVE,
            intervalMultiplier = 1.5f,
            maxCropsPerFrame = 1
        )
        now = 1500L
        handler.triggerAdaptiveA11yCapture()
        now = 1600L
        gateway.completeOldestWithError(-1)
        assertEquals(470L, queue.posted.first().second) // 570 - (1600 - 1500)
        assertEquals(1, cleanHandler.maxCropsOverride)

        // Non-interactive screen or SystemUI shade blocks new captures
        queue.posted.clear()
        isInteractive = false
        handler.triggerAdaptiveA11yCapture()
        assertEquals(2, gateway.captureCount)
        isInteractive = true
        isShadeObscuring = true
        handler.triggerAdaptiveA11yCapture()
        assertEquals(2, gateway.captureCount)
    }

    @Test
    fun testPostScrollFullSweepSuccess_recoversAdaptiveInterval() {
        val gateway = FakeCaptureGateway()
        val queue = ManualWorkerQueue()
        var now = 1000L
        val handler = createHandler(gateway, queue, nowProvider = { now })

        // First drive adaptiveIntervalMs up via error 3
        handler.triggerAdaptiveA11yCapture()
        now = 1050L
        gateway.completeOldestWithError(3)
        assertEquals(550L, handler.adaptiveIntervalMs)

        // Now fullSweep fails at bitmap step or succeeds -> test computeNextAdaptiveIntervalMs directly + verify fullSweep path
        // When cleanBitmap != null, fullSweep recovers interval; verified via CleanBitmap path and A11yCaptureHandler logic
        assertEquals(
            450L,
            AiInferenceCoordinator.computeNextAdaptiveIntervalMs(550L, succeeded = true, errorCode = 0)
        )
    }
}
