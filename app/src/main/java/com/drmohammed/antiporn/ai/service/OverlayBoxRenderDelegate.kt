package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.RectF
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.overlay.OverlayRenderSnapshot
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import timber.log.Timber
import kotlin.math.abs

/**
 * Isolates overlay bounding-box diffing, pixel-space redraw gating, and post-anchor overlay rendering
 * from [AiInferenceCoordinator] to keep the coordinator modular per Constitution III.4.
 */
internal class OverlayBoxRenderDelegate(
    private val appContext: Context,
    private val isKltEnabled: Boolean,
    internal var screenSizeProvider: () -> Pair<Int, Int> = { InferenceBitmapPool.getPhysicalScreenSize(appContext) }
) {
    private val drawnBoxesLock = Any()
    private val lastDrawnPixelBoxes = ArrayList<RectF>(32)
    private var lastHalalifyIdleLogMs: Long = 0L

    fun clearDrawnBoxes() {
        synchronized(drawnBoxesLock) {
            lastDrawnPixelBoxes.clear()
        }
    }

    /**
     * Submits an atomic single-draw handoff command from [PrecautionaryCoverController]
     * to [blurOverlayManager], replacing any curtain with boxes in one draw transaction.
     */
    fun renderAtomicHandoff(
        command: PrecautionaryCoverController.CoverHandoffCommand,
        blurOverlayManager: ScreenBlurOverlayManager,
        currentSceneGenerationId: Long
    ) {
        if (command.sceneGenerationId < currentSceneGenerationId) return
        val (screenWidth, screenHeight) = screenSizeProvider()
        val boxPixels = command.boxRects.map { r ->
            ScreenBlurOverlayManager.mapBoundingBox(
                RectF().apply { left = r.left; top = r.top; right = r.right; bottom = r.bottom },
                targetWidth = screenWidth,
                targetHeight = screenHeight,
                sourceWidth = 1,
                sourceHeight = 1
            )
        }
        val curtainPixels = command.curtainRects.map { r ->
            ScreenBlurOverlayManager.mapBoundingBox(
                RectF().apply { left = r.left; top = r.top; right = r.right; bottom = r.bottom },
                targetWidth = screenWidth,
                targetHeight = screenHeight,
                sourceWidth = 1,
                sourceHeight = 1
            )
        }
        val snapshot = OverlayRenderSnapshot(
            renderSeq = blurOverlayManager.nextRenderSeq(),
            sceneGenerationId = command.sceneGenerationId,
            boxRegions = boxPixels,
            curtainRegions = curtainPixels,
            isAtomicSwap = command.isAtomicSwap
        )
        if (boxPixels.isEmpty()) {
            clearDrawnBoxes()
        } else {
            synchronized(drawnBoxesLock) {
                updateLastDrawnPixelBoxesLocked(
                    command.boxRects.map { r -> RectF().apply { left = r.left; top = r.top; right = r.right; bottom = r.bottom } },
                    screenWidth,
                    screenHeight
                )
            }
        }
        blurOverlayManager.applyRenderSnapshot(snapshot)
    }

    fun renderTrackedBoxesIfChanged(
        paddedBoxes: List<RectF>,
        blurOverlayManager: ScreenBlurOverlayManager,
        sceneGenerationId: Long = blurOverlayManager.getActiveSceneGenerationId()
    ) {
        if (sceneGenerationId < blurOverlayManager.getActiveSceneGenerationId()) return
        val (screenWidth, screenHeight) = screenSizeProvider()
        val boxesChanged = hasBoxesChangedSignificantly(paddedBoxes, screenWidth, screenHeight)
        val needsRedraw = !blurOverlayManager.hasActiveRegions ||
            blurOverlayManager.isPendingClear ||
            blurOverlayManager.isAttachFailedPendingRetry ||
            !blurOverlayManager.isAttached ||
            boxesChanged
        if (needsRedraw) {
            blurOverlayManager.updateRegionsMapped(
                rawRegions = paddedBoxes,
                targetWidth = screenWidth,
                targetHeight = screenHeight,
                sourceWidth = 1,
                sourceHeight = 1,
                sceneGenerationId = sceneGenerationId
            )
            if (blurOverlayManager.isAttachFailedPendingRetry || !blurOverlayManager.isAttached) {
                clearDrawnBoxes()
            }
        }
    }

    fun renderOverlayAfterAnchor(
        halalifyLatency: Long,
        kltTracker: KltOpticalFlowTracker?,
        blurOverlayManager: ScreenBlurOverlayManager,
        detector: HalalifyGenderDetector?,
        sceneGenerationId: Long = blurOverlayManager.getActiveSceneGenerationId()
    ) {
        if (kltTracker == null) return
        val paddedBoxes = kltTracker.getPaddedBoxes()
        if (paddedBoxes.isNotEmpty()) {
            val (screenWidth, screenHeight) = screenSizeProvider()
            val boxesChanged = hasBoxesChangedSignificantly(paddedBoxes, screenWidth, screenHeight)
            val needsRedraw = !blurOverlayManager.hasActiveRegions ||
                blurOverlayManager.isPendingClear ||
                blurOverlayManager.isAttachFailedPendingRetry ||
                !blurOverlayManager.isAttached ||
                boxesChanged
            if (needsRedraw) {
                blurOverlayManager.updateRegionsMapped(
                    rawRegions = paddedBoxes,
                    targetWidth = screenWidth,
                    targetHeight = screenHeight,
                    sourceWidth = 1,
                    sourceHeight = 1,
                    sceneGenerationId = sceneGenerationId
                )
                if (blurOverlayManager.isAttachFailedPendingRetry || !blurOverlayManager.isAttached) {
                    clearDrawnBoxes()
                }
            } else if (!isKltEnabled) {
                blurOverlayManager.refreshPersistenceTimer()
            }
        } else {
            clearDrawnBoxes()
            blurOverlayManager.updateRegions(emptyList(), sceneGenerationId)
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastHalalifyIdleLogMs >= 2000L) {
                lastHalalifyIdleLogMs = nowMs
                val rawConfPercent = ((detector?.lastMaxRawFemaleConfidence ?: 0f) * 100).toInt()
                Timber.tag(TAG).i("[Halalify Shield] Idle | Max Raw Conf: %d%% | Latency: %dms", rawConfPercent, halalifyLatency)
            }
        }
    }

    private fun hasBoxesChangedSignificantly(
        newBoxes: List<RectF>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        synchronized(drawnBoxesLock) {
            if (newBoxes.size != lastDrawnPixelBoxes.size) {
                updateLastDrawnPixelBoxesLocked(newBoxes, screenWidth, screenHeight)
                return true
            }
            val sw = screenWidth.toFloat()
            val sh = screenHeight.toFloat()
            for (i in newBoxes.indices) {
                val nb = newBoxes[i]
                val ob = lastDrawnPixelBoxes[i]
                if (abs(nb.left * sw - ob.left) >= 1.0f ||
                    abs(nb.top * sh - ob.top) >= 1.0f ||
                    abs(nb.right * sw - ob.right) >= 1.0f ||
                    abs(nb.bottom * sh - ob.bottom) >= 1.0f
                ) {
                    updateLastDrawnPixelBoxesLocked(newBoxes, screenWidth, screenHeight)
                    return true
                }
            }
            return false
        }
    }

    private fun updateLastDrawnPixelBoxesLocked(
        boxes: List<RectF>,
        screenWidth: Int,
        screenHeight: Int
    ) {
        val sw = screenWidth.toFloat()
        val sh = screenHeight.toFloat()
        while (lastDrawnPixelBoxes.size < boxes.size) {
            lastDrawnPixelBoxes.add(RectF())
        }
        while (lastDrawnPixelBoxes.size > boxes.size) {
            lastDrawnPixelBoxes.removeAt(lastDrawnPixelBoxes.size - 1)
        }
        for (i in boxes.indices) {
            val src = boxes[i]
            val dst = lastDrawnPixelBoxes[i]
            dst.left = src.left * sw
            dst.top = src.top * sh
            dst.right = src.right * sw
            dst.bottom = src.bottom * sh
        }
    }

    private companion object {
        private const val TAG = "AiInferenceCoord"
    }
}
