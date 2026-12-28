package com.drmohammed.antiporn.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.graphics.RectF
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ActivityCheckResult
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropRect
import com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import com.drmohammed.antiporn.ai.overlay.OverlayScheduler
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import com.drmohammed.antiporn.ai.service.CleanBitmapInferenceHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Phase 0 baseline reproduction suite for the approved Hisn Screen AI Vision Fix Plan.
 *
 * Each test exercises real production classes and intentionally FAILS (RED) on baseline
 * revision `755bebb8`. Phases 2, 3, and 4 turn these exact tests GREEN without relaxing
 * their assertions.
 */
class ScreenAiBaselineFailureReproTest {

    private val stubContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    private fun rectF(l: Float, t: Float, r: Float, b: Float): RectF =
        TrackedModestyBox.createRectF(l, t, r, b)

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun formatRects(rects: List<RectF>): String =
        rects.joinToString(prefix = "[", postfix = "]") { "(${it.left}, ${it.top}, ${it.right}, ${it.bottom})" }

    private fun alphaOf(argb: Int): Int = (argb ushr 24) and 0xFF

    /**
     * Category (a): Switching directly from one targeted app to another targeted app
     * leaves `isTargetAppForeground == true`, so `ContextualGatingWatcher` never notifies
     * the listener of the scene/package switch.
     */
    @Test
    fun a_sceneSwitchBetweenTwoTargetedApps_notifiesListener() {
        val bus = ForegroundAppEventBus(stubContext)
        val notifications = mutableListOf<Pair<Boolean, String>>()
        val targets = setOf("com.browser.first", "com.browser.second")
        val watcher = ContextualGatingWatcher(
            context = stubContext,
            checkIntervalMs = 1000L,
            onStateChanged = { isTarget, pkg -> notifications.add(isTarget to pkg) },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg in targets }
        )

        watcher.evaluatePackageDirectly("com.browser.first", setOf("com.browser.first"))
        watcher.evaluatePackageDirectly("com.browser.second", setOf("com.browser.second"))

        assertEquals(
            "Switching from one targeted package to another must notify listener for the new target",
            listOf(true to "com.browser.first", true to "com.browser.second"),
            notifications
        )
    }

    private class ImmediateOverlayScheduler : OverlayScheduler {
        private val delayed = mutableListOf<Runnable>()
        override fun post(runnable: Runnable) {
            runnable.run()
        }
        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayed.add(runnable)
        }
        override fun removeCallbacks(runnable: Runnable) {
            delayed.remove(runnable)
        }
    }

    /**
     * Category (c): `KltOpticalFlowTracker` drops a confirmed track after ~2500ms TTL
     * inside `update(...)` even when the screen is static/occluded and no confirmed clean
     * negative evidence was ever produced.
     */
    @Test
    fun c_kltTracker_confirmedTrackOnStaticOrOccludedScreen_doesNotExpireByTtlAlone() {
        val tracker = KltOpticalFlowTracker()
        val width = 16
        val height = 16
        val rowStride = width * 4
        val frameBuffer = ByteBuffer.allocateDirect(rowStride * height)

        tracker.updateAnchorsCrossTile(
            detections = listOf(rectF(0.2f, 0.2f, 0.6f, 0.6f)),
            tileNormRect = rectF(0f, 0f, 1f, 1f),
            frameWidth = width,
            frameHeight = height,
            timestampMs = 1_000L,
            isCleanSource = false
        )
        assertEquals(1, tracker.getActiveTrackCount())

        // Establish initial previous frame, then advance past DEFAULT_MAX_TTL_MS (2500ms) with identical static pixels.
        tracker.update(frameBuffer, width, height, rowStride, 4, timestampMs = 1_016L)
        tracker.update(frameBuffer, width, height, rowStride, 4, timestampMs = 1_000L + 2_600L)

        assertEquals(
            "Confirmed track must not be dropped purely due to TTL expiry without clean negative evidence",
            1,
            tracker.getActiveTrackCount()
        )
    }

    /**
     * Category (d): Borderline detections (confidence between candidate and instant thresholds)
     * from a projection source (`isCleanSource = false`) are promoted immediately to confirmed
     * tracks instead of requiring confirmation.
     */
    @Test
    fun d_kltTracker_borderlineProjectionDetection_requiresConfirmation() {
        val tracker = KltOpticalFlowTracker().apply {
            instantConfidenceThreshold = 0.55f
            enableEntryHysteresis = true
        }

        tracker.updateAnchorsCrossTile(
            detections = listOf(rectF(0.2f, 0.2f, 0.5f, 0.5f)),
            tileNormRect = rectF(0f, 0f, 1f, 1f),
            frameWidth = 416,
            frameHeight = 924,
            timestampMs = 1_000L,
            isCleanSource = false,
            confidences = listOf(0.40f)
        )

        assertEquals(
            "Single borderline detection (0.40 < 0.55) must not become a confirmed active track immediately",
            0,
            tracker.getActiveTrackCount()
        )
    }

    /**
     * Category (e): Overlay fill and gradient colors use alpha 0xEB (235/255), making the
     * privacy shield semi-transparent so underlying pixels leak through.
     */
    @Test
    fun e_overlayColors_privacyShieldFillAndGradient_areFullyOpaque() {
        assertEquals(
            "COLOR_OVERLAY_FILL alpha must be 255 (opaque)",
            255,
            alphaOf(ScreenBlurOverlayManager.COLOR_OVERLAY_FILL)
        )
        assertEquals(
            "COLOR_OVERLAY_GRADIENT_TOP alpha must be 255 (opaque)",
            255,
            alphaOf(ScreenBlurOverlayManager.COLOR_OVERLAY_GRADIENT_TOP)
        )
        assertEquals(
            "COLOR_OVERLAY_GRADIENT_BOTTOM alpha must be 255 (opaque)",
            255,
            alphaOf(ScreenBlurOverlayManager.COLOR_OVERLAY_GRADIENT_BOTTOM)
        )
    }

    /**
     * Category (f): When the heuristic ROI pre-filter skips a frame as text-or-blank-only,
     * `CleanBitmapInferenceHandler` immediately emits `emptyList()` and calls
     * `clearOverlayImmediately()`, conflating a heuristic skip with a confirmed clean negative.
     */
    @Test
    fun f_cleanBitmapHandler_textOnlySkip_doesNotEmitConfirmedCleanNegative() {
        var clearedOverlay = false
        val detectionEvents = mutableListOf<List<HalalifyDetection>>()
        var detectorCalled = false

        val handler = CleanBitmapInferenceHandler(
            context = stubContext,
            metricsTracker = VisionAiMetricsTracker(),
            onMetricsUpdated = {},
            notifyDetectionUpdated = { detectionEvents.add(it) },
            renderOverlayAfterAnchor = {},
            clearOverlayImmediately = { clearedOverlay = true },
            physicalScreenSizeProvider = { 1080 to 2400 },
            nowElapsedMsProvider = { 2_000L }
        )

        handler.runAtomicPipeline(
            cleanWidth = 416,
            cleanHeight = 924,
            windowBounds = rect(0, 0, 1080, 2400),
            captureGen = 1L,
            captureTimestamp = 2_000L,
            dtX = 0f,
            dtY = 0f,
            frameWidth = 416,
            frameHeight = 924,
            adaptiveIntervalMs = 500L,
            isActive = { true },
            isCurrentGen = { true },
            kltTracker = KltOpticalFlowTracker(),
            forceScan = false,
            maxCrops = 2,
            evaluateActivity = { ActivityCheckResult.CHANGED_VISUAL },
            extractRois = {
                RoiFilterResult(
                    crops = emptyList(),
                    isTextOrBlankOnly = true,
                    usedSafetyFallback = false,
                    activeCellCount = 0
                )
            },
            detectCrop = {
                detectorCalled = true
                emptyList()
            }
        )

        assertFalse("Detector was never run on this frame", detectorCalled)
        assertFalse(
            "Heuristic text-only skip must not call clearOverlayImmediately() as a confirmed clean negative",
            clearedOverlay
        )
        assertTrue(
            "Heuristic text-only skip must not publish emptyList() as a confirmed clean-negative detection",
            detectionEvents.isEmpty()
        )
    }

    /**
     * Category (g): A detection scrolled completely above the top edge (`dtY = -400f` on
     * `frameHeight = 924`) must be rejected (`emptyList()`) rather than clamped into a
     * phantom top-edge strip `[0f, 0.001f]`.
     */
    @Test
    fun g_cleanBitmapHandler_scrolledOffScreenDetection_isRejectedInsteadOfClampedToEdgeStrip() {
        val det = HalalifyDetection(
            isFemale = true,
            confidence = 0.85f,
            boundingBox = HalalifyDetection.createRectF(0.20f, 0.05f, 0.60f, 0.20f)
        )
        val mapped = CleanBitmapInferenceHandler.mapCropDetectionsToScreen(
            detections = listOf(det),
            cleanWidth = 416,
            cleanHeight = 924,
            crop = RoiCropRect(left = 0, top = 0, right = 416, bottom = 924),
            windowBounds = rect(0, 0, 416, 924),
            frameWidth = 416,
            frameHeight = 924,
            physicalW = 416,
            physicalH = 924,
            dtX = 0f,
            dtY = -400f
        )

        assertTrue(
            "Completely off-screen detection after scroll offset must be rejected instead of clamped to edge strip: ${formatRects(mapped)}",
            mapped.isEmpty()
        )
    }

    /**
     * Category (h): Translating an active overlay region completely off-screen when
     * `clipBounds == null` must evict the region instead of leaving it active off-screen.
     */
    @Test
    fun h_overlayManager_translateOffScreenWithoutClipBounds_evictsRegion() {
        val manager = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = ImmediateOverlayScheduler(),
            canDrawOverlaysChecker = { false }
        )
        try {
            manager.updateRegions(listOf(rectF(100f, 100f, 300f, 250f)))
            assertTrue("Precondition: active region must be registered before scroll", manager.hasActiveRegions)

            manager.translateRegionsInBounds(dx = 0f, dy = -400f, clipBounds = null)

            assertFalse(
                "Active region scrolled completely above the screen edge must be evicted even when clipBounds is null: ${formatRects(manager.getActiveRegions())}",
                manager.hasActiveRegions
            )
        } finally {
            manager.close()
        }
    }
}
