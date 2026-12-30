package com.drmohammed.antiporn.ai.service

import android.graphics.Rect
import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.BitmapFrameActivityDetector
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropRect
import com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanSceneRegressionTest {
    private fun band(top: Float, bottom: Float) = HalalifyDetection.createRectF(0f, top, 1f, bottom)
    private val window = band(0f, 1f)
    private val tracker = KltOpticalFlowTracker()

    private fun inspect(id: Long, crops: List<RectF>, boxes: List<RectF> = emptyList()) {
        tracker.updateAnchorsCrossTile(
            detections = boxes, tileNormRect = window, frameWidth = 416, frameHeight = 924,
            timestampMs = id * 400L, isCleanSource = true, snapshotId = id,
            inspectedCropNormRects = crops
        )
    }

    @Test
    fun overlappingSlicesOfSameCleanFrameRetireTallStaleBox() {
        inspect(1, listOf(window), listOf(band(.1f, .9f)))
        assertTrue(tracker.hasActiveTracks())
        inspect(2, listOf(band(0f, .6f), band(.4f, 1f)))
        assertFalse(tracker.hasActiveTracks())
    }

    @Test
    fun overlapAndDifferentSnapshotsCannotManufactureCoverage() {
        inspect(1, listOf(window), listOf(band(.1f, .9f)))
        inspect(2, listOf(band(0f, .55f), band(.1f, .6f)))
        inspect(3, listOf(band(.4f, 1f)))
        assertTrue(tracker.hasActiveTracks())
    }

    @Test
    fun strictRequestsAnotherFreshFrameAfterFirstCleanMissEvenWithoutOpticalFlow() {
        tracker.protectionLevel = AiProtectionLevel.STRICT
        inspect(1, listOf(window), listOf(band(.1f, .9f)))
        inspect(2, listOf(window))
        assertTrue(tracker.hasActiveTracks())
        assertTrue(tracker.hasUnmatchedCleanTracks())
        inspect(3, listOf(window))
        assertFalse(tracker.hasActiveTracks())
    }

    @Test
    fun cutUsesCurrentFrameThenRechecksDetailWithoutResettingEveryVideoFrame() {
        val activity = BitmapFrameActivityDetector()
        val full = RoiCropRect(0, 0, 100, 200)
        val slices = listOf(full.copy(bottom = 120), full.copy(top = 80))
        val inspected = mutableListOf<RoiCropRect>()
        var generation = 1L
        var commits = 0
        val handler = CleanBitmapInferenceHandler(
            context = object : android.content.ContextWrapper(null) {},
            metricsTracker = VisionAiMetricsTracker(), onMetricsUpdated = {}, notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = { commits++ }, physicalScreenSizeProvider = { 100 to 200 },
            activityDetector = activity, nowElapsedMsProvider = { 1000L },
            onCleanSceneCut = { previous ->
                assertEquals(generation, previous)
                ++generation
            }
        )
        fun scan(time: Long, color: Int) {
            inspected.clear()
            handler.runAtomicPipeline(
                100, 200, Rect().apply { right = 100; bottom = 200 }, generation, time,
                0f, 0f, 100, 200, 380L, { true }, { it == generation }, tracker, false, 2,
                evaluateActivity = { activity.evaluate(IntArray(20000) { color }, 100, 200, time) },
                extractRois = { RoiFilterResult(slices, false, false, 2) },
                detectCrop = { inspected.add(it); emptyList() },
                computeCropDHash = { 123L }
            )
        }
        scan(1000, 0)
        assertEquals(slices, inspected)
        scan(1400, 0xffffff)
        assertEquals(listOf(full), inspected)
        assertEquals(2, commits)
        scan(1800, 0xffffff)
        assertEquals(slices, inspected)
        scan(2200, 0)
        assertEquals(listOf(full, RoiCropRect(0, 50, 100, 150)), inspected)
        assertEquals(2L, generation)
        scan(2600, 0)
        scan(3000, 0xffffff)
        assertEquals(3L, generation)
    }

    @Test
    fun firstVerifiedCaptureStillGetsOneBoundedCurtainAfterSlowStartup() {
        var now = 100L
        val delays = mutableListOf<Long>()
        val controller = PrecautionaryCoverController(
            clockMs = { now }, scheduleTimeout = { delay, _, _ -> delays.add(delay) }
        )
        fun enter(verified: Boolean) = controller.onSceneTransition(
            4L, listOf(PrecautionaryCoverController.CoverRect(0f, .1f, 1f, .9f)),
            AiProtectionLevel.MAXIMUM, PrecautionaryCoverController.CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = verified, isScannerRunning = true, isOverlayAvailable = true
        )
        assertFalse(enter(false).runtimeStatus.isCurtainActive)
        now += 1_200L
        assertTrue(enter(true).runtimeStatus.isCurtainActive)
        assertEquals(listOf(800L), delays)
        controller.onScanCompleted(4L, emptyList())
        assertFalse(enter(true).runtimeStatus.isCurtainActive)
    }
}
