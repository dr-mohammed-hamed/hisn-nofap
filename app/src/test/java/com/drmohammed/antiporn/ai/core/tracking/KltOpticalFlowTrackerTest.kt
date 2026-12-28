package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.roundToInt

class KltOpticalFlowTrackerTest {

    private lateinit var tracker: KltOpticalFlowTracker

    @Before
    fun setUp() {
        tracker = KltOpticalFlowTracker(
            windowRadius = 3,
            maxIterations = 4,
            minDeterminant = 0.5f,
            maxResidual = 40.0f,
            convergenceEpsilon = 0.01f,
            minInliers = 3,
            anchorIouThreshold = 0.3f,
            anchorSmoothingAlpha = 0.75f,
            maxTtlMs = 500L
        )
    }

    @Test
    fun testTrackedModestyBox_propertiesAndDefaults() {
        val box = TrackedModestyBox(
            id = 42,
            boundingBox = TrackedModestyBox.createRectF(0.1f, 0.2f, 0.5f, 0.6f),
            rawBoundingBox = TrackedModestyBox.createRectF(100f, 200f, 500f, 600f),
            confidence = 0.85f,
            validInliers = 20,
            ageFrames = 2,
            lastAnchorTimestampMs = 1000L,
            isFemale = true
        )

        assertEquals(42, box.id)
        assertEquals(0.1f, box.boundingBox.left, 0.001f)
        assertEquals(0.5f, box.boundingBox.right, 0.001f)
        assertEquals(100f, box.rawBoundingBox.left, 0.001f)
        assertEquals(0.85f, box.confidence, 0.001f)
        assertEquals(20, box.validInliers)
        assertEquals(2, box.ageFrames)
        assertEquals(1000L, box.lastAnchorTimestampMs)
        assertTrue(box.isFemale)
        assertFalse(box.wasMatchedInCurrentAnchor)
    }

    @Test
    fun testTrackedModestyBox_withSafetyPadding() {
        val box = TrackedModestyBox(
            id = 1,
            boundingBox = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.4f, 0.4f), // width=0.2, height=0.2
            rawBoundingBox = TrackedModestyBox.createRectF(20f, 20f, 40f, 40f),
            confidence = 1.0f,
            validInliers = 25,
            ageFrames = 0,
            lastAnchorTimestampMs = 500L
        )

        // Default padding ratio = 0.125f (12.5%) -> padX = 0.025f, padY = 0.025f
        val padded = box.withSafetyPadding(0.125f)
        assertEquals(0.175f, padded.left, 0.001f)
        assertEquals(0.175f, padded.top, 0.001f)
        assertEquals(0.425f, padded.right, 0.001f)
        assertEquals(0.425f, padded.bottom, 0.001f)

        // Zero-allocation reusable outRect
        val reusableOut = RectF()
        val result = box.withSafetyPadding(0.125f, reusableOut)
        assertTrue(result === reusableOut)
        assertEquals(0.175f, reusableOut.left, 0.001f)

        // Clamping at boundary [0, 1]
        val edgeBox = TrackedModestyBox(
            id = 2,
            boundingBox = TrackedModestyBox.createRectF(0.05f, 0.05f, 0.95f, 0.95f),
            rawBoundingBox = TrackedModestyBox.createRectF(5f, 5f, 95f, 95f),
            confidence = 1.0f,
            validInliers = 25,
            ageFrames = 0,
            lastAnchorTimestampMs = 500L
        )
        val clampedPadded = edgeBox.withSafetyPadding(0.125f)
        assertEquals(0.0f, clampedPadded.left, 0.001f)
        assertEquals(0.0f, clampedPadded.top, 0.001f)
        assertEquals(1.0f, clampedPadded.right, 0.001f)
        assertEquals(1.0f, clampedPadded.bottom, 0.001f)
    }

    @Test
    fun testTrackedModestyBox_toPixelRectAndIsExpired() {
        val box = TrackedModestyBox(
            id = 1,
            boundingBox = TrackedModestyBox.createRectF(0.1f, 0.2f, 0.5f, 0.6f),
            rawBoundingBox = TrackedModestyBox.createRectF(0f, 0f, 0f, 0f),
            confidence = 1.0f,
            validInliers = 25,
            ageFrames = 0,
            lastAnchorTimestampMs = 1000L
        )

        val pixelRect = box.toPixelRect(1000, 2000)
        assertEquals(100f, pixelRect.left, 0.001f)
        assertEquals(400f, pixelRect.top, 0.001f)
        assertEquals(500f, pixelRect.right, 0.001f)
        assertEquals(1200f, pixelRect.bottom, 0.001f)

        assertFalse(box.isExpired(currentTimestampMs = 1400L, maxTtlMs = 500L))
        assertTrue(box.isExpired(currentTimestampMs = 1600L, maxTtlMs = 500L))
    }

    @Test
    fun testTracker_initialStateAndFlush() {
        assertFalse(tracker.hasActiveTracks())
        assertEquals(0, tracker.getActiveTrackCount())
        assertEquals(0, tracker.getActiveTracks().size)

        // Adding an anchor
        val det = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)
        tracker.initOrUpdateAnchors(listOf(det), 100, 100, 1000L)

        assertTrue(tracker.hasActiveTracks())
        assertEquals(1, tracker.getActiveTrackCount())

        tracker.flush()
        assertFalse(tracker.hasActiveTracks())
        assertEquals(0, tracker.getActiveTrackCount())
    }

    @Test
    fun testTracker_initOrUpdateAnchors_associationAndSmoothing() {
        val initialDet = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.5f, 0.5f)
        tracker.initOrUpdateAnchors(listOf(initialDet), 100, 100, 1000L)

        assertEquals(1, tracker.getActiveTrackCount())
        val firstTrack = tracker.getActiveTracks()[0]
        assertEquals(1, firstTrack.id)
        assertEquals(0.2f, firstTrack.boundingBox.left, 0.001f)
        assertEquals(1000L, firstTrack.lastAnchorTimestampMs)

        // Second anchor matching existing track (IoU >= 0.3)
        // Moved slightly to 0.22, 0.22, 0.52, 0.52
        val movedDet = TrackedModestyBox.createRectF(0.24f, 0.24f, 0.54f, 0.54f)
        tracker.initOrUpdateAnchors(listOf(movedDet), 100, 100, 1100L)

        // Should NOT create new track, but update existing track 1
        assertEquals(1, tracker.getActiveTrackCount())
        val updatedTrack = tracker.getActiveTracks()[0]
        assertEquals(1, updatedTrack.id)
        assertEquals(1100L, updatedTrack.lastAnchorTimestampMs)
        assertEquals(0, updatedTrack.ageFrames)

        // Residual smoothing check: alpha = 0.75
        // expected left = 0.75 * 0.24 + 0.25 * 0.20 = 0.18 + 0.05 = 0.23
        assertEquals(0.23f, updatedTrack.boundingBox.left, 0.005f)
    }

    @Test
    fun testTracker_initOrUpdateAnchors_spawnsNewAndRetainsUntilCleanAbsence() {
        val det1 = TrackedModestyBox.createRectF(0.1f, 0.1f, 0.3f, 0.3f)
        tracker.initOrUpdateAnchors(listOf(det1), 100, 100, 1000L)
        assertEquals(1, tracker.getActiveTrackCount())

        // At time 1200L, detection 2 arrives in a completely disjoint region (IoU = 0)
        val det2 = TrackedModestyBox.createRectF(0.7f, 0.7f, 0.9f, 0.9f)
        tracker.initOrUpdateAnchors(listOf(det1, det2), 100, 100, 1200L)
        assertEquals(2, tracker.getActiveTrackCount())

        // Without clean-negative coverage, TTL expiry alone must NOT drop confirmed det1.
        tracker.initOrUpdateAnchors(listOf(det2), 100, 100, 1800L)
        assertEquals(2, tracker.getActiveTrackCount())

        // Once a clean full-frame scan confirms det1's absence (>= 80% coverage), det1 is evicted.
        val fullTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(det2),
            tileNormRect = fullTile,
            frameWidth = 100,
            frameHeight = 100,
            timestampMs = 1900L,
            isCleanSource = true,
            snapshotId = 2L
        )
        assertEquals(1, tracker.getActiveTrackCount())
        assertEquals(2, tracker.getActiveTracks()[0].id)
    }

    @Test
    fun testTracker_initOrUpdateAnchorsFromHalalify() {
        val detection = HalalifyDetection(
            isFemale = true,
            confidence = 0.95f,
            boundingBox = TrackedModestyBox.createRectF(0.15f, 0.15f, 0.45f, 0.45f)
        )

        tracker.initOrUpdateAnchorsFromHalalify(listOf(detection), 200, 200, 1000L)
        assertEquals(1, tracker.getActiveTrackCount())
        val track = tracker.getActiveTracks()[0]
        assertTrue(track.isFemale)
        assertEquals(0.15f, track.boundingBox.left, 0.001f)
    }

    @Test
    fun testTracker_update_withSyntheticMotion() {
        val width = 128
        val height = 128
        val rowStride = width * 4
        val pixelStride = 4

        // Frame 1: Create a textured square in the center (40..88, 40..88)
        val frame1 = createSyntheticRgbaBuffer(width, height, patchX = 40, patchY = 40, patchSize = 48)

        // Initialize anchor covering the textured patch
        val normDet = TrackedModestyBox.createRectF(
            40f / width,
            40f / height,
            88f / width,
            88f / height
        )
        tracker.initOrUpdateAnchors(listOf(normDet), width, height, 1000L)

        // First update: extracts luma, initializes prevLuma
        val result1 = tracker.update(
            rawBuffer = frame1,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            timestampMs = 1000L
        )
        assertEquals(1, result1.size)
        assertEquals(40f, result1[0].rawBoundingBox.left, 0.01f)

        // Frame 2: Shift the textured patch by (+3, +3) pixels to (43, 43)
        val frame2 = createSyntheticRgbaBuffer(width, height, patchX = 43, patchY = 43, patchSize = 48)

        val result2 = tracker.update(
            rawBuffer = frame2,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            timestampMs = 1016L // ~60 FPS (16ms later)
        )

        assertEquals(1, result2.size)
        val trackedBox = result2[0]

        // Check that optical flow tracked the movement in the positive X and Y direction!
        assertTrue("Tracked left should move right towards 43 (got ${trackedBox.rawBoundingBox.left})",
            trackedBox.rawBoundingBox.left > 41f)
        assertTrue("Tracked top should move down towards 43 (got ${trackedBox.rawBoundingBox.top})",
            trackedBox.rawBoundingBox.top > 41f)

        // Check high confidence and valid inliers
        assertTrue("Valid inliers should be high (got ${trackedBox.validInliers})",
            trackedBox.validInliers >= 5)
        assertTrue("Confidence should be high (got ${trackedBox.confidence})",
            trackedBox.confidence >= 0.2f)
    }

    /**
     * إنشاء مخزن RGBA تركيبي يحتوي على نمط متدرج ناعم ومستمر لاختبار الـ Optical Flow.
     */
    private fun createSyntheticRgbaBuffer(
        width: Int,
        height: Int,
        patchX: Int,
        patchY: Int,
        patchSize: Int
    ): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val inPatch = x in patchX until (patchX + patchSize) && y in patchY until (patchY + patchSize)
                val intensity: Int = if (inPatch) {
                    val px = (x - patchX).toDouble()
                    val py = (y - patchY).toDouble()
                    // نمط جيبي ناعم وغني بالتدرجات لضمان وجود مشتقات مكانية واضحة ومستمرة
                    val v = 128.0 + 45.0 * kotlin.math.sin(px * 0.25) + 45.0 * kotlin.math.cos(py * 0.25)
                    v.roundToInt().coerceIn(0, 255)
                } else {
                    128 // خلفية محايدة
                }

                buffer.put(intensity.toByte()) // R
                buffer.put(intensity.toByte()) // G
                buffer.put(intensity.toByte()) // B
                buffer.put(255.toByte())       // A
            }
        }
        buffer.rewind()
        return buffer
    }

    @Test
    fun testTracker_getActiveTracks_defensiveCopyIsolation() {
        val det = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)
        tracker.initOrUpdateAnchors(listOf(det), 100, 100, 1000L)

        val tracksCopy1 = tracker.getActiveTracks()
        assertEquals(1, tracksCopy1.size)

        // Mutate the returned RectF
        tracksCopy1[0].boundingBox.left = 0.99f
        tracksCopy1[0].rawBoundingBox.left = 999f

        // A second read should have original values, untouched by the external mutation
        val tracksCopy2 = tracker.getActiveTracks()
        assertEquals(0.2f, tracksCopy2[0].boundingBox.left, 0.001f)
        assertEquals(20f, tracksCopy2[0].rawBoundingBox.left, 0.001f)
    }

    @Test
    fun testTracker_getPaddedBoxes() {
        // Empty state
        assertTrue(tracker.getPaddedBoxes().isEmpty())

        val det = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.4f, 0.4f)
        tracker.initOrUpdateAnchors(listOf(det), 100, 100, 1000L)

        // Default padding ratio 0.125f: width=0.2, pad=0.025 -> [0.175, 0.175, 0.425, 0.425]
        val padded = tracker.getPaddedBoxes()
        assertEquals(1, padded.size)
        assertEquals(0.175f, padded[0].left, 0.001f)
        assertEquals(0.175f, padded[0].top, 0.001f)
        assertEquals(0.425f, padded[0].right, 0.001f)
        assertEquals(0.425f, padded[0].bottom, 0.001f)

        // Custom padding ratio 0.25f: width=0.2, pad=0.05 -> [0.15, 0.15, 0.45, 0.45]
        val customPadded = tracker.getPaddedBoxes(0.25f)
        assertEquals(1, customPadded.size)
        assertEquals(0.15f, customPadded[0].left, 0.001f)
        assertEquals(0.45f, customPadded[0].right, 0.001f)
    }

    @Test
    fun testKltSolver_nanResilience() {
        val solver = KltSolver(
            windowRadius = 3,
            maxIterations = 4,
            minDeterminant = 1.0f,
            maxResidual = 30.0f,
            convergenceEpsilon = 0.01f,
            numPyramidLevels = 2
        )
        val dummyLuma = ByteArray(100 * 100)
        val outDelta = FloatArray(2)

        // Test with NaN ptX, ptY, initVx, initVy
        assertFalse(solver.trackPointLK(dummyLuma, dummyLuma, 100, 100, Float.NaN, 50f, 0f, 0f, outDelta))
        assertFalse(solver.trackPointLK(dummyLuma, dummyLuma, 100, 100, 50f, Float.NaN, 0f, 0f, outDelta))
        assertFalse(solver.trackPointLK(dummyLuma, dummyLuma, 100, 100, 50f, 50f, Float.NaN, 0f, outDelta))
        assertFalse(solver.trackPointLK(dummyLuma, dummyLuma, 100, 100, 50f, 50f, 0f, Float.NaN, outDelta))
    }

    @Test
    fun testSpatialMerge_fullBodyCrossTile() {
        // Two boxes split across tiles with vertical overlap/touching
        val boxTop = TrackedModestyBox.createRectF(0.30f, 0.10f, 0.70f, 0.45f)
        val boxBottom = TrackedModestyBox.createRectF(0.31f, 0.44f, 0.69f, 0.85f)

        val merged = KltMathHelper.mergeBoxesSpatially(listOf(boxTop, boxBottom), 0.05f)
        assertEquals("Should merge into a single unified full-body box", 1, merged.size)
        val unified = merged[0]
        assertEquals(0.30f, unified.left, 0.01f)
        assertEquals(0.10f, unified.top, 0.01f)
        assertEquals(0.70f, unified.right, 0.01f)
        assertEquals(0.85f, unified.bottom, 0.01f)
    }

    @Test
    fun testContainmentAwarePruning_preservesFullBodyTrackOnPartialTile() {
        // Initialize an active track covering y = 0.10 to 0.85 (75% screen height)
        val fullBody = TrackedModestyBox.createRectF(0.3f, 0.10f, 0.7f, 0.85f)
        tracker.initOrUpdateAnchors(listOf(fullBody), 1000, 2000, 1000L)

        val initialTracks = tracker.getActiveTracks()
        assertEquals(1, initialTracks.size)
        val trackId = initialTracks[0].id

        // Slicing check: Top tile covering y = 0.0 to 0.40 (only covers ~40% of the track)
        val topTileRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 0.40f)
        // Top tile detects nothing (empty list)
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = topTileRect,
            frameWidth = 1000,
            frameHeight = 2000,
            timestampMs = 1200L
        )

        // Track MUST NOT be pruned because tileCoverage < 80%
        val tracksAfterTopTile = tracker.getActiveTracks()
        assertEquals("Track should still be active and preserved!", 1, tracksAfterTopTile.size)
        assertEquals(trackId, tracksAfterTopTile[0].id)
        assertEquals("Age frames should NOT have increased because coverage < 80%", 0, tracksAfterTopTile[0].ageFrames)
    }

    private fun createSyntheticScrollingRgbaBuffer(
        width: Int,
        height: Int,
        scrollOffsetY: Int
    ): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
        for (y in 0 until height) {
            val effY = y - scrollOffsetY
            for (x in 0 until width) {
                // Low spatial frequency pattern to prevent periodic phase wrap-around
                val v = 128.0 + 45.0 * kotlin.math.sin(x * 0.01) + 50.0 * kotlin.math.cos(effY * 0.008)
                val intensity = v.roundToInt().coerceIn(0, 255)
                buffer.put(intensity.toByte())
                buffer.put(intensity.toByte())
                buffer.put(intensity.toByte())
                buffer.put(255.toByte())
            }
        }
        buffer.rewind()
        return buffer
    }

    @Test
    fun testFlingTracking_fiveLevelPyramidCapturesLargeDisplacement() {
        val width = 416
        val height = 924
        val startY = 200
        val displacementY = 80 // 80 px/frame rapid fling

        val prevBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = 0)
        val currBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = displacementY)

        // Initialize anchor at previous position
        val initialBox = TrackedModestyBox.createRectF(
            160f / width,
            startY.toFloat() / height,
            240f / width,
            (startY + 80).toFloat() / height
        )
        tracker.initOrUpdateAnchors(listOf(initialBox), width, height, 1000L)

        // Run update on frame 1 (establishes prev luma pyramid)
        val plane1 = prevBuffer.duplicate()
        tracker.update(plane1, width, height, width * 4, 4, 1016L)

        // Run update on frame 2 (with 80px shift)
        val plane2 = currBuffer.duplicate()
        val tracked = tracker.update(plane2, width, height, width * 4, 4, 1032L)

        assertEquals(1, tracked.size)
        val box = tracked[0]
        val measuredDeltaY = box.rawBoundingBox.top - startY

        // 5-level pyramid captures large displacements accurately (> 85% of actual 80px)
        assertTrue(
            "Measured displacement should capture large fling (expected ~80px, got $measuredDeltaY px)",
            measuredDeltaY >= 68f
        )
    }

    @Test
    fun testMixedMotion_topVideoStatic_bottomCommentsScroll() {
        val width = 416
        val height = 924

        fun createMixedMotionBuffer(scrollOffsetY: Int): ByteBuffer {
            val buffer = ByteBuffer.allocateDirect(width * height * 4)
            for (y in 0 until height) {
                val isBottomHalf = y >= 500
                val effY = if (isBottomHalf) y - scrollOffsetY else y
                for (x in 0 until width) {
                    val v = 128.0 + 45.0 * kotlin.math.sin(x * 0.05) + 45.0 * kotlin.math.cos(effY * 0.05)
                    val intensity = v.roundToInt().coerceIn(0, 255)
                    buffer.put(intensity.toByte())
                    buffer.put(intensity.toByte())
                    buffer.put(intensity.toByte())
                    buffer.put(255.toByte())
                }
            }
            buffer.rewind()
            return buffer
        }

        val prevBuffer = createMixedMotionBuffer(scrollOffsetY = 0)
        val currBuffer = createMixedMotionBuffer(scrollOffsetY = 30)

        // Box anchored in the top half (video area) at y = 150..250
        val topVideoBox = TrackedModestyBox.createRectF(
            150f / width,
            150f / height,
            250f / width,
            250f / height
        )
        tracker.initOrUpdateAnchors(listOf(topVideoBox), width, height, 1000L)

        // Frame 1
        tracker.update(prevBuffer.duplicate(), width, height, width * 4, 4, 1016L)

        // Frame 2 (where bottom comments scrolled 30px, but top video is static)
        val tracked = tracker.update(currBuffer.duplicate(), width, height, width * 4, 4, 1032L)

        assertEquals(1, tracked.size)
        val box = tracked[0]
        val topBoxShiftY = kotlin.math.abs(box.rawBoundingBox.top - 150f)

        // Local Neighborhood Flow guarantees top box does NOT get dragged by bottom comments
        assertTrue(
            "Top video box should remain static despite bottom comments scrolling (got shift: $topBoxShiftY px)",
            topBoxShiftY <= 1.5f
        )
    }

    @Test
    fun testSpatialMerge_duringAnchorUpdate_preservesMatchedFlagsAndPreventsIndexOutOfBounds() {
        val boxA = TrackedModestyBox.createRectF(0.30f, 0.10f, 0.70f, 0.40f)
        val boxB = TrackedModestyBox.createRectF(0.30f, 0.38f, 0.70f, 0.70f)

        // Initial anchor creates tracks that merge spatially
        tracker.initOrUpdateAnchors(listOf(boxA, boxB), 1000, 1000, 1000L)
        assertEquals(1, tracker.getActiveTrackCount())

        // Update with cross-tile to trigger containment-aware latch (section 4)
        val coveringTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(boxA),
            tileNormRect = coveringTile,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1100L
        )

        assertEquals(1, tracker.getActiveTrackCount())
        val track = tracker.getActiveTracks()[0]
        assertTrue("Track was matched in anchor", track.wasMatchedInCurrentAnchor)
    }

    @Test
    fun testGetPaddedBoxes_returnsDeepCopiesIsolatedFromTracker() {
        val box = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)
        tracker.initOrUpdateAnchors(listOf(box), 100, 100, 1000L)

        val padded1 = tracker.getPaddedBoxes()
        assertEquals(1, padded1.size)
        val originalLeft = padded1[0].left

        // Mutate the returned RectF
        padded1[0].left = 0.999f

        // Next call to getPaddedBoxes must be completely unaffected
        val padded2 = tracker.getPaddedBoxes()
        assertEquals(originalLeft, padded2[0].left, 0.001f)
    }

    @Test
    fun testCrossTileAnchorUpdate_tileEdgeEmaClippingGuard() {
        // Track initially covering top 0.10f to bottom 0.85f, left 0.15f to right 0.85f
        val initialTrack = TrackedModestyBox.createRectF(0.15f, 0.10f, 0.85f, 0.85f)
        tracker.initOrUpdateAnchors(listOf(initialTrack), 1000, 1000, 1000L)
        assertEquals(1, tracker.getActiveTrackCount())

        // Sub-tile covers [0.20f, 0.20f, 0.80f, 0.80f]
        val tileRect = TrackedModestyBox.createRectF(0.20f, 0.20f, 0.80f, 0.80f)

        // Detection inside this sub-tile is clipped exactly at all 4 tile borders [0.20f, 0.20f, 0.80f, 0.80f]
        val clippedDetection = TrackedModestyBox.createRectF(0.20f, 0.20f, 0.80f, 0.80f)

        tracker.updateAnchorsCrossTile(
            detections = listOf(clippedDetection),
            tileNormRect = tileRect,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1050L
        )

        assertEquals(1, tracker.getActiveTrackCount())
        val updatedTrack = tracker.getActiveTracks()[0]

        // Boundary clipping guard must preserve the original track boundaries that extend beyond the tile
        // Top must NOT be pulled down from 0.10f to 0.20f
        assertEquals("Top boundary must be preserved without clipping", 0.10f, updatedTrack.boundingBox.top, 0.001f)
        // Bottom must NOT be pulled up from 0.85f to 0.80f
        assertEquals("Bottom boundary must be preserved without clipping", 0.85f, updatedTrack.boundingBox.bottom, 0.001f)
        // Left must NOT be pulled right from 0.15f to 0.20f
        assertEquals("Left boundary must be preserved without clipping", 0.15f, updatedTrack.boundingBox.left, 0.001f)
        // Right must NOT be pulled left from 0.85f to 0.80f
        assertEquals("Right boundary must be preserved without clipping", 0.85f, updatedTrack.boundingBox.right, 0.001f)
    }

    @Test
    fun testLargeBoxScrollTracking_fallsBackToGlobalScrollWhenLocalBgPointsInsufficient() {
        val width = 416
        val height = 924
        val displacementY = 40 // 40 px scroll displacement

        val prevBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = 0)
        val currBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = displacementY)

        // Large box covering almost the entire center (x: 5%..95%, y: 15%..85%)
        // This causes local background points in the track's vertical band to be inside the box (localBgCount < 3)
        val largeBox = TrackedModestyBox.createRectF(
            0.05f,
            150f / height,
            0.95f,
            750f / height
        )
        tracker.initOrUpdateAnchors(listOf(largeBox), width, height, 1000L)

        // Frame 1
        tracker.update(prevBuffer.duplicate(), width, height, width * 4, 4, 1016L)

        // Frame 2 with 40px scroll
        val tracked = tracker.update(currBuffer.duplicate(), width, height, width * 4, 4, 1032L)

        assertEquals(1, tracked.size)
        val box = tracked[0]
        val measuredDeltaY = box.rawBoundingBox.top - 150f

        // When localBgCount < 3, tracker must fall back to global scroll and move with the page
        assertTrue(
            "Large box should track global scroll motion (expected ~40px, got $measuredDeltaY px)",
            measuredDeltaY >= 30f
        )
    }

    @Test
    fun testCleanSourceNewTrack_bornMatchedWithZeroAgeAndCompactedImmediatelyWhenKilled() {
        val fullTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        val box = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)

        // Newly detected track on clean source must start with ageFrames = 0 and wasMatchedInCurrentAnchor = true
        tracker.updateAnchorsCrossTile(
            detections = listOf(box),
            tileNormRect = fullTile,
            frameWidth = 1080,
            frameHeight = 2400,
            timestampMs = 1000L,
            isCleanSource = true
        )
        assertEquals(1, tracker.getActiveTrackCount())
        val initial = tracker.getActiveTracks()[0]
        assertEquals("Brand-new clean track must NOT be aged in its creation frame", 0, initial.ageFrames)
        assertTrue(initial.wasMatchedInCurrentAnchor)
        assertFalse(tracker.hasUnmatchedCleanTracks())

        // Miss #1 on clean full-frame -> ageFrames becomes 2, confidence = 0f, compacted immediately (no 3.7s zombie!)
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = fullTile,
            frameWidth = 1080,
            frameHeight = 2400,
            timestampMs = 1380L,
            isCleanSource = true
        )
        assertEquals("Dead confidence=0f track must be removed after 1 clean full-frame miss", 0, tracker.getActiveTrackCount())
        assertFalse(tracker.hasUnmatchedCleanTracks())
    }

    @Test
    fun testRenewHealthyTrackTimestamps_preventsTtlExpiryOnStaticScreens() {
        val fullTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        val box = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(box),
            tileNormRect = fullTile,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1000L,
            isCleanSource = true
        )

        // Renew during static skip at T=3000 (well beyond initial T=1000 + maxTtlMs=500)
        tracker.renewHealthyTrackTimestamps(3000L)
        assertEquals(3000L, tracker.getActiveTracks()[0].lastAnchorTimestampMs)

        // Track stays alive on subsequent hit at T=3400 (400ms <= 500ms after renewal)
        tracker.updateAnchorsCrossTile(
            detections = listOf(box),
            tileNormRect = fullTile,
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 3400L,
            isCleanSource = true
        )
        assertEquals(1, tracker.getActiveTrackCount())
    }

    @Test
    fun testUpdateAnchorsCrossTile_preservesVirtualPyramidDimensionsForRawBox() {
        val virtualW = 416
        val virtualH = 924
        val buf = createSyntheticScrollingRgbaBuffer(virtualW, virtualH, scrollOffsetY = 0)
        val box = TrackedModestyBox.createRectF(0.5f, 0.5f, 0.8f, 0.8f)

        // Prime KLT pyramid at virtual 416x924
        tracker.initOrUpdateAnchors(listOf(box), virtualW, virtualH, 1000L)
        tracker.update(buf.duplicate(), virtualW, virtualH, virtualW * 4, 4, 1016L)

        // Even if an anchor call supplies physical 1080x2400 dimensions, rawBoundingBox must stay in 416x924 space
        tracker.updateAnchorsCrossTile(
            detections = listOf(box),
            tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f),
            frameWidth = 1080,
            frameHeight = 2400,
            timestampMs = 1400L,
            isCleanSource = true
        )
        val raw = tracker.getActiveTracks()[0].rawBoundingBox
        assertEquals(0.5f * virtualW, raw.left, 2f)
        assertEquals(0.5f * virtualH, raw.top, 2f)
        assertEquals(0.8f * virtualW, raw.right, 2f)
        assertEquals(0.8f * virtualH, raw.bottom, 2f)
    }

    @Test
    fun testTwoTierEntryHysteresis_borderlineRequiresSecondConfirmation_highConfInstant() {
        val fullTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        val borderlineBox = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.5f, 0.5f)
        val highConfBox = TrackedModestyBox.createRectF(0.6f, 0.6f, 0.9f, 0.9f)

        // Frame 1: borderline (0.42 < 0.55) enters pending only; high-conf (0.72 >= 0.55) confirms immediately
        tracker.updateAnchorsCrossTile(
            detections = listOf(borderlineBox, highConfBox),
            tileNormRect = fullTile,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1000L,
            isCleanSource = true,
            confidences = listOf(0.42f, 0.72f)
        )
        assertEquals(1, tracker.getActiveTrackCount())
        assertEquals(0.6f, tracker.getActiveTracks()[0].boundingBox.left, 0.01f)

        // Frame 2 within 1500ms: borderline appears again with IoU >= 0.20 -> promoted to active track!
        val confirmedBorderline = TrackedModestyBox.createRectF(0.22f, 0.22f, 0.52f, 0.52f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(confirmedBorderline, highConfBox),
            tileNormRect = fullTile,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1380L,
            isCleanSource = true,
            confidences = listOf(0.41f, 0.75f)
        )
        assertEquals(2, tracker.getActiveTrackCount())
    }

    @Test
    fun testCleanSourceAnchorUpdate_snapsWithoutEmaLag() {
        val fullTile = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        val box1 = TrackedModestyBox.createRectF(0.20f, 0.20f, 0.50f, 0.50f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(box1),
            tileNormRect = fullTile,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1000L,
            isCleanSource = true
        )

        val box2 = TrackedModestyBox.createRectF(0.26f, 0.26f, 0.56f, 0.56f)
        tracker.updateAnchorsCrossTile(
            detections = listOf(box2),
            tileNormRect = fullTile,
            frameWidth = 1000,
            frameHeight = 1000,
            timestampMs = 1100L,
            isCleanSource = true
        )

        val updated = tracker.getActiveTracks()[0].boundingBox
        assertEquals(0.26f, updated.left, 0.001f)
        assertEquals(0.26f, updated.top, 0.001f)
    }

    @Test
    fun testKltMathHelper_canMergeSpatially_requires070OverlapToAvoidMergingAdjacentPeople() {
        val a = TrackedModestyBox.createRectF(0.20f, 0.10f, 0.50f, 0.30f) // width = 0.30
        // Horizontal overlap 0.20 / 0.30 = 0.667 (< 0.70): kept separate to avoid merging distinct people.
        val bModest = TrackedModestyBox.createRectF(0.30f, 0.34f, 0.60f, 0.54f)
        assertFalse(KltMathHelper.canMergeSpatially(a, bModest, maxGapNorm = 0.05f))

        // Horizontal overlap 0.22 / 0.30 = 0.733 (>= 0.70), vertical gap = 0.04 (<= maxGapNorm 0.05): merged.
        val bAligned = TrackedModestyBox.createRectF(0.28f, 0.34f, 0.58f, 0.54f)
        assertTrue(KltMathHelper.canMergeSpatially(a, bAligned, maxGapNorm = 0.05f))
    }

    @Test
    fun testAnchorSmoothing_rawLeftAbove0999_doesNotThrowIllegalArgumentException() {
        val det1 = TrackedModestyBox.createRectF(0.9995f, 0.9995f, 1.0f, 1.0f)
        tracker.initOrUpdateAnchors(listOf(det1), 1000, 1000, 1000L)
        assertEquals(1, tracker.getActiveTrackCount())

        // High-IoU match near the far edge where smoothed rawLeft/rawTop > 0.999f.
        val det2 = TrackedModestyBox.createRectF(0.9996f, 0.9996f, 1.0f, 1.0f)
        tracker.initOrUpdateAnchors(listOf(det2), 1000, 1000, 1100L)

        assertEquals(1, tracker.getActiveTrackCount())
        val box = tracker.getActiveTracks()[0].boundingBox
        assertTrue("left must be clamped to <= 0.999f (got ${box.left})", box.left in 0f..0.999f)
        assertTrue("top must be clamped to <= 0.999f (got ${box.top})", box.top in 0f..0.999f)
        assertTrue("right must be > left and <= 1f (got ${box.right})", box.right > box.left && box.right <= 1f)
        assertTrue("bottom must be > top and <= 1f (got ${box.bottom})", box.bottom > box.top && box.bottom <= 1f)
    }

    @Test
    fun testUpdate_tinyBufferUnder4Px_returnsDefensiveCopyWithoutCrashing() {
        val det = TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)
        tracker.initOrUpdateAnchors(listOf(det), 100, 100, 1000L)

        val tinyBuf = ByteBuffer.allocateDirect(4)
        val returned = tracker.update(tinyBuf, 1, 1, 4, 4, 1016L)
        assertEquals(1, returned.size)
        returned[0].boundingBox.left = 0.95f
        assertEquals(0.2f, tracker.getActiveTracks()[0].boundingBox.left, 0.001f)
    }

    @Test
    fun testShiftedPartiallyOffScreenBox_clampedToUnitBoundsAndEvictedByCleanFullFrame() {
        val width = 416
        val height = 924
        val prevBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = 0)
        val currBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = -60)

        // Box placed near top edge (y = 20..100); scrolling up by ~60px shifts top negative (~-40px)
        // while keeping bottom on-screen (~40px).
        val topEdgeBox = TrackedModestyBox.createRectF(
            160f / width,
            20f / height,
            240f / width,
            100f / height
        )
        tracker.initOrUpdateAnchors(listOf(topEdgeBox), width, height, 1000L)

        tracker.update(prevBuffer.duplicate(), width, height, width * 4, 4, 1016L)
        val tracked = tracker.update(currBuffer.duplicate(), width, height, width * 4, 4, 1032L)

        assertEquals(1, tracked.size)
        val normBox = tracked[0].boundingBox
        assertEquals("Partially off-screen top must be clamped to 0f", 0f, normBox.top, 0.0001f)
        assertTrue("Normalized box must stay within [0..1]", normBox.left in 0f..1f && normBox.right in 0f..1f)
        assertTrue("Normalized bottom must stay within (0..1]", normBox.bottom > 0f && normBox.bottom <= 1f)

        // Full-screen clean scan sees 100% coverage of the clamped box and evicts it cleanly.
        val fullScreen = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)
        tracker.updateAnchorsCrossTile(
            detections = emptyList(),
            tileNormRect = fullScreen,
            frameWidth = width,
            frameHeight = height,
            timestampMs = 1200L,
            isCleanSource = true,
            snapshotId = 2L
        )
        assertEquals(
            "Clamped partially off-screen track must be cleanly evicted by full-screen clean scan",
            0,
            tracker.getActiveTrackCount()
        )
    }

    @Test
    fun testUpdate_returnsDefensiveCopyIsolatedFromFlushAndMutation_andFlushResetsGlobalDeltas() {
        val width = 416
        val height = 924
        val prevBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = 0)
        val currBuffer = createSyntheticScrollingRgbaBuffer(width, height, scrollOffsetY = 40)

        val box1 = TrackedModestyBox.createRectF(0.15f, 0.20f, 0.35f, 0.35f)
        val box2 = TrackedModestyBox.createRectF(0.60f, 0.55f, 0.80f, 0.70f)
        tracker.initOrUpdateAnchors(listOf(box1, box2), width, height, 1000L)
        assertEquals(2, tracker.getActiveTrackCount())

        tracker.update(prevBuffer.duplicate(), width, height, width * 4, 4, 1016L)
        val returned = tracker.update(currBuffer.duplicate(), width, height, width * 4, 4, 1032L)
        assertEquals(2, returned.size)
        assertTrue("Global scroll delta should be non-zero before flush", tracker.lastGlobalDeltaY != 0f)

        // Mutating the returned copy must not leak into tracker state.
        val originalLeft = returned[0].boundingBox.left
        returned[0].boundingBox.left = 0.99f
        assertEquals(originalLeft, tracker.getActiveTracks()[0].boundingBox.left, 0.001f)

        // Iterating the returned list while flushing tracker must not throw ConcurrentModificationException.
        var visited = 0
        for (item in returned) {
            assertNotNull(item)
            visited++
            tracker.flush()
        }
        assertEquals(2, visited)
        assertEquals(2, returned.size)
        assertEquals(0, tracker.getActiveTrackCount())
        assertEquals(0f, tracker.lastGlobalDeltaX, 0.0001f)
        assertEquals(0f, tracker.lastGlobalDeltaY, 0.0001f)
    }

    @Test
    fun r06_resolveLocalTrackMotion_doesNotProjectGlobalScrollOntoFixedHeaderWithoutLocalEvidence() {
        val out = FloatArray(2)
        KltOpticalFlowStepHelper.resolveLocalTrackMotion(
            rawBox = TrackedModestyBox.createRectF(100f, 20f, 300f, 80f), // top fixed header (centerY=50 < 0.12*924)
            width = 416,
            height = 924,
            bgValidCount = 0, // no local evidence
            globalDx = 0f,
            globalDy = -120f,
            hasGlobalScroll = true,
            scratchBgPointsX = FloatArray(0),
            scratchBgPointsY = FloatArray(0),
            scratchBgDeltasX = FloatArray(0),
            scratchBgDeltasY = FloatArray(0),
            scratchLocalDeltasX = FloatArray(0),
            scratchLocalDeltasY = FloatArray(0),
            outDelta = out
        )
        assertEquals("Fixed header without local evidence must stay stationary", 0f, out[0], 0.001f)
        assertEquals("Fixed header without local evidence must stay stationary", 0f, out[1], 0.001f)
    }

    @Test
    fun r06_update_keepsPointDeltaAssociationAndLeavesFixedHeaderSeparate() {
        val w = 128
        val h = 128
        val out = FloatArray(2)
        // Interleaved points: fixed header points (y=12) have dy=0, content points (y=90) have dy=-20.
        val ptsX = floatArrayOf(20f, 20f, 40f, 40f, 60f, 60f, 80f, 80f)
        val ptsY = floatArrayOf(12f, 90f, 12f, 90f, 12f, 90f, 12f, 90f)
        val dX = floatArrayOf(0f, 2f, 0f, 2f, 0f, 2f, 0f, 2f)
        val dY = floatArrayOf(0f, -20f, 0f, -20f, 0f, -20f, 0f, -20f)
        KltOpticalFlowStepHelper.resolveLocalTrackMotion(
            rawBox = TrackedModestyBox.createRectF(10f, 6f, 90f, 20f),
            width = w,
            height = h,
            bgValidCount = ptsX.size,
            globalDx = 2f,
            globalDy = -20f,
            hasGlobalScroll = true,
            scratchBgPointsX = ptsX,
            scratchBgPointsY = ptsY,
            scratchBgDeltasX = dX,
            scratchBgDeltasY = dY,
            scratchLocalDeltasX = FloatArray(16),
            scratchLocalDeltasY = FloatArray(16),
            outDelta = out
        )
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)

        KltOpticalFlowStepHelper.resolveLocalTrackMotion(
            rawBox = TrackedModestyBox.createRectF(10f, 80f, 90f, 100f),
            width = w,
            height = h,
            bgValidCount = ptsX.size,
            globalDx = 0f,
            globalDy = 0f,
            hasGlobalScroll = false,
            scratchBgPointsX = ptsX,
            scratchBgPointsY = ptsY,
            scratchBgDeltasX = dX,
            scratchBgDeltasY = dY,
            scratchLocalDeltasX = FloatArray(16),
            scratchLocalDeltasY = FloatArray(16),
            outDelta = out
        )
        assertEquals(2f, out[0], 0.001f)
        assertEquals(-20f, out[1], 0.001f)
    }
}
