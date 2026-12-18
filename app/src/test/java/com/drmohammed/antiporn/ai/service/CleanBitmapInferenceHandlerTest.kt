package com.drmohammed.antiporn.ai.service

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

class CleanBitmapInferenceHandlerTest {

    private val stubContext = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    private fun createRect(l: Int, t: Int, r: Int, b: Int): Rect {
        val rect = Rect()
        rect.left = l
        rect.top = t
        rect.right = r
        rect.bottom = b
        return rect
    }

    private fun femaleDetection(l: Float, t: Float, r: Float, b: Float): HalalifyDetection =
        HalalifyDetection(
            isFemale = true,
            confidence = 0.85f,
            boundingBox = HalalifyDetection.createRectF(l, t, r, b)
        )

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makePhotoFrame(width: Int, height: Int): IntArray =
        IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            argb((x * 5) % 256, (y * 3) % 256, ((x + y) * 7) % 256)
        }

    private fun makeBlankFrame(width: Int, height: Int, gray: Int = 255): IntArray =
        IntArray(width * height) { argb(gray, gray, gray) }

    @Test
    fun testMapCropDetectionsToScreen_centeredHorizontalAndVerticalRoi() {
        val crop = RoiCropRect(left = 104, top = 231, right = 312, bottom = 693)
        val fullWindow = createRect(0, 0, 1080, 2400)
        val mapped = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.0f, 0.0f, 1.0f, 1.0f)),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = crop,
            windowBounds = fullWindow,
            frameWidth = 416,
            frameHeight = 924,
            physicalW = 1080,
            physicalH = 2400,
            dtX = 0f,
            dtY = 0f
        )

        assertEquals(1, mapped.size)
        val box = mapped[0]
        assertEquals(0.25f, box.left, 0.01f)
        assertEquals(0.25f, box.top, 0.01f)
        assertEquals(0.75f, box.right, 0.01f)
        assertEquals(0.75f, box.bottom, 0.01f)
    }

    @Test
    fun testMapCropDetectionsToScreen_splitScreenBottomHalfWindow() {
        val bottomHalfWindow = createRect(0, 1200, 1080, 2400)
        val crop = RoiCropRect(left = 50, top = 100, right = 350, bottom = 400)
        val mapped = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.2f, 0.25f, 0.8f, 0.75f)),
            cleanWidth = 416,
            cleanHeight = 500,
            crop = crop,
            windowBounds = bottomHalfWindow,
            frameWidth = 1080,
            frameHeight = 2400,
            physicalW = 1080,
            physicalH = 2400,
            dtX = 0f,
            dtY = 0f
        )

        assertEquals(1, mapped.size)
        val box = mapped[0]
        assertTrue("Mapped box top must be inside lower half of screen", box.top >= 0.5f)
        assertTrue("Mapped box bottom must be inside lower half of screen", box.bottom <= 1.0f)

        assertEquals(0.675f, box.top, 0.01f)
        assertEquals(0.825f, box.bottom, 0.01f)
    }

    @Test
    fun testMapCropDetectionsToScreen_emptyWindowBounds_fallsBackToFullPhysicalScreen() {
        val emptyBounds = createRect(0, 0, 0, 0)
        val crop = RoiCropRect(left = 0, top = 0, right = 416, bottom = 924)
        val mapped = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.2f, 0.2f, 0.8f, 0.8f)),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = crop,
            windowBounds = emptyBounds,
            frameWidth = 1080,
            frameHeight = 2400,
            physicalW = 1080,
            physicalH = 2400,
            dtX = 0f,
            dtY = 0f
        )

        assertEquals(1, mapped.size)
        assertEquals(0.2f, mapped[0].left, 0.01f)
        assertEquals(0.2f, mapped[0].top, 0.01f)
        assertEquals(0.8f, mapped[0].right, 0.01f)
        assertEquals(0.8f, mapped[0].bottom, 0.01f)
    }

    @Test
    fun testMapCropDetectionsToScreen_clampsOutOfBoundsCropToMatchDetector() {
        val oversizedCrop = RoiCropRect(left = -100, top = -50, right = 600, bottom = 1200)
        val fullWindow = createRect(0, 0, 1080, 2400)
        val mapped = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.25f, 0.25f, 0.75f, 0.75f)),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = oversizedCrop,
            windowBounds = fullWindow,
            frameWidth = 1080,
            frameHeight = 2400,
            physicalW = 1080,
            physicalH = 2400,
            dtX = 0f,
            dtY = 0f
        )

        assertEquals(1, mapped.size)
        assertEquals(0.25f, mapped[0].left, 0.01f)
        assertEquals(0.25f, mapped[0].top, 0.01f)
        assertEquals(0.75f, mapped[0].right, 0.01f)
        assertEquals(0.75f, mapped[0].bottom, 0.01f)
    }

    @Test
    fun testMapCropDetectionsToScreen_appliesScrollDeltaAndClampsToUnitBounds() {
        val crop = RoiCropRect(left = 0, top = 0, right = 416, bottom = 924)
        val fullWindow = createRect(0, 0, 1080, 2400)

        val clampedLow = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.05f, 0.05f, 0.30f, 0.30f)),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = crop,
            windowBounds = fullWindow,
            frameWidth = 416,
            frameHeight = 924,
            physicalW = 1080,
            physicalH = 2400,
            dtX = -200f,
            dtY = -500f
        )
        assertEquals(1, clampedLow.size)
        assertTrue(clampedLow[0].left >= 0f && clampedLow[0].right <= 1f)
        assertTrue(clampedLow[0].top >= 0f && clampedLow[0].bottom <= 1f)
        assertTrue(clampedLow[0].right > clampedLow[0].left)
        assertTrue(clampedLow[0].bottom > clampedLow[0].top)

        val clampedHigh = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(femaleDetection(0.80f, 0.80f, 0.95f, 0.95f)),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = crop,
            windowBounds = fullWindow,
            frameWidth = 416,
            frameHeight = 924,
            physicalW = 1080,
            physicalH = 2400,
            dtX = 500f,
            dtY = 1200f
        )
        assertEquals(1, clampedHigh.size)
        assertTrue(clampedHigh[0].left in 0f..0.999f)
        assertTrue(clampedHigh[0].top in 0f..0.999f)
        assertEquals(1f, clampedHigh[0].right, 0.001f)
        assertEquals(1f, clampedHigh[0].bottom, 0.001f)
    }

    @Test
    fun testComputeWindowNormRect_splitScreenBottomHalf() {
        val bottomHalfWindow = createRect(0, 1200, 1080, 2400)
        val normRect = CleanBitmapInferenceHandler.computeWindowNormRect(
            windowBounds = bottomHalfWindow,
            frameWidth = 1080,
            frameHeight = 2400,
            physicalW = 1080,
            physicalH = 2400
        )

        assertEquals(0f, normRect.left, 0.001f)
        assertEquals(0.5f, normRect.top, 0.001f)
        assertEquals(1f, normRect.right, 0.001f)
        assertEquals(1f, normRect.bottom, 0.001f)
    }

    @Test
    fun testOrchestration_staticSkipRenewsKltTrackTimestampAndPreservesTrackPastTtl() {
        val w = 416
        val h = 924
        val photo = makePhotoFrame(w, h)
        val activityDetector = BitmapFrameActivityDetector()
        val roiFilter = VisualRoiPreFilter()
        val metrics = VisionAiMetricsTracker()
        val klt = KltOpticalFlowTracker(maxTtlMs = 2500L)
        var retainCount = 0
        var now = 1000L

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = metrics,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            retainActiveOverlay = { retainCount++ },
            activityDetector = activityDetector,
            roiPreFilter = roiFilter,
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { now }
        )
        val fullWin = createRect(0, 0, 1080, 2400)

        // Frame 1 at T=1000 -> detects female; new track must have ageFrames=0 (no dying false positive)
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = { crop ->
                if (crop.top == 0) listOf(femaleDetection(0.2f, 0.2f, 0.6f, 0.6f)) else emptyList()
            }
        )
        assertEquals(1, klt.getActiveTrackCount())
        assertEquals(0, klt.getActiveTracks()[0].ageFrames)

        // Static frame at T=3000 (within 4s heartbeat, beyond 2.5s TTL) -> static skip renews track timestamp!
        now = 3000L
        var detectCalls = 0
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                emptyList()
            }
        )
        assertEquals("Static frame must skip YOLO inference", 0, detectCalls)
        assertEquals(1, retainCount)
        assertEquals("Static skip must renew lastAnchorTimestampMs", 3000L, klt.getActiveTracks()[0].lastAnchorTimestampMs)
    }

    @Test
    fun testOrchestration_textSkipDoesNotDropActiveVerifiedTrackWithoutYoloConfirmation() {
        val w = 416
        val h = 924
        val photo = makePhotoFrame(w, h)
        val blank = makeBlankFrame(w, h)
        val activityDetector = BitmapFrameActivityDetector()
        val roiFilter = VisualRoiPreFilter()
        val metrics = VisionAiMetricsTracker()
        val klt = KltOpticalFlowTracker()
        var clearCalls = 0
        var now = 1000L

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = metrics,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            clearOverlayImmediately = { clearCalls++ },
            activityDetector = activityDetector,
            roiPreFilter = roiFilter,
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { now }
        )
        val fullWin = createRect(0, 0, 1080, 2400)

        // Frame 1: female verified and tracked
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = { crop ->
                if (crop.top == 0) listOf(femaleDetection(0.2f, 0.2f, 0.6f, 0.6f)) else emptyList()
            }
        )
        assertEquals(1, klt.getActiveTrackCount())

        // Frame 2: pre-filter thinks screen is blank/text-only while an active track exists -> MUST confirm via YOLO!
        now = 1400L
        var yoloConfirmCalls = 0
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(blank, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(blank, w, h, limit) },
            detectCrop = { crop ->
                yoloConfirmCalls++
                if (crop.top == 0) listOf(femaleDetection(0.2f, 0.2f, 0.6f, 0.6f)) else emptyList()
            }
        )
        assertTrue("YOLO fallback must run before clearing active verified tracks", yoloConfirmCalls > 0)
        assertEquals("Overlay must NOT be torn down when YOLO confirms track", 0, clearCalls)
        assertEquals(1, klt.getActiveTrackCount())
    }

    @Test
    fun testOrchestration_timeBasedShortVerificationFiresEvenUnderContinuousMotion() {
        val w = 416
        val h = 924
        val activityDetector = BitmapFrameActivityDetector()
        val roiFilter = VisualRoiPreFilter()
        val metrics = VisionAiMetricsTracker()
        val klt = KltOpticalFlowTracker()
        var now = 1000L

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = metrics,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            activityDetector = activityDetector,
            roiPreFilter = roiFilter,
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { now }
        )
        val fullWin = createRect(0, 0, 1080, 2400)

        var detectCalls = 0
        // Simulate 5 frames spanning 1600ms with brightness changing each frame so lastTriggerWasHeartbeat stays false
        val grays = intArrayOf(20, 60, 100, 140, 180)
        for (i in grays.indices) {
            now = 1000L + i * 400L
            val frame = makeBlankFrame(w, h, gray = grays[i])
            handler.runAtomicPipeline(
                cleanWidth = w,
                cleanHeight = h,
                windowBounds = fullWin,
                captureGen = 1L,
                captureTimestamp = now,
                dtX = 0f,
                dtY = 0f,
                frameWidth = 1080,
                frameHeight = 2400,
                adaptiveIntervalMs = 380L,
                isActive = { true },
                isCurrentGen = { it == 1L },
                kltTracker = klt,
                forceScan = false,
                maxCrops = 2,
                evaluateActivity = { shortHb -> activityDetector.evaluate(frame, w, h, now, shortHb) },
                extractRois = { limit -> roiFilter.extractRois(frame, w, h, limit) },
                detectCrop = {
                    detectCalls++
                    emptyList()
                }
            )
        }
        assertTrue("1.5s time-based verification must trigger even under continuous visual motion", detectCalls > 0)
    }

    @Test
    fun testOrchestration_staleGenerationDuringInferenceNeverWritesToKltOrOverlay() {
        val w = 416
        val h = 924
        val photo = makePhotoFrame(w, h)
        val activityDetector = BitmapFrameActivityDetector()
        val roiFilter = VisualRoiPreFilter()
        val metrics = VisionAiMetricsTracker()
        val klt = KltOpticalFlowTracker()
        var currentGen = 1L
        var rendered = false

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = metrics,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = { rendered = true },
            activityDetector = activityDetector,
            roiPreFilter = roiFilter,
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { 1000L }
        )

        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = createRect(0, 0, 1080, 2400),
            captureGen = 1L,
            captureTimestamp = 1000L,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == currentGen },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, 1000L, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                // App switches to exempt/banking app while YOLO inference is running
                currentGen = 2L
                listOf(femaleDetection(0.2f, 0.2f, 0.6f, 0.6f))
            }
        )

        assertFalse("Stale generation must NOT render overlay over newly switched app", rendered)
        assertEquals("Stale generation must NOT populate KLT tracker", 0, klt.getActiveTrackCount())
    }

    @Test
    fun testCrossCropNms_suppressesOverlappingDuplicateKeepingHigherConfidence() {
        val highBox = HalalifyDetection.createRectF(0.20f, 0.20f, 0.50f, 0.60f)
        val dupBox = HalalifyDetection.createRectF(0.22f, 0.21f, 0.51f, 0.61f) // high IoU > 0.45
        val separateBox = HalalifyDetection.createRectF(0.70f, 0.20f, 0.90f, 0.60f)

        val (keptBoxes, keptConfidences) = CleanBitmapInferenceHandler.applyCrossCropNms(
            boxes = listOf(dupBox, highBox, separateBox),
            confidences = listOf(0.60f, 0.88f, 0.72f),
            iouThreshold = 0.45f
        )

        assertEquals(2, keptBoxes.size)
        assertEquals(0.88f, keptConfidences[0], 0.001f)
        assertEquals(0.72f, keptConfidences[1], 0.001f)
    }

    @Test
    fun testDHashCacheAndStaticCallback_skipsRedundantYoloOnCachedCrop() {
        val w = 416
        val h = 924
        val photo = makePhotoFrame(w, h)
        val activityDetector = BitmapFrameActivityDetector()
        val roiFilter = VisualRoiPreFilter()
        val metrics = VisionAiMetricsTracker()
        val klt = KltOpticalFlowTracker()
        var staticCallbackCount = 0
        var now = 1000L

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = metrics,
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            activityDetector = activityDetector,
            roiPreFilter = roiFilter,
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { now },
            onStaticScreenCallback = { staticCallbackCount++ }
        )
        val fullWin = createRect(0, 0, 1080, 2400)
        var detectCalls = 0

        // Frame 1: runs YOLO and caches crop by dHash
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                listOf(femaleDetection(0.2f, 0.2f, 0.6f, 0.6f))
            },
            computeCropDHash = { crop -> 0x123456789ABCDEF0L xor crop.top.toLong() }
        )
        val firstFrameDetectCalls = detectCalls
        assertTrue(firstFrameDetectCalls > 0)

        // Frame 2: static unchanged -> invokes onStaticScreenCallback and skips YOLO
        now = 1400L
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                emptyList()
            },
            computeCropDHash = { crop -> 0x123456789ABCDEF0L xor crop.top.toLong() }
        )
        assertEquals(1, staticCallbackCount)
        assertEquals(firstFrameDetectCalls, detectCalls)

        // Frame 3: forceScan=true with same dHash -> dHash cache hit avoids calling detectCrop!
        now = 1800L
        handler.runAtomicPipeline(
            cleanWidth = w,
            cleanHeight = h,
            windowBounds = fullWin,
            captureGen = 1L,
            captureTimestamp = now,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 1080,
            frameHeight = 2400,
            adaptiveIntervalMs = 380L,
            isActive = { true },
            isCurrentGen = { it == 1L },
            kltTracker = klt,
            forceScan = true,
            maxCrops = 2,
            evaluateActivity = { shortHb -> activityDetector.evaluate(photo, w, h, now, shortHb) },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                emptyList()
            },
            computeCropDHash = { crop -> 0x123456789ABCDEF0L xor crop.top.toLong() }
        )
        assertEquals("dHash cache hit must reuse cached detections without calling YOLO", firstFrameDetectCalls, detectCalls)
    }
}
