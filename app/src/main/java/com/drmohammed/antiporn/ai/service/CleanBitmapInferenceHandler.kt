package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltMathHelper
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox

/**
 * Executes single-stage and multi-stage (post-scroll sweep) Halalify inference on clean
 * Accessibility window bitmaps and maps detections into normalized screen coordinates.
 */
internal class CleanBitmapInferenceHandler(
    private val context: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
    private val notifyDetectionUpdated: (List<HalalifyDetection>) -> Unit,
    private val renderOverlayAfterAnchor: (halalifyLatency: Long) -> Unit
) {
    private var a11yStageIndex: Int = 0

    fun resetStageIndex() {
        a11yStageIndex = 0
    }

    fun runSingleStage(
        cleanBitmap: Bitmap,
        windowBounds: Rect,
        captureGen: Long,
        captureTimestamp: Long,
        dtX: Float,
        dtY: Float,
        frameWidth: Int,
        frameHeight: Int,
        adaptiveIntervalMs: Long,
        isActive: () -> Boolean,
        isCurrentGen: (Long) -> Boolean,
        detector: HalalifyGenderDetector?,
        kltTracker: KltOpticalFlowTracker?
    ) {
        if (!isActive() || !isCurrentGen(captureGen)) return
        if (detector == null || !detector.isInitialized) {
            Log.w(TAG, "Halalify detector not ready, skipping clean bitmap inference")
            return
        }
        val startHalalify = SystemClock.elapsedRealtime()
        val cleanAspect = cleanBitmap.height.toFloat() / cleanBitmap.width.toFloat().coerceAtLeast(1f)
        val shouldTileClean = cleanAspect >= 1.4f
        val a11yStage = if (shouldTileClean) (a11yStageIndex++ % 3) else 0

        val (physicalW, physicalH) = InferenceBitmapPool.getPhysicalScreenSize(context)
        val geom = WindowScaleGeometry.from(windowBounds, frameWidth, frameHeight, physicalW, physicalH, dtX, dtY)

        val (cropOffsetY, cropH, detections) = runStage(cleanBitmap, a11yStage, detector)
        notifyDetectionUpdated(detections)

        val halalifyLatency = SystemClock.elapsedRealtime() - startHalalify
        metricsTracker.recordInferenceCompleted(halalifyLatency, SystemClock.elapsedRealtime())
        metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
        onMetricsUpdated(metricsTracker.snapshot())

        if (!isCurrentGen(captureGen)) return

        val femaleDetections = detections.filter { it.isFemale }
        val mappedBoxes = mapDetectionsToScreen(femaleDetections, cleanBitmap.height, cropOffsetY, cropH, geom, frameWidth, frameHeight)
        val mergedBoxes = KltMathHelper.mergeBoxesSpatially(mappedBoxes, 40f / frameHeight)

        val winNormL = (geom.scaledWinLeft / frameWidth).coerceIn(0f, 1f)
        val winNormR = ((geom.scaledWinLeft + geom.scaledWinWidth) / frameWidth).coerceIn(winNormL + 0.001f, 1f)
        val tileWinTop = geom.scaledWinTop + (cropOffsetY.toFloat() / cleanBitmap.height.toFloat()) * geom.scaledWinHeight
        val tileWinBottom = geom.scaledWinTop + ((cropOffsetY + cropH).toFloat() / cleanBitmap.height.toFloat()) * geom.scaledWinHeight
        val winNormT = (tileWinTop / frameHeight).coerceIn(0f, 1f)
        val winNormB = (tileWinBottom / frameHeight).coerceIn(winNormT + 0.001f, 1f)
        val tileNormRect = TrackedModestyBox.createRectF(winNormL, winNormT, winNormR, winNormB)

        kltTracker?.updateAnchorsCrossTile(
            detections = mergedBoxes,
            tileNormRect = tileNormRect,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            timestampMs = captureTimestamp,
            isCleanSource = true
        )
        renderOverlayAfterAnchor(halalifyLatency)
    }

    fun runFullSweep(
        cleanBitmap: Bitmap,
        windowBounds: Rect,
        captureGen: Long,
        captureTimestamp: Long,
        dtX: Float,
        dtY: Float,
        frameWidth: Int,
        frameHeight: Int,
        adaptiveIntervalMs: Long,
        isActive: () -> Boolean,
        isCurrentGen: (Long) -> Boolean,
        detector: HalalifyGenderDetector?,
        kltTracker: KltOpticalFlowTracker?
    ) {
        if (!isActive() || !isCurrentGen(captureGen)) return
        if (detector == null || !detector.isInitialized) return

        val cleanAspect = cleanBitmap.height.toFloat() / cleanBitmap.width.toFloat().coerceAtLeast(1f)
        val stagesToSweep = if (cleanAspect >= 1.4f) listOf(0, 1, 2) else listOf(0)

        val (physicalW, physicalH) = InferenceBitmapPool.getPhysicalScreenSize(context)
        val geom = WindowScaleGeometry.from(windowBounds, frameWidth, frameHeight, physicalW, physicalH, dtX, dtY)

        val allFemaleDetections = mutableListOf<HalalifyDetection>()
        val allMappedBoxes = mutableListOf<RectF>()

        val startSweep = SystemClock.elapsedRealtime()
        for (stage in stagesToSweep) {
            val (cropOffsetY, cropH, detections) = runStage(cleanBitmap, stage, detector)
            val femaleDetections = detections.filter { it.isFemale }
            allFemaleDetections.addAll(femaleDetections)
            allMappedBoxes.addAll(
                mapDetectionsToScreen(femaleDetections, cleanBitmap.height, cropOffsetY, cropH, geom, frameWidth, frameHeight)
            )
        }

        val sweepInfMs = SystemClock.elapsedRealtime() - startSweep
        metricsTracker.recordInferenceCompleted(sweepInfMs, SystemClock.elapsedRealtime())
        metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
        onMetricsUpdated(metricsTracker.snapshot())

        notifyDetectionUpdated(allFemaleDetections)

        val mergedBoxes = KltMathHelper.mergeBoxesSpatially(allMappedBoxes, 40f / frameHeight)
        val tileNormRect = TrackedModestyBox.createRectF(0f, 0f, 1f, 1f)

        kltTracker?.updateAnchorsCrossTile(
            detections = mergedBoxes,
            tileNormRect = tileNormRect,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            timestampMs = captureTimestamp,
            isCleanSource = true
        )
        renderOverlayAfterAnchor(0L)
    }

    private fun runStage(
        cleanBitmap: Bitmap,
        stage: Int,
        detector: HalalifyGenderDetector
    ): Triple<Int, Int, List<HalalifyDetection>> {
        val (inputToDetect, cropOffsetY, cropH) = when (stage) {
            1 -> {
                val h = (cleanBitmap.height * 0.60f).toInt().coerceAtLeast(1)
                Triple(Bitmap.createBitmap(cleanBitmap, 0, 0, cleanBitmap.width, h), 0, h)
            }
            2 -> {
                val h = (cleanBitmap.height * 0.60f).toInt().coerceAtLeast(1)
                val topY = (cleanBitmap.height - h).coerceAtLeast(0)
                Triple(Bitmap.createBitmap(cleanBitmap, 0, topY, cleanBitmap.width, h), topY, h)
            }
            else -> Triple(cleanBitmap, 0, cleanBitmap.height)
        }

        val detections = try {
            detector.detect(inputToDetect)
        } finally {
            if (inputToDetect !== cleanBitmap) {
                try {
                    inputToDetect.recycle()
                } catch (_: Exception) {}
            }
        }
        return Triple(cropOffsetY, cropH, detections)
    }

    private fun mapDetectionsToScreen(
        detections: List<HalalifyDetection>,
        cleanHeight: Int,
        cropOffsetY: Int,
        cropH: Int,
        geom: WindowScaleGeometry,
        frameWidth: Int,
        frameHeight: Int
    ): List<RectF> = detections.map { det ->
        val boxLeftNorm = det.boundingBox.left
        val boxRightNorm = det.boundingBox.right
        val boxTopNorm = (cropOffsetY + det.boundingBox.top * cropH) / cleanHeight.toFloat()
        val boxBottomNorm = (cropOffsetY + det.boundingBox.bottom * cropH) / cleanHeight.toFloat()

        val pxL = geom.scaledWinLeft + (boxLeftNorm * geom.scaledWinWidth) + geom.dtX
        val pxT = geom.scaledWinTop + (boxTopNorm * geom.scaledWinHeight) + geom.dtY
        val pxR = geom.scaledWinLeft + (boxRightNorm * geom.scaledWinWidth) + geom.dtX
        val pxB = geom.scaledWinTop + (boxBottomNorm * geom.scaledWinHeight) + geom.dtY

        val normL = (pxL / frameWidth).coerceIn(0f, 1f)
        val normT = (pxT / frameHeight).coerceIn(0f, 1f)
        val normR = (pxR / frameWidth).coerceIn(normL + 0.001f, 1f)
        val normB = (pxB / frameHeight).coerceIn(normT + 0.001f, 1f)
        TrackedModestyBox.createRectF(normL, normT, normR, normB)
    }

    private data class WindowScaleGeometry(
        val scaledWinLeft: Float,
        val scaledWinTop: Float,
        val scaledWinWidth: Float,
        val scaledWinHeight: Float,
        val dtX: Float,
        val dtY: Float
    ) {
        companion object {
            fun from(
                windowBounds: Rect,
                frameWidth: Int,
                frameHeight: Int,
                physicalW: Int,
                physicalH: Int,
                dtX: Float,
                dtY: Float
            ): WindowScaleGeometry {
                val scaleX = frameWidth.toFloat() / physicalW.toFloat().coerceAtLeast(1f)
                val scaleY = frameHeight.toFloat() / physicalH.toFloat().coerceAtLeast(1f)
                return WindowScaleGeometry(
                    scaledWinLeft = windowBounds.left * scaleX,
                    scaledWinTop = windowBounds.top * scaleY,
                    scaledWinWidth = (windowBounds.right - windowBounds.left) * scaleX,
                    scaledWinHeight = (windowBounds.bottom - windowBounds.top) * scaleY,
                    dtX = dtX,
                    dtY = dtY
                )
            }
        }
    }

    companion object {
        private const val TAG = "CleanBitmapInference"
    }
}
