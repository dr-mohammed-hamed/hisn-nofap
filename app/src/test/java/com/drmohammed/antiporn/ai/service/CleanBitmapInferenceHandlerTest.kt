package com.drmohammed.antiporn.ai.service

import android.graphics.Rect
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ActivityCheckResult
import com.drmohammed.antiporn.ai.core.pipeline.BitmapFrameActivityDetector
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropRect
import com.drmohammed.antiporn.ai.core.pipeline.VisualRoiPreFilter
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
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

        // Completely off-screen detections must be rejected instead of clamped to phantom edge strips.
        val offLow = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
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
        assertTrue(offLow.isEmpty())

        val offHigh = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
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
        assertTrue(offHigh.isEmpty())

        // Partially visible detections remain clamped cleanly inside [0f, 1f].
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
            dtX = -40f,
            dtY = -100f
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
            dtX = 40f,
            dtY = 100f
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

        // Frame 3: non-forced changed frame with same dHash & context -> dHash cache hit avoids calling detectCrop!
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
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                emptyList()
            },
            computeCropDHash = { crop -> 0x123456789ABCDEF0L xor crop.top.toLong() }
        )
        assertEquals("dHash cache hit must reuse cached detections without calling YOLO", firstFrameDetectCalls, detectCalls)

        // Frame 4: forceScan=true bypasses cache for fresh verification.
        now = 2100L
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
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { limit -> roiFilter.extractRois(photo, w, h, limit) },
            detectCrop = {
                detectCalls++
                emptyList()
            },
            computeCropDHash = { crop -> 0x123456789ABCDEF0L xor crop.top.toLong() }
        )
        assertTrue("forceScan=true must bypass dHash cache", detectCalls > firstFrameDetectCalls)
    }

    @Test
    fun testSkippedCached_doesNotEmitEmptyCleanNegativeOrClearActiveOverlay() {
        var cleared = false
        val notifications = mutableListOf<List<HalalifyDetection>>()
        var retained = 0
        val klt = KltOpticalFlowTracker()
        klt.updateAnchorsCrossTile(
            detections = listOf(TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)),
            tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f),
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_000L,
            isCleanSource = true
        )
        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = VisionAiMetricsTracker(),
            onMetricsUpdated = {},
            notifyDetectionUpdated = { notifications.add(it) },
            renderOverlayAfterAnchor = {},
            retainActiveOverlay = { retained++ },
            clearOverlayImmediately = { cleared = true },
            physicalScreenSizeProvider = { 416 to 924 },
            nowElapsedMsProvider = { 1_500L }
        )
        val crop = RoiCropRect(0, 0, 416, 924)
        val roi = com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult(listOf(crop), false, false, 1)

        // Frame 1 populates cache with empty list.
        handler.runAtomicPipeline(
            416, 924, createRect(0, 0, 416, 924), 1L, 1_500L, 0f, 0f, 416, 924, 380L,
            { true }, { true }, null, forceScan = false, maxCrops = 1,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { roi },
            detectCrop = { emptyList() },
            computeCropDHash = { 0x5555L }
        )
        notifications.clear()

        // Active confirmed track exists before Frame 2 hits cache.
        klt.updateAnchorsCrossTile(
            detections = listOf(TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f)),
            tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f),
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_600L,
            isCleanSource = true
        )

        // Frame 2 hits cache -> SKIPPED_CACHED must retain overlay and NOT emit emptyList().
        handler.runAtomicPipeline(
            416, 924, createRect(0, 0, 416, 924), 1L, 1_800L, 0f, 0f, 416, 924, 380L,
            { true }, { true }, klt, forceScan = false, maxCrops = 1,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { roi },
            detectCrop = { error("Detector should not be called on cache hit") },
            computeCropDHash = { 0x5555L }
        )
        assertEquals(CleanBitmapInferenceHandler.EvaluationOutcome.SKIPPED_CACHED, handler.lastOutcome)
        assertFalse(cleared)
        assertTrue(notifications.isEmpty())
        assertTrue(retained > 0)
    }

    @Test
    fun testForceScan_bypassesHeuristicTextOnlySkipAndAlignsConfidencesAfterOffScreenReject() {
        var detectorCalled = false
        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = VisionAiMetricsTracker(),
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            physicalScreenSizeProvider = { 416 to 924 },
            nowElapsedMsProvider = { 2_000L }
        )
        handler.runAtomicPipeline(
            416, 924, createRect(0, 0, 416, 924), 1L, 2_000L, 0f, 0f, 416, 924, 380L,
            { true }, { true }, null, forceScan = true, maxCrops = 2,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult(emptyList(), true, false, 0) },
            detectCrop = {
                detectorCalled = true
                emptyList()
            }
        )
        assertTrue("forceScan=true must bypass heuristic text-only skip", detectorCalled)

        val offScreen = HalalifyDetection(true, 0.99f, HalalifyDetection.createRectF(0.1f, 0.02f, 0.3f, 0.1f))
        val onScreen = HalalifyDetection(true, 0.42f, HalalifyDetection.createRectF(0.4f, 0.6f, 0.7f, 0.8f))
        val paired = CleanBitmapInferenceHandler.mapCropDetectionsWithConfidences(
            detections = listOf(offScreen, onScreen),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = RoiCropRect(0, 0, 416, 924),
            windowBounds = createRect(0, 0, 416, 924),
            frameWidth = 416,
            frameHeight = 924,
            physicalW = 416,
            physicalH = 924,
            dtX = 0f,
            dtY = -300f
        )
        assertEquals(1, paired.size)
        assertEquals(0.42f, paired[0].second, 0.001f)
    }

    @Test
    fun r07_borderlineCandidateOnStaticPage_bypassesStaticAndCacheGatesToConfirmWithinTtl() {
        val w = 416
        val h = 924
        val photo = makePhotoFrame(w, h)
        val activityDetector = BitmapFrameActivityDetector()
        val klt = KltOpticalFlowTracker().apply {
            candidateConfidenceThreshold = 0.35f
            instantConfidenceThreshold = 0.55f
            enableEntryHysteresis = true
        }
        var now = 1_000L
        var detectCalls = 0
        val cache = com.drmohammed.antiporn.ai.core.pipeline.CropDHashCache()
        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = VisionAiMetricsTracker(),
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            activityDetector = activityDetector,
            physicalScreenSizeProvider = { w to h },
            nowElapsedMsProvider = { now },
            cropDHashCache = cache
        )
        val crop = RoiCropRect(0, 0, w, h)
        val fullWin = createRect(0, 0, w, h)

        // Frame 1 at 1000ms: borderline 0.40 creates CANDIDATE (not yet active).
        handler.runAtomicPipeline(
            w, h, fullWin, 1L, now, 0f, 0f, w, h, 380L,
            { true }, { true }, klt, forceScan = false, maxCrops = 1,
            evaluateActivity = { hb -> activityDetector.evaluate(photo, w, h, now, hb) },
            extractRois = { com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult(listOf(crop), false, false, 1) },
            detectCrop = {
                detectCalls++
                listOf(HalalifyDetection(true, 0.40f, HalalifyDetection.createRectF(0.2f, 0.2f, 0.5f, 0.5f)))
            },
            computeCropDHash = { 0xABCDEF123456L }
        )
        assertEquals(0, klt.getActiveTrackCount())
        assertTrue(klt.hasPendingCandidates())
        assertEquals(1, detectCalls)

        // Frame 2 at 1450ms (well before 1500ms TTL & 4000ms static heartbeat): MUST bypass static & cache to confirm!
        now = 1_450L
        handler.runAtomicPipeline(
            w, h, fullWin, 1L, now, 0f, 0f, w, h, 380L,
            { true }, { true }, klt, forceScan = false, maxCrops = 1,
            evaluateActivity = { hb -> activityDetector.evaluate(photo, w, h, now, hb) },
            extractRois = { com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult(listOf(crop), false, false, 1) },
            detectCrop = {
                detectCalls++
                listOf(HalalifyDetection(true, 0.40f, HalalifyDetection.createRectF(0.2f, 0.2f, 0.5f, 0.5f)))
            },
            computeCropDHash = { 0xABCDEF123456L }
        )
        assertEquals("Second independent detector run must occur before TTL", 2, detectCalls)
        assertEquals("Borderline candidate must promote to confirmed active track", 1, klt.getActiveTrackCount())
        assertFalse(klt.hasPendingCandidates())
    }

    @Test
    fun r08_cachedEmptyCropMixedWithFreshCrop_neverEvictsConfirmedTrack() {
        val w = 416
        val h = 924
        val klt = KltOpticalFlowTracker()
        val cache = com.drmohammed.antiporn.ai.core.pipeline.CropDHashCache()
        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = VisionAiMetricsTracker(),
            onMetricsUpdated = {},
            notifyDetectionUpdated = {},
            renderOverlayAfterAnchor = {},
            physicalScreenSizeProvider = { w to h },
            nowElapsedMsProvider = { 2_000L },
            cropDHashCache = cache
        )
        // Confirm a track in top half [0.1..0.4].
        klt.updateAnchorsCrossTile(
            detections = listOf(HalalifyDetection.createRectF(0.2f, 0.1f, 0.6f, 0.35f)),
            tileNormRect = HalalifyDetection.createRectF(0f, 0f, 1f, 1f),
            frameWidth = w, frameHeight = h, timestampMs = 1_000L, isCleanSource = true, snapshotId = 1L
        )
        assertEquals(1, klt.getActiveTrackCount())

        val topCrop = RoiCropRect(0, 0, w, h / 2)
        val botCrop = RoiCropRect(0, h / 2, w, h)
        val boundsKey = "0,0,$w,$h"
        cache.put(
            dHash = 0x1111L,
            cropWidth = topCrop.width,
            cropHeight = topCrop.height,
            detections = emptyList(),
            nowMs = 1_500L,
            contextKey = com.drmohammed.antiporn.ai.core.pipeline.CropDHashCache.CacheContextKey(
                sceneGenerationId = 1L, boundsKey = boundsKey, sensitivity = "BALANCED", captureSource = "CLEAN_WINDOW"
            ),
            originInferenceId = 99L,
            sliceKey = "0,0,$w,${h / 2}"
        )

        // Top crop is CACHE HIT empty; bottom crop is FRESH empty. Confirmed top track MUST survive!
        handler.runAtomicPipeline(
            w, h, createRect(0, 0, w, h), 1L, 2_000L, 0f, 0f, w, h, 380L,
            { true }, { true }, klt, forceScan = false, maxCrops = 2,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = { com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult(listOf(topCrop, botCrop), false, false, 2) },
            detectCrop = { emptyList() },
            computeCropDHash = { c -> if (c === topCrop) 0x1111L else 0x2222L }
        )
        assertEquals("Cached empty top crop must NOT evict confirmed track", 1, klt.getActiveTrackCount())
    }
}
