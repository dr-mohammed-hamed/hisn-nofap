package com.drmohammed.antiporn.ai.service

import android.graphics.Rect
import android.media.Image
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.pipeline.ContextualGatingWatcher
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.MotionResolver
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Internal handler encapsulating scroll-delta accumulation, 60 FPS KLT optical-flow fast-path updates,
 * async anchor dispatch, and A11y scroll-event region translation for [AiInferenceCoordinator].
 */
internal class AiCoordinatorMotionHandler(
    private val isKltEnabled: Boolean,
    private val sceneSession: AiSceneSession,
    private val motionResolver: MotionResolver,
    private val sceneGenerationId: AtomicLong,
    private val isHalalifyInferring: AtomicBoolean,
    private val overlayRenderDelegate: OverlayBoxRenderDelegate,
    private val a11yCaptureHandler: A11yCaptureHandler,
    private val cleanBitmapHandler: CleanBitmapInferenceHandler,
    private val mediaProjectionAnchorHandler: MediaProjectionAnchorHandler,
    private val isRunning: () -> Boolean,
    private val isScreenInteractive: () -> Boolean,
    private val isSystemUiObscuring: () -> Boolean,
    private val isCleanA11yCaptureReady: () -> Boolean,
    private val getContextualWatcher: () -> ContextualGatingWatcher,
    private val getKltTrackerOrNull: () -> KltOpticalFlowTracker?,
    private val getBlurOverlayManagerOrNull: () -> ScreenBlurOverlayManager?,
    private val resetSceneForScroll: () -> Unit,
    private val onMotionUpdatedForCurtain: () -> Unit = {}
) {
    private val scrollDeltaLock = Any()
    private var accumulatedScrollDx: Float = 0f
    private var accumulatedScrollDy: Float = 0f

    fun readScrollDelta(): Pair<Float, Float> =
        synchronized(scrollDeltaLock) { accumulatedScrollDx to accumulatedScrollDy }

    fun addScrollDelta(dx: Float, dy: Float) {
        synchronized(scrollDeltaLock) {
            accumulatedScrollDx += dx
            accumulatedScrollDy += dy
        }
    }

    fun resetScrollDelta() {
        synchronized(scrollDeltaLock) {
            accumulatedScrollDx = 0f
            accumulatedScrollDy = 0f
        }
    }

    fun handleFrameFastPathAndAnchor(image: Image, width: Int, height: Int, now: Long) {
        val contextualWatcher = getContextualWatcher()
        if (!contextualWatcher.isTargetAppForeground) {
            getKltTrackerOrNull()?.flush()
            getBlurOverlayManagerOrNull()?.let { overlay ->
                if (overlay.hasActiveOverlay) overlay.dismissFast()
            }
            return
        }
        if (!sceneSession.isSceneActive()) return
        val frameSceneGen = sceneGenerationId.get()

        val plane = image.planes.firstOrNull() ?: return
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        // 1. Fast Path: KLT Optical Flow Tracking (60 FPS @ ~1.2ms)
        val kltTracker = getKltTrackerOrNull()
        val blurOverlayManager = getBlurOverlayManagerOrNull()
        if (kltTracker != null && (kltTracker.hasActiveTracks() || kltTracker.hasPendingCandidates())) {
            if (kltTracker.hasActiveTracks()) {
                val trackedBoxes = kltTracker.update(plane.buffer, width, height, rowStride, pixelStride, now)
                val kltSample = MotionResolver.fromVirtualPixelDelta(
                    windowId = contextualWatcher.currentForegroundWindowId,
                    timestampMs = now,
                    dxVirtualPx = kltTracker.lastGlobalDeltaX,
                    dyVirtualPx = kltTracker.lastGlobalDeltaY,
                    virtualWidth = width,
                    virtualHeight = height,
                    confidence = if (trackedBoxes.isNotEmpty()) 0.8f else 0f,
                    inlierCount = trackedBoxes.maxOfOrNull { it.validInliers } ?: 0
                )
                when (val resolution = motionResolver.recordKltFlow(kltSample)) {
                    is MotionResolver.MotionResolution.ApplyDelta -> {
                        addScrollDelta(resolution.dxNorm, resolution.dyNorm)
                    }
                    is MotionResolver.MotionResolution.RequiresRescan -> {
                        a11yCaptureHandler.lastAnchorCheckTimeMs = 0L
                        cleanBitmapHandler.forceNextFrameScan()
                    }
                    is MotionResolver.MotionResolution.NoMotion -> Unit
                }
                onMotionUpdatedForCurtain()
            }

            if (!isRunning() || !contextualWatcher.isTargetAppForeground || sceneGenerationId.get() != frameSceneGen) return
            if (blurOverlayManager != null) {
                val paddedBoxes = kltTracker.getPaddedBoxes()
                if (paddedBoxes.isNotEmpty()) {
                    overlayRenderDelegate.renderTrackedBoxesIfChanged(paddedBoxes, blurOverlayManager, frameSceneGen)
                } else {
                    overlayRenderDelegate.clearDrawnBoxes()
                    blurOverlayManager.updateRegions(emptyList(), frameSceneGen)
                }
            }
        }

        // 2. Async Anchor Path: Clean A11y Screenshot (API 34+ with active A11y) OR MediaProjection Fallback
        if (!isScreenInteractive() || isSystemUiObscuring()) return

        val isCleanCapture = isCleanA11yCaptureReady()
        cleanBitmapHandler.currentCaptureSourceKey = if (isCleanCapture) {
            AiSceneSession.CaptureSource.CLEAN_WINDOW.name
        } else {
            AiSceneSession.CaptureSource.MEDIA_PROJECTION.name
        }
        if (isCleanCapture) {
            val effectiveIntervalMs = AiInferenceCoordinator.computeEffectiveCaptureDelayMs(
                baseAdaptiveIntervalMs = a11yCaptureHandler.adaptiveIntervalMs,
                consecutiveStaticSkips = cleanBitmapHandler.consecutiveStaticSkips
            )
            if (!a11yCaptureHandler.isCaptureInFlight.get() && (now - a11yCaptureHandler.lastAnchorCheckTimeMs >= effectiveIntervalMs)) {
                a11yCaptureHandler.scheduleNextA11yCaptureIfNotScheduled(0L)
            }
        } else {
            val hasIncomplete = mediaProjectionAnchorHandler.hasIncompleteSweep()
            val anchorInterval = if (kltTracker != null && !kltTracker.hasActiveTracks()) {
                AiInferenceCoordinator.IDLE_PROJECTION_ANCHOR_INTERVAL_MS
            } else {
                AiInferenceCoordinator.ANCHOR_INTERVAL_MS
            }
            val dueForNewFrame = (now - a11yCaptureHandler.lastAnchorCheckTimeMs) >= anchorInterval
            val currentMotionRev = sceneSession.currentMotionRevision()
            if (dueForNewFrame) {
                isHalalifyInferring.set(true)
                mediaProjectionAnchorHandler.dispatchAnchor(image, width, height, now)
            } else if (mediaProjectionAnchorHandler.needsLatestSettleCapture(currentMotionRev)) {
                // Retain the latest valid post-scroll snapshot inside the bounded pending slot even during throttle window.
                val remainingThrottleMs = (anchorInterval - (now - a11yCaptureHandler.lastAnchorCheckTimeMs)).coerceAtLeast(0L)
                mediaProjectionAnchorHandler.dispatchLatestSettleSnapshot(image, width, height, now, remainingThrottleMs)
            } else if (hasIncomplete) {
                mediaProjectionAnchorHandler.continueDrainIfPending()
            }
        }
    }

    fun handleViewScrolled(
        scrollDeltaX: Int,
        scrollDeltaY: Int,
        containerBounds: Rect?,
        windowId: Int,
        timestampMs: Long
    ) {
        val contextualWatcher = getContextualWatcher()
        if (!isRunning() || !contextualWatcher.isTargetAppForeground || !isScreenInteractive() || isSystemUiObscuring()) return
        val newMotionRev = sceneSession.bumpMotionRevision()
        val resolvedTs = if (timestampMs > 0L) timestampMs else try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
        mediaProjectionAnchorHandler.onScrollMotionObserved(resolvedTs, newMotionRev)
        cleanBitmapHandler.forceNextFrameScan()
        val (screenWidth, screenHeight) = overlayRenderDelegate.screenSizeProvider()
        val resolvedWindowId = if (windowId >= 0) windowId else contextualWatcher.currentForegroundWindowId
        val sample = MotionResolver.fromPixelScrollDelta(
            windowId = resolvedWindowId,
            timestampMs = resolvedTs,
            scrollDeltaX = scrollDeltaX,
            scrollDeltaY = scrollDeltaY,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            containerLeftPx = containerBounds?.left,
            containerTopPx = containerBounds?.top,
            containerRightPx = containerBounds?.right,
            containerBottomPx = containerBounds?.bottom
        )
        val blurOverlayManager = getBlurOverlayManagerOrNull()
        when (val resolution = motionResolver.recordA11yScroll(sample)) {
            is MotionResolver.MotionResolution.ApplyDelta -> {
                addScrollDelta(resolution.dxNorm, resolution.dyNorm)
                if (!isKltEnabled && blurOverlayManager != null && blurOverlayManager.hasActiveRegions) {
                    val sw = screenWidth.coerceAtLeast(1).toFloat()
                    val sh = screenHeight.coerceAtLeast(1).toFloat()
                    val dxPx = MotionResolver.toPixelDelta(resolution.dxNorm, screenWidth)
                    val dyPx = MotionResolver.toPixelDelta(resolution.dyNorm, screenHeight)
                    val clipNorm = resolution.clipContainerNorm?.toRectF()
                    getKltTrackerOrNull()?.translateTracksInNormBounds(resolution.dxNorm, resolution.dyNorm, clipNorm)
                    overlayRenderDelegate.clearDrawnBoxes()
                    val effectiveClipPx = resolution.clipContainerNorm?.let { c ->
                        Rect().apply {
                            left = (c.left * sw).toInt()
                            top = (c.top * sh).toInt()
                            right = (c.right * sw).toInt()
                            bottom = (c.bottom * sh).toInt()
                        }
                    } ?: containerBounds
                    blurOverlayManager.translateRegionsInBounds(dx = dxPx, dy = dyPx, clipBounds = effectiveClipPx)
                }
                onMotionUpdatedForCurtain()
            }
            is MotionResolver.MotionResolution.RequiresRescan -> {
                a11yCaptureHandler.lastAnchorCheckTimeMs = 0L
                cleanBitmapHandler.forceNextFrameScan()
                if (resolution.reason != MotionResolver.RescanReason.UNKNOWN_CONTAINER) {
                    resetScrollDelta()
                    resetSceneForScroll()
                }
            }
            is MotionResolver.MotionResolution.NoMotion -> {
                if (!isKltEnabled && blurOverlayManager != null && blurOverlayManager.hasActiveRegions) {
                    resetSceneForScroll()
                }
            }
        }
        a11yCaptureHandler.schedulePostScrollSettleSweep(AiInferenceCoordinator.POST_SCROLL_SETTLE_DELAY_MS)
    }
}
