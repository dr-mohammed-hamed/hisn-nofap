package com.drmohammed.antiporn.ai.service

import com.drmohammed.antiporn.ai.core.pipeline.VisionThermalGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionSweepSchedulerTest {

    private var clockMs = 1_000L

    private fun createToken(gen: Long = 1L, frameId: Long = 1L) = AiSceneSession.AiFrameRequestToken(
        sessionId = 1L,
        sceneGenerationId = gen,
        frameId = frameId,
        policyRevision = 1L,
        workerId = 1L,
        captureSource = AiSceneSession.CaptureSource.MEDIA_PROJECTION,
        displayId = 0,
        windowId = 1,
        targetPackage = "com.browser.first",
        sourceWidth = 416,
        sourceHeight = 924,
        windowBounds = AiSceneSession.SceneWindowBounds(0, 0, 416, 924),
        rotation = 0,
        capturedAtMs = clockMs,
        motionRevision = 0L
    )

    @Test
    fun planStages_portrait416x924_startsAtMiddle254ThenCovers0And508AndOverview() {
        val (stages, degraded) = ProjectionSweepScheduler.planStages(
            width = 416,
            height = 924,
            tileSize = 416,
            thermalTier = VisionThermalGovernor.ThermalTier.NORMAL,
            includeOverview = true
        )

        assertFalse(degraded)
        assertEquals(4, stages.size)
        assertEquals(ProjectionSweepScheduler.SweepStageKind.PRIORITY_SLICE, stages[0].kind)
        assertEquals(254, stages[0].offsetY)
        assertEquals(0, stages[1].offsetY)
        assertEquals(508, stages[2].offsetY)
        assertEquals(ProjectionSweepScheduler.SweepStageKind.OVERVIEW_FULL, stages[3].kind)
        assertTrue(stages[3].isOptional)
    }

    @Test
    fun planStages_landscape_slicesHorizontallyWithNoDuplicates() {
        val (stages, degraded) = ProjectionSweepScheduler.planStages(
            width = 924,
            height = 416,
            tileSize = 416,
            thermalTier = VisionThermalGovernor.ThermalTier.NORMAL,
            includeOverview = true
        )

        assertFalse(degraded)
        assertEquals(4, stages.size)
        assertEquals(254, stages[0].offsetX)
        assertEquals(0, stages[0].offsetY)
        assertEquals(0, stages[1].offsetX)
        assertEquals(508, stages[2].offsetX)
        assertEquals(ProjectionSweepScheduler.SweepStageKind.OVERVIEW_FULL, stages[3].kind)
    }

    @Test
    fun planStages_hotThrottled_dropsOptionalOverviewAndReportsDegraded() {
        val (stages, degraded) = ProjectionSweepScheduler.planStages(
            width = 416,
            height = 924,
            tileSize = 416,
            thermalTier = VisionThermalGovernor.ThermalTier.HOT_THROTTLED,
            includeOverview = true
        )

        assertTrue(degraded)
        assertTrue(stages.none { it.isOptional })
        assertEquals(3, stages.size)
    }

    @Test
    fun submit_newerFrameReplacesPendingWithoutCancellingInFlightSweep() {
        val scheduler = ProjectionSweepScheduler<String>(clockMs = { clockMs })
        val r1 = scheduler.submit(createToken(frameId = 1L), ProjectionSweepScheduler.SweepTrigger.SCENE_ENTRY, 416, 924, "snap1")
        assertTrue(r1.startedNow)

        val r2 = scheduler.submit(createToken(frameId = 2L), ProjectionSweepScheduler.SweepTrigger.NEW_FRAME, 416, 924, "snap2")
        assertTrue(r2.queuedAsPending)
        assertNull(r2.evictedPending)

        val r3 = scheduler.submit(createToken(frameId = 3L), ProjectionSweepScheduler.SweepTrigger.NEW_FRAME, 416, 924, "snap3")
        assertTrue(r3.queuedAsPending)
        assertEquals("snap2", r3.evictedPending?.payload)
        assertEquals("snap1", scheduler.currentActiveSweep()?.payload)
        assertEquals(1L, scheduler.metricsSnapshot().droppedPendingSnapshots)
    }

    @Test
    fun pollNextStage_completesAllStagesOnOwnedSnapshotWithoutNewFrames() {
        val scheduler = ProjectionSweepScheduler<String>(clockMs = { clockMs })
        val token = createToken(gen = 1L, frameId = 1L)
        scheduler.submit(token, ProjectionSweepScheduler.SweepTrigger.SCENE_ENTRY, 416, 924, "owned-snap")

        val visitedOffsets = mutableListOf<Int>()
        var finishedPayload: String? = null
        repeat(4) {
            val poll = scheduler.pollNextStage(isTokenCurrent = { it.sceneGenerationId == 1L })
            assertNotNull(poll)
            visitedOffsets.add(poll?.stage?.offsetY ?: -1)
            clockMs += 110L
            val done = scheduler.completeCurrentStage(stageDurationMs = 110L, nowMs = clockMs)
            if (done != null) {
                finishedPayload = done.payload
            }
        }

        assertEquals(listOf(254, 0, 508, 0), visitedOffsets)
        assertEquals("owned-snap", finishedPayload)
        assertNull(scheduler.pollNextStage(isTokenCurrent = { true }))
        assertEquals(1L, scheduler.metricsSnapshot().completedSweeps)
    }

    @Test
    fun resetForSceneChange_returnsHeldPayloadsAndIncrementsIncompleteCount() {
        val scheduler = ProjectionSweepScheduler<String>(clockMs = { clockMs })
        scheduler.submit(createToken(gen = 1L, frameId = 1L), ProjectionSweepScheduler.SweepTrigger.SCENE_ENTRY, 416, 924, "active")
        scheduler.submit(createToken(gen = 1L, frameId = 2L), ProjectionSweepScheduler.SweepTrigger.NEW_FRAME, 416, 924, "pending")

        val released = scheduler.resetForSceneChange()
        assertEquals("active", released.inFlight?.payload)
        assertEquals("pending", released.pending?.payload)
        assertFalse(scheduler.hasActiveSweep())
        assertFalse(scheduler.hasPendingSweep())
        assertEquals(1L, scheduler.metricsSnapshot().incompleteSweeps)
    }

    @Test
    fun scrollSettle_waits150msAfterLastMotionAndConsumesOnce() {
        val scheduler = ProjectionSweepScheduler<String>(defaultSettleDelayMs = 150L, clockMs = { clockMs })
        scheduler.onScrollMotionObserved(atMs = 1_000L)
        assertFalse(scheduler.isScrollSettleDue(nowMs = 1_100L))
        scheduler.onScrollMotionObserved(atMs = 1_120L)
        assertFalse(scheduler.isScrollSettleDue(nowMs = 1_200L))
        assertTrue(scheduler.consumeScrollSettle(nowMs = 1_270L))
        assertFalse(scheduler.consumeScrollSettle(nowMs = 1_400L))
    }

    @Test
    fun r04_scrollSettle_notConsumedUntilMatchingMotionRevisionAccepted() {
        val scheduler = ProjectionSweepScheduler<String>(defaultSettleDelayMs = 150L, clockMs = { clockMs })
        scheduler.onScrollMotionObserved(atMs = 1_000L, motionRevision = 5L)

        // Older snapshot (revision 4) must NOT consume settle for revision 5.
        assertFalse(scheduler.consumeScrollSettle(nowMs = 1_200L, acceptedMotionRevision = 4L))
        assertTrue(scheduler.hasPendingScrollSettle())
        assertTrue(scheduler.needsSnapshotForMotionRevision(5L))

        // Matching revision 5 consumes settle cleanly.
        scheduler.markMotionRevisionAccepted(5L)
        assertFalse(scheduler.hasPendingScrollSettle())
        assertFalse(scheduler.needsSnapshotForMotionRevision(5L))
    }
}
