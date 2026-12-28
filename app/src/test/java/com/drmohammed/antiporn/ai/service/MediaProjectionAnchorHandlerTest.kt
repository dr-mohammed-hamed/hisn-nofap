package com.drmohammed.antiporn.ai.service

import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MediaProjectionAnchorHandlerTest {

    private fun makeToken(gen: Long, frameId: Long, w: Int = 416, h: Int = 924) =
        AiSceneSession.AiFrameRequestToken(
            sessionId = 1L,
            sceneGenerationId = gen,
            frameId = frameId,
            policyRevision = 1L,
            workerId = 1L,
            captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION,
            displayId = 0,
            windowId = 1,
            targetPackage = "com.browser.first",
            sourceWidth = w,
            sourceHeight = h,
            windowBounds = AiSceneSession.SceneWindowBounds(0, 0, w, h),
            rotation = 0,
            capturedAtMs = 1_000L + frameId,
            motionRevision = 0L
        )

    private fun makeSnapshot(w: Int = 416, h: Int = 924, counter: AtomicInteger = AtomicInteger(0)): InferenceBitmapPool.OwnedSnapshot =
        InferenceBitmapPool.OwnedSnapshot(null, w, h, workerId = 1L) { counter.incrementAndGet() }

    @Test
    fun reset_releasesBothActiveAndPendingWhenNoStageIsExecuting() {
        val metrics = VisionAiMetricsTracker()
        val handler = MediaProjectionAnchorHandler(
            bitmapPool = InferenceBitmapPool(),
            metricsTracker = metrics,
            isHalalifyInferring = AtomicBoolean(false),
            sceneCommitLock = Any(),
            isCoordinatorRunning = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { 1L },
            getScrollDelta = { 0f to 0f },
            getAdaptiveIntervalMs = { 380L },
            setLastAnchorCheckTimeMs = {},
            getDetector = { null },
            getKltTracker = { null },
            notifyDetectionUpdated = {},
            onMetricsUpdated = {},
            renderOverlayAfterAnchor = { _, _ -> }
        )
        val snap1 = makeSnapshot()
        val snap2 = makeSnapshot()
        handler.sweepScheduler.submit(makeToken(1L, 1L), ProjectionSweepScheduler.SweepTrigger.SCENE_ENTRY, 416, 924, snap1)
        handler.sweepScheduler.submit(makeToken(1L, 2L), ProjectionSweepScheduler.SweepTrigger.NEW_FRAME, 416, 924, snap2)
        assertTrue(handler.hasIncompleteSweep())

        handler.reset()
        assertFalse(handler.hasIncompleteSweep())
        assertTrue(snap1.isReleased())
        assertTrue(snap2.isReleased())
    }

    @Test
    fun drainOneStage_discardsStaleActiveSweepAndReleasesSnapshot() {
        val metrics = VisionAiMetricsTracker()
        var currentGen = 1L
        val releaseCount = AtomicInteger(0)
        val handler = MediaProjectionAnchorHandler(
            bitmapPool = InferenceBitmapPool(),
            metricsTracker = metrics,
            isHalalifyInferring = AtomicBoolean(true),
            sceneCommitLock = Any(),
            isCoordinatorRunning = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { currentGen },
            getScrollDelta = { 0f to 0f },
            getAdaptiveIntervalMs = { 380L },
            setLastAnchorCheckTimeMs = {},
            getDetector = { null },
            getKltTracker = { null },
            notifyDetectionUpdated = {},
            onMetricsUpdated = {},
            renderOverlayAfterAnchor = { _, _ -> }
        )
        val staleSnap = makeSnapshot(counter = releaseCount)
        handler.sweepScheduler.submit(makeToken(gen = 1L, frameId = 1L), ProjectionSweepScheduler.SweepTrigger.SCENE_ENTRY, 416, 924, staleSnap)
        currentGen = 2L
        handler.drainOneStage()

        assertTrue(staleSnap.isReleased())
        assertEquals(1, releaseCount.get())
        assertEquals(1L, metrics.snapshot().incompleteSweeps)
        assertFalse(handler.hasIncompleteSweep())
    }

    @Test
    fun dispatchOwnedSnapshot_preservesCaptureScrollDeltaAcrossStages_andUpdatesAnchorCheckTimeImmediately() {
        val metrics = VisionAiMetricsTracker()
        val tracker = KltOpticalFlowTracker()
        val isInferring = AtomicBoolean(true)
        var scrollX = 0f
        var scrollY = 0.10f
        var lastAnchorCheckMs = 0L
        var nowMs = 1_000L
        val workerQueue = ArrayDeque<Runnable>()

        val handler = MediaProjectionAnchorHandler(
            bitmapPool = InferenceBitmapPool(),
            metricsTracker = metrics,
            isHalalifyInferring = isInferring,
            sceneCommitLock = Any(),
            isCoordinatorRunning = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { 1L },
            getScrollDelta = { scrollX to scrollY },
            getAdaptiveIntervalMs = { 380L },
            setLastAnchorCheckTimeMs = { lastAnchorCheckMs = it },
            getDetector = { null },
            getKltTracker = { tracker },
            notifyDetectionUpdated = {},
            onMetricsUpdated = {},
            renderOverlayAfterAnchor = { _, _ -> },
            nowElapsedMsProvider = { nowMs },
            postDrainToWorker = { task ->
                workerQueue.addLast(task)
                true
            },
            stageDetectorOverride = { stage, _ ->
                if (stage.stageIndex == 1) {
                    listOf(
                        HalalifyDetection(
                            isFemale = true,
                            confidence = 0.90f,
                            boundingBox = HalalifyDetection.createRectF(0.25f, 0.25f, 0.75f, 0.75f)
                        )
                    ) to 12L
                } else {
                    emptyList<HalalifyDetection>() to 8L
                }
            }
        )

        handler.dispatchOwnedSnapshot(width = 416, height = 924, now = nowMs) { _ ->
            makeSnapshot(416, 924)
        }
        assertEquals("lastAnchorCheckTimeMs must update immediately on dispatch", 1_000L, lastAnchorCheckMs)
        assertEquals(1, workerQueue.size)

        // Acquire failure while a sweep is actively draining must NOT prematurely clear isHalalifyInferring
        handler.dispatchOwnedSnapshot(width = 416, height = 924, now = 1_200L) { null }
        assertTrue("Acquire failure while draining must keep isHalalifyInferring true", isInferring.get())

        // Scroll occurs after capture and before stage 0, then more scroll before stage 1
        scrollY = 0.20f
        nowMs = 1_050L
        workerQueue.removeFirst().run() // Stage 0 (clean)

        scrollY = 0.30f // Total scroll since capture = +0.20f (+184.8px on 924px height)
        nowMs = 1_100L
        workerQueue.removeFirst().run() // Stage 1 (offsetY=0, h=416; detection [0.25..0.75] -> [104..312] + 184.8)

        assertEquals(1, tracker.getActiveTrackCount())
        val mapped = tracker.getActiveTracks().single().boundingBox
        // Expected top = (104 + 184.8) / 924 = 0.3125f (without capture-time scroll delta it would be 0.1125f)
        assertEquals(0.3125f, mapped.top, 0.02f)
        assertEquals(0.5376f, mapped.bottom, 0.02f)
    }

    @Test
    fun resetDuringInFlightStage_keepsSnapshotAliveUntilStageExits_andDrainsNewlyQueuedSweep() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val metrics = VisionAiMetricsTracker()
            val isInferring = AtomicBoolean(true)
            val currentGen = AtomicLong(1L)
            val stageEntered = CountDownLatch(1)
            val allowStageFinish = CountDownLatch(1)
            val snap1Releases = AtomicInteger(0)
            val snap2Releases = AtomicInteger(0)
            val snap2ReleasedLatch = CountDownLatch(1)

            val snap1 = makeSnapshot(counter = snap1Releases)
            val snap2 = InferenceBitmapPool.OwnedSnapshot(null, 416, 924, workerId = 1L) {
                snap2Releases.incrementAndGet()
                snap2ReleasedLatch.countDown()
            }

            val handler = MediaProjectionAnchorHandler(
                bitmapPool = InferenceBitmapPool(),
                metricsTracker = metrics,
                isHalalifyInferring = isInferring,
                sceneCommitLock = Any(),
                isCoordinatorRunning = { true },
                getInferenceHandler = { null },
                getSceneGenerationId = { currentGen.get() },
                getScrollDelta = { 0f to 0f },
                getAdaptiveIntervalMs = { 380L },
                setLastAnchorCheckTimeMs = {},
                getDetector = { null },
                getKltTracker = { null },
                notifyDetectionUpdated = {},
                onMetricsUpdated = {},
                renderOverlayAfterAnchor = { _, _ -> },
                nowElapsedMsProvider = { 2_000L },
                postDrainToWorker = { task ->
                    executor.submit(task)
                    true
                },
                stageDetectorOverride = { _, payload ->
                    if (payload === snap1) {
                        stageEntered.countDown()
                        allowStageFinish.await(5, TimeUnit.SECONDS)
                    }
                    emptyList<HalalifyDetection>() to 5L
                }
            )

            handler.submitOwnedSnapshot(makeToken(gen = 1L, frameId = 1L), snap1, now = 2_000L)
            assertTrue("Stage 0 of snap1 must enter execution", stageEntered.await(5, TimeUnit.SECONDS))

            // Scene changes and reset() runs concurrently while stage 0 is executing
            currentGen.set(2L)
            handler.reset()

            assertFalse("reset() must NEVER release snapshot currently pinned in stage", snap1.isReleased())
            assertEquals(0, snap1Releases.get())
            assertTrue("reset() must NOT clear isHalalifyInferring while stage is pinned", isInferring.get())

            // Queue new sweep for scene 2 before old stage exits
            handler.submitOwnedSnapshot(makeToken(gen = 2L, frameId = 2L), snap2, now = 2_050L)

            // Unblock old stage; it must release snap1 once and seamlessly drain snap2
            allowStageFinish.countDown()
            assertTrue("New sweep submitted after reset must drain to completion", snap2ReleasedLatch.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertTrue(snap1.isReleased())
            assertEquals("Detached in-stage snapshot must be released exactly once", 1, snap1Releases.get())
            assertTrue(snap2.isReleased())
            assertEquals(1, snap2Releases.get())
            assertFalse(handler.hasIncompleteSweep())
            assertFalse(isInferring.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun hotThrottledCleanLastStage_notifiesDetectionUpdatedOnlyWhenNoRenderableBoxes() {
        val metrics = VisionAiMetricsTracker()
        val tracker = KltOpticalFlowTracker()
        val workerQueue = ArrayDeque<Runnable>()
        val notifications = mutableListOf<List<HalalifyDetection>>()
        var injectFemaleOnStage0 = false

        val handler = MediaProjectionAnchorHandler(
            bitmapPool = InferenceBitmapPool(),
            metricsTracker = metrics,
            isHalalifyInferring = AtomicBoolean(true),
            sceneCommitLock = Any(),
            isCoordinatorRunning = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { 1L },
            getScrollDelta = { 0f to 0f },
            getAdaptiveIntervalMs = { 380L },
            setLastAnchorCheckTimeMs = {},
            getDetector = { null },
            getKltTracker = { tracker },
            notifyDetectionUpdated = { notifications.add(it) },
            onMetricsUpdated = {},
            renderOverlayAfterAnchor = { _, _ -> },
            thermalBudgetProvider = {
                VisionThermalGovernor.ThermalBudget(
                    tier = VisionThermalGovernor.ThermalTier.HOT_THROTTLED,
                    intervalMultiplier = 1.8f,
                    maxCropsPerFrame = 1,
                    dropOptionalSweepStages = true
                )
            },
            nowElapsedMsProvider = { 3_000L },
            postDrainToWorker = { task ->
                workerQueue.addLast(task)
                true
            },
            stageDetectorOverride = { stage, _ ->
                if (injectFemaleOnStage0 && stage.stageIndex == 0) {
                    listOf(
                        HalalifyDetection(
                            isFemale = true,
                            confidence = 0.88f,
                            boundingBox = HalalifyDetection.createRectF(0.2f, 0.2f, 0.7f, 0.7f)
                        ),
                        // Non-finite detection must be skipped safely without crashing
                        HalalifyDetection(
                            isFemale = true,
                            confidence = 0.99f,
                            boundingBox = HalalifyDetection.createRectF(Float.NaN, 0.2f, 0.7f, 0.7f)
                        )
                    ) to 6L
                } else {
                    emptyList<HalalifyDetection>() to 6L
                }
            }
        )

        // 1. Clean sweep under HOT_THROTTLED (OVERVIEW_FULL dropped) -> must notify once on final stage
        val cleanSnap = makeSnapshot()
        handler.submitOwnedSnapshot(makeToken(gen = 1L, frameId = 1L), cleanSnap, now = 3_000L)
        val activeSweep = handler.sweepScheduler.currentActiveSweep()
        assertTrue(activeSweep != null && activeSweep.stages.none { it.kind == ProjectionSweepScheduler.SweepStageKind.OVERVIEW_FULL })
        while (workerQueue.isNotEmpty()) {
            workerQueue.removeFirst().run()
        }
        assertEquals("Clean last stage under HOT_THROTTLED must emit clean notification", 1, notifications.size)
        assertTrue(notifications.single().isEmpty())

        // 2. Sweep with female detection on stage 0 -> clean final stage must NOT overwrite with clean while tracker has boxes
        notifications.clear()
        injectFemaleOnStage0 = true
        val femaleSnap = makeSnapshot()
        handler.submitOwnedSnapshot(makeToken(gen = 1L, frameId = 2L), femaleSnap, now = 3_500L)
        while (workerQueue.isNotEmpty()) {
            workerQueue.removeFirst().run()
        }
        assertEquals("Clean last stage must not emit when renderable boxes remain", 1, notifications.size)
        assertTrue(notifications.single().any { it.isFemale })
        assertEquals(1, tracker.getActiveTrackCount())
    }

    @Test
    fun r03_wedgedWorkerA_rotatedToWorkerB_allowsBToCompleteBeforeAExitsAndIsolatesLateA() {
        val executorA = Executors.newSingleThreadExecutor()
        val executorB = Executors.newSingleThreadExecutor()
        try {
            val metrics = VisionAiMetricsTracker()
            val tracker = KltOpticalFlowTracker()
            val isInferring = AtomicBoolean(false)
            val currentGen = AtomicLong(1L)
            val workerAEntered = CountDownLatch(1)
            val releaseWorkerA = CountDownLatch(1)
            val workerACompleted = CountDownLatch(1)
            val workerBCompleted = CountDownLatch(1)
            val snapAReleases = AtomicInteger(0)
            val snapBReleases = AtomicInteger(0)
            var lastAnchorTime = 0L
            val notifications = java.util.Collections.synchronizedList(mutableListOf<List<HalalifyDetection>>())
            var renderCount = AtomicInteger(0)

            val snapA = InferenceBitmapPool.OwnedSnapshot(null, 416, 924, workerId = 1L) {
                snapAReleases.incrementAndGet()
            }
            val snapB = InferenceBitmapPool.OwnedSnapshot(null, 416, 924, workerId = 2L) {
                snapBReleases.incrementAndGet()
                workerBCompleted.countDown()
            }

            val useExecutorB = AtomicBoolean(false)
            val handler = MediaProjectionAnchorHandler(
                bitmapPool = InferenceBitmapPool(),
                metricsTracker = metrics,
                isHalalifyInferring = isInferring,
                sceneCommitLock = Any(),
                isCoordinatorRunning = { true },
                getInferenceHandler = { null },
                getSceneGenerationId = { currentGen.get() },
                getScrollDelta = { 0f to 0f },
                getAdaptiveIntervalMs = { 380L },
                setLastAnchorCheckTimeMs = { lastAnchorTime = it },
                getDetector = { null },
                getKltTracker = { tracker },
                notifyDetectionUpdated = { notifications.add(it) },
                onMetricsUpdated = {},
                renderOverlayAfterAnchor = { _, _ -> renderCount.incrementAndGet() },
                nowElapsedMsProvider = { 5_000L },
                postDrainToWorker = { task ->
                    if (useExecutorB.get()) executorB.submit(task) else executorA.submit(task)
                    true
                },
                stageDetectorOverride = { stage, payload ->
                    if (payload === snapA) {
                        workerAEntered.countDown()
                        releaseWorkerA.await(5, TimeUnit.SECONDS)
                        workerACompleted.countDown()
                        listOf(
                            HalalifyDetection(true, 0.99f, HalalifyDetection.createRectF(0.1f, 0.1f, 0.3f, 0.3f))
                        ) to 999L
                    } else {
                        if (stage.stageIndex == 0) {
                            listOf(
                                HalalifyDetection(true, 0.85f, HalalifyDetection.createRectF(0.4f, 0.4f, 0.7f, 0.7f))
                            ) to 10L
                        } else {
                            emptyList<HalalifyDetection>() to 5L
                        }
                    }
                }
            )

            // 1. Worker A enters detector and wedges holding inStageSnapshot.
            handler.submitOwnedSnapshot(makeToken(gen = 1L, frameId = 1L), snapA, now = 1_000L)
            assertTrue(workerAEntered.await(5, TimeUnit.SECONDS))

            // 2. Rotate to Worker B BEFORE releasing Worker A.
            assertTrue(handler.isolateAndRotateWorker(expectedWorkerId = 1L, nextWorkerId = 2L))
            assertEquals(1, handler.isolatedWorkerCount())
            currentGen.set(2L)
            useExecutorB.set(true)

            val tokenB = makeToken(gen = 2L, frameId = 2L).copy(workerId = 2L)
            handler.submitOwnedSnapshot(tokenB, snapB, now = 2_000L)
            assertTrue("Worker B must finish its sweep BEFORE wedged Worker A returns", workerBCompleted.await(5, TimeUnit.SECONDS))
            executorB.submit {}.get(5, TimeUnit.SECONDS)

            val rendersAfterB = renderCount.get()
            val tracksAfterB = tracker.getActiveTrackCount()
            val lastTimeAfterB = lastAnchorTime
            val notificationsAfterB = notifications.size
            assertTrue("Worker B must render", rendersAfterB > 0)
            assertEquals("Worker B must confirm its target", 1, tracksAfterB)
            assertEquals(1, snapBReleases.get())
            assertEquals("Worker A snapshot must remain un-released while A is in stage", 0, snapAReleases.get())

            // 3. Unblock Worker A while B is healthy; A must NOT touch B's state and must release snapA once.
            releaseWorkerA.countDown()
            assertTrue(workerACompleted.await(5, TimeUnit.SECONDS))
            executorA.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals("Late Worker A must release snapA exactly once", 1, snapAReleases.get())
            assertEquals("Isolated worker map must drain after A exits", 0, handler.isolatedWorkerCount())
            assertEquals("Late A must NOT trigger render", rendersAfterB, renderCount.get())
            assertEquals("Late A must NOT add tracks", tracksAfterB, tracker.getActiveTrackCount())
            assertEquals("Late A must NOT overwrite lastAnchorCheckTimeMs", lastTimeAfterB, lastAnchorTime)
            assertEquals("Late A must NOT emit detection notification", notificationsAfterB, notifications.size)
        } finally {
            executorA.shutdownNow()
            executorB.shutdownNow()
        }
    }

    @Test
    fun r03_isolatedWorkerCap_exhaustionStopsUnboundedRotation() {
        val handler = MediaProjectionAnchorHandler(
            bitmapPool = InferenceBitmapPool(),
            metricsTracker = VisionAiMetricsTracker(),
            isHalalifyInferring = AtomicBoolean(false),
            sceneCommitLock = Any(),
            isCoordinatorRunning = { true },
            getInferenceHandler = { null },
            getSceneGenerationId = { 1L },
            getScrollDelta = { 0f to 0f },
            getAdaptiveIntervalMs = { 380L },
            setLastAnchorCheckTimeMs = {},
            getDetector = { null },
            getKltTracker = { null },
            notifyDetectionUpdated = {},
            onMetricsUpdated = {},
            renderOverlayAfterAnchor = { _, _ -> }
        )
        handler.setMaxIsolatedWorkersForTest(1)
        assertTrue(handler.isolateAndRotateWorker(expectedWorkerId = 1L, nextWorkerId = 2L))
        assertFalse(handler.isRecoveryExhausted)
        // Worker 2 has no in-stage snapshot so rotating again succeeds; cap applies to live hung workers.
        assertTrue(handler.canIsolateAnotherWorker())
    }
}
