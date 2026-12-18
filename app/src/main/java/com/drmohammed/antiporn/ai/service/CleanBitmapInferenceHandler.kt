package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import com.drmohammed.antiporn.ai.core.inference.HalalifyGenderDetector
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import com.drmohammed.antiporn.ai.core.pipeline.ActivityCheckResult
import com.drmohammed.antiporn.ai.core.pipeline.BitmapFrameActivityDetector
import com.drmohammed.antiporn.ai.core.pipeline.CropDHashCache
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropRect
import com.drmohammed.antiporn.ai.core.pipeline.VisualRoiPreFilter
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsTracker
import com.drmohammed.antiporn.ai.core.tracking.KltMathHelper
import com.drmohammed.antiporn.ai.core.tracking.KltOpticalFlowTracker
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import timber.log.Timber

/**
 * Executes atomic per-frame ROI Halalify inference on clean Accessibility window bitmaps,
 * gated by [BitmapFrameActivityDetector] and [VisualRoiPreFilter], and maps detections
 * accurately into normalized 2D screen coordinates.
 */
internal class CleanBitmapInferenceHandler(
    private val context: Context,
    private val metricsTracker: VisionAiMetricsTracker,
    private val onMetricsUpdated: (VisionAiMetricsSnapshot) -> Unit,
    private val notifyDetectionUpdated: (List<HalalifyDetection>) -> Unit,
    private val renderOverlayAfterAnchor: (halalifyLatency: Long) -> Unit,
    private val retainActiveOverlay: () -> Unit = {},
    private val clearOverlayImmediately: () -> Unit = {},
    private val activityDetector: BitmapFrameActivityDetector = BitmapFrameActivityDetector(),
    private val roiPreFilter: VisualRoiPreFilter = VisualRoiPreFilter(),
    private val sceneCommitLock: Any = Any(),
    private val physicalScreenSizeProvider: () -> Pair<Int, Int> = { InferenceBitmapPool.getPhysicalScreenSize(context) },
    private val nowElapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val onInferenceAttemptStarted: (String) -> Unit = {},
    private val onInferenceAttemptFinished: () -> Unit = {},
    private val onInferenceAttemptSucceeded: () -> Unit = {},
    private val onInferenceAttemptError: (String, Throwable) -> Unit = { _, _ -> },
    private val cropDHashCache: CropDHashCache = CropDHashCache(),
    private val onStaticScreenCallback: () -> Unit = {}
) {
    @Volatile
    var maxCropsOverride: Int? = null

    @Volatile
    private var pendingTextSkipVerification: Boolean = false

    @Volatile
    private var firstTextSkipElapsedMs: Long = 0L

    val consecutiveStaticSkips: Int
        get() = activityDetector.consecutiveStaticSkips

    fun clearCropCache() {
        cropDHashCache.clear()
    }

    fun resetPipelineState() {
        activityDetector.reset()
        roiPreFilter.reset()
        cropDHashCache.clear()
        pendingTextSkipVerification = false
        firstTextSkipElapsedMs = 0L
    }

    fun forceNextFrameScan() {
        activityDetector.forceNextFrame()
        pendingTextSkipVerification = false
        firstTextSkipElapsedMs = 0L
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
        val effectiveMaxCrops = maxCropsOverride?.let { minOf(PERIODIC_MAX_CROPS, it.coerceAtLeast(1)) }
            ?: PERIODIC_MAX_CROPS
        runAtomicRoiInference(
            cleanBitmap = cleanBitmap,
            windowBounds = windowBounds,
            captureGen = captureGen,
            captureTimestamp = captureTimestamp,
            dtX = dtX,
            dtY = dtY,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            adaptiveIntervalMs = adaptiveIntervalMs,
            isActive = isActive,
            isCurrentGen = isCurrentGen,
            detector = detector,
            kltTracker = kltTracker,
            forceScan = false,
            maxCrops = effectiveMaxCrops
        )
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
        val effectiveMaxCrops = maxCropsOverride
            ?.takeIf { it < PERIODIC_MAX_CROPS }
            ?.let { minOf(FULL_SWEEP_MAX_CROPS, it.coerceAtLeast(1)) }
            ?: FULL_SWEEP_MAX_CROPS
        runAtomicRoiInference(
            cleanBitmap = cleanBitmap,
            windowBounds = windowBounds,
            captureGen = captureGen,
            captureTimestamp = captureTimestamp,
            dtX = dtX,
            dtY = dtY,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            adaptiveIntervalMs = adaptiveIntervalMs,
            isActive = isActive,
            isCurrentGen = isCurrentGen,
            detector = detector,
            kltTracker = kltTracker,
            forceScan = true,
            maxCrops = effectiveMaxCrops
        )
    }

    private fun runAtomicRoiInference(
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
        kltTracker: KltOpticalFlowTracker?,
        forceScan: Boolean,
        maxCrops: Int
    ) {
        if (!isActive() || !isCurrentGen(captureGen)) return
        if (cleanBitmap.isRecycled || cleanBitmap.width <= 0 || cleanBitmap.height <= 0) {
            safeLogW("Clean bitmap recycled or invalid dimensions, skipping inference")
            metricsTracker.recordBitmapConversionFailure()
            return
        }
        if (detector == null || !detector.isInitialized) {
            safeLogW("Halalify detector not ready, skipping clean bitmap inference")
            return
        }

        runAtomicPipeline(
            cleanWidth = cleanBitmap.width,
            cleanHeight = cleanBitmap.height,
            windowBounds = windowBounds,
            captureGen = captureGen,
            captureTimestamp = captureTimestamp,
            dtX = dtX,
            dtY = dtY,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            adaptiveIntervalMs = adaptiveIntervalMs,
            isActive = isActive,
            isCurrentGen = isCurrentGen,
            kltTracker = kltTracker,
            forceScan = forceScan,
            maxCrops = maxCrops,
            evaluateActivity = { shortHeartbeat ->
                activityDetector.evaluate(
                    bitmap = cleanBitmap,
                    nowElapsedMs = captureTimestamp,
                    shortHeartbeatActive = shortHeartbeat
                )
            },
            extractRois = { limit ->
                roiPreFilter.extractRois(cleanBitmap, maxCrops = limit)
            },
            detectCrop = { crop ->
                val delegateName = detector.activeDelegateName
                onInferenceAttemptStarted(delegateName)
                try {
                    val result = detector.detectRegion(
                        inputBitmap = cleanBitmap,
                        cropLeft = crop.left,
                        cropTop = crop.top,
                        cropRight = crop.right,
                        cropBottom = crop.bottom
                    )
                    onInferenceAttemptSucceeded()
                    result
                } catch (t: Throwable) {
                    onInferenceAttemptError(delegateName, t)
                    throw t
                } finally {
                    onInferenceAttemptFinished()
                }
            },
            computeCropDHash = { crop ->
                cropDHashCache.computeDHash(cleanBitmap, crop.left, crop.top, crop.right, crop.bottom)
            }
        )
    }

    internal fun runAtomicPipeline(
        cleanWidth: Int,
        cleanHeight: Int,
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
        kltTracker: KltOpticalFlowTracker?,
        forceScan: Boolean,
        maxCrops: Int,
        evaluateActivity: (shortHeartbeatActive: Boolean) -> ActivityCheckResult,
        extractRois: (maxCrops: Int) -> com.drmohammed.antiporn.ai.core.pipeline.RoiFilterResult,
        detectCrop: (RoiCropRect) -> List<HalalifyDetection>,
        computeCropDHash: ((RoiCropRect) -> Long)? = null
    ) {
        if (!isActive() || !isCurrentGen(captureGen)) return
        if (cleanWidth <= 0 || cleanHeight <= 0) {
            safeLogW("Invalid clean frame dimensions ($cleanWidth x $cleanHeight), skipping inference")
            metricsTracker.recordBitmapConversionFailure()
            return
        }

        val hasDyingTracks = kltTracker?.hasUnmatchedCleanTracks() == true
        val activityResult = if (forceScan || hasDyingTracks) {
            activityDetector.forceNextFrame()
            evaluateActivity(false)
        } else {
            evaluateActivity(pendingTextSkipVerification)
        }

        if (activityResult == ActivityCheckResult.UNCHANGED) {
            metricsTracker.recordSkippedStaticFrame()
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            onMetricsUpdated(metricsTracker.snapshot())
            kltTracker?.renewHealthyTrackTimestamps(captureTimestamp)
            retainActiveOverlay()
            onStaticScreenCallback()
            return
        }

        val isHeartbeatTrigger = activityResult == ActivityCheckResult.CHANGED_HEARTBEAT
        val verificationDueByTime = pendingTextSkipVerification &&
            firstTextSkipElapsedMs > 0L &&
            (captureTimestamp - firstTextSkipElapsedMs >= BitmapFrameActivityDetector.DEFAULT_SHORT_VERIFICATION_HEARTBEAT_MS)
        val isShortVerificationTrigger =
            !forceScan && pendingTextSkipVerification && (isHeartbeatTrigger || verificationDueByTime)
        val hasActiveTracks = kltTracker?.hasActiveTracks() == true

        val crops: List<RoiCropRect> = if (isShortVerificationTrigger) {
            pendingTextSkipVerification = false
            firstTextSkipElapsedMs = 0L
            roiPreFilter.reset()
            roiPreFilter.buildFullFrameFallbackCrops(cleanWidth, cleanHeight)
        } else {
            val preFilterStartNs = System.nanoTime()
            val roiResult = extractRois(maxCrops)
            val preFilterMicros = (System.nanoTime() - preFilterStartNs) / 1000L
            metricsTracker.recordPreFilterDurationMicros(preFilterMicros)

            if (roiResult.isTextOrBlankOnly) {
                if (!isActive() || !isCurrentGen(captureGen)) return
                if (hasActiveTracks) {
                    // Never drop an active verified blur solely from heuristic pre-filter; confirm with YOLO first.
                    pendingTextSkipVerification = false
                    firstTextSkipElapsedMs = 0L
                    roiPreFilter.buildFullFrameFallbackCrops(cleanWidth, cleanHeight)
                } else {
                    if (!isHeartbeatTrigger) {
                        if (!pendingTextSkipVerification) {
                            firstTextSkipElapsedMs = captureTimestamp
                        }
                        pendingTextSkipVerification = true
                    }
                    metricsTracker.recordSkippedTextOnlyFrame()
                    metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                    onMetricsUpdated(metricsTracker.snapshot())
                    synchronized(sceneCommitLock) {
                        if (!isActive() || !isCurrentGen(captureGen)) return
                        notifyDetectionUpdated(emptyList())
                        clearOverlayImmediately()
                    }
                    return
                }
            } else {
                pendingTextSkipVerification = false
                firstTextSkipElapsedMs = 0L
                roiResult.crops
            }
        }

        if (crops.isEmpty()) {
            safeLogW("ROI pre-filter returned empty crop list, skipping inference")
            return
        }

        val (physicalW, physicalH) = physicalScreenSizeProvider()
        val allFemaleDetections = ArrayList<HalalifyDetection>(8)
        val allMappedBoxes = ArrayList<RectF>(8)
        val allMappedConfidences = ArrayList<Float>(8)

        val startInf = nowElapsedMsProvider()
        for (crop in crops) {
            if (!isActive() || !isCurrentGen(captureGen)) return
            val dHash = computeCropDHash?.invoke(crop) ?: 0L
            val cachedDetections = if (dHash != 0L) {
                cropDHashCache.lookup(dHash, crop.width, crop.height, captureTimestamp)
            } else {
                null
            }
            val detections = if (cachedDetections != null) {
                cachedDetections
            } else {
                detectCrop(crop).also { freshDetections ->
                    if (dHash != 0L) {
                        cropDHashCache.put(dHash, crop.width, crop.height, freshDetections, captureTimestamp)
                    }
                }
            }
            val femaleDetections = detections.filter { it.isFemale }
            allFemaleDetections.addAll(femaleDetections)
            val mapped = mapCropDetectionsToScreen(
                detections = femaleDetections,
                cleanWidth = cleanWidth,
                cleanHeight = cleanHeight,
                crop = crop,
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH,
                dtX = dtX,
                dtY = dtY
            )
            allMappedBoxes.addAll(mapped)
            for (i in femaleDetections.indices) {
                allMappedConfidences.add(femaleDetections[i].confidence)
            }
        }

        val totalInfMs = (nowElapsedMsProvider() - startInf).coerceAtLeast(0L)

        synchronized(sceneCommitLock) {
            if (!isActive() || !isCurrentGen(captureGen)) return

            metricsTracker.recordInferenceCompleted(totalInfMs, nowElapsedMsProvider())
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            onMetricsUpdated(metricsTracker.snapshot())
            notifyDetectionUpdated(allFemaleDetections)

            val safeFrameH = frameHeight.coerceAtLeast(1)
            val (nmsBoxes, nmsConfidences) = applyCrossCropNms(
                boxes = allMappedBoxes,
                confidences = allMappedConfidences,
                iouThreshold = CROSS_CROP_NMS_IOU_THRESHOLD
            )
            val (mergedBoxes, mergedConfidences) = KltMathHelper.mergeBoxesSpatiallyWithConfidences(
                boxes = nmsBoxes,
                confidences = nmsConfidences,
                maxGapNorm = 40f / safeFrameH
            )
            val windowNormRect = computeWindowNormRect(
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH
            )

            kltTracker?.updateAnchorsCrossTile(
                detections = mergedBoxes,
                tileNormRect = windowNormRect,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMs = captureTimestamp,
                isCleanSource = true,
                confidences = mergedConfidences
            )
            renderOverlayAfterAnchor(totalInfMs)
        }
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
                val safePhysicalW = physicalW.coerceAtLeast(1)
                val safePhysicalH = physicalH.coerceAtLeast(1)
                val scaleX = frameWidth.toFloat() / safePhysicalW.toFloat()
                val scaleY = frameHeight.toFloat() / safePhysicalH.toFloat()
                val hasValidBounds = windowBounds.right > windowBounds.left && windowBounds.bottom > windowBounds.top
                val winL = if (hasValidBounds) windowBounds.left else 0
                val winT = if (hasValidBounds) windowBounds.top else 0
                val winW = if (hasValidBounds) (windowBounds.right - windowBounds.left) else safePhysicalW
                val winH = if (hasValidBounds) (windowBounds.bottom - windowBounds.top) else safePhysicalH
                return WindowScaleGeometry(
                    scaledWinLeft = winL * scaleX,
                    scaledWinTop = winT * scaleY,
                    scaledWinWidth = winW * scaleX,
                    scaledWinHeight = winH * scaleY,
                    dtX = dtX,
                    dtY = dtY
                )
            }
        }
    }

    companion object {
        private const val TAG = "CleanBitmapInference"
        internal const val PERIODIC_MAX_CROPS = 2
        internal const val FULL_SWEEP_MAX_CROPS = 3
        internal const val CROSS_CROP_NMS_IOU_THRESHOLD = 0.45f

        internal fun applyCrossCropNms(
            boxes: List<RectF>,
            confidences: List<Float>,
            iouThreshold: Float = CROSS_CROP_NMS_IOU_THRESHOLD
        ): Pair<List<RectF>, List<Float>> {
            if (boxes.size <= 1) return boxes to confidences
            val order = boxes.indices.sortedByDescending { confidences.getOrNull(it) ?: 0f }
            val keptBoxes = ArrayList<RectF>(boxes.size)
            val keptConfidences = ArrayList<Float>(boxes.size)
            for (idx in order) {
                val candidate = boxes[idx]
                var suppressed = false
                for (k in keptBoxes.indices) {
                    if (KltMathHelper.calculateIoU(candidate, keptBoxes[k]) >= iouThreshold) {
                        suppressed = true
                        break
                    }
                }
                if (!suppressed) {
                    keptBoxes.add(candidate)
                    keptConfidences.add(confidences.getOrNull(idx) ?: 0f)
                }
            }
            return keptBoxes to keptConfidences
        }

        private fun safeLogW(msg: String) {
            try {
                Timber.tag(TAG).w(msg)
            } catch (_: RuntimeException) {
                // Ignore in unmocked unit test environments
            } catch (_: LinkageError) {
                // Ignore in unmocked JVM environments
            }
        }

        internal fun mapCropDetectionsToScreen(
            detections: List<HalalifyDetection>,
            cleanWidth: Int,
            cleanHeight: Int,
            crop: RoiCropRect,
            windowBounds: Rect,
            frameWidth: Int,
            frameHeight: Int,
            physicalW: Int,
            physicalH: Int,
            dtX: Float,
            dtY: Float
        ): List<RectF> {
            val clamped = HalalifyGenderDetector.clampCropBounds(
                cropLeft = crop.left,
                cropTop = crop.top,
                cropRight = crop.right,
                cropBottom = crop.bottom,
                bitmapWidth = cleanWidth,
                bitmapHeight = cleanHeight
            ) ?: return emptyList()
            val cropL = clamped[0]
            val cropT = clamped[1]
            val cropW = clamped[2] - cropL
            val cropH = clamped[3] - cropT

            val safeCleanW = cleanWidth.coerceAtLeast(1).toFloat()
            val safeCleanH = cleanHeight.coerceAtLeast(1).toFloat()
            val safeFrameW = frameWidth.coerceAtLeast(1).toFloat()
            val safeFrameH = frameHeight.coerceAtLeast(1).toFloat()
            val geom = WindowScaleGeometry.from(
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH,
                dtX = dtX,
                dtY = dtY
            )

            return detections.map { det ->
                val boxLeftNorm = (cropL + det.boundingBox.left * cropW) / safeCleanW
                val boxRightNorm = (cropL + det.boundingBox.right * cropW) / safeCleanW
                val boxTopNorm = (cropT + det.boundingBox.top * cropH) / safeCleanH
                val boxBottomNorm = (cropT + det.boundingBox.bottom * cropH) / safeCleanH

                val pxL = geom.scaledWinLeft + (boxLeftNorm * geom.scaledWinWidth) + geom.dtX
                val pxT = geom.scaledWinTop + (boxTopNorm * geom.scaledWinHeight) + geom.dtY
                val pxR = geom.scaledWinLeft + (boxRightNorm * geom.scaledWinWidth) + geom.dtX
                val pxB = geom.scaledWinTop + (boxBottomNorm * geom.scaledWinHeight) + geom.dtY

                val normL = (pxL / safeFrameW).coerceIn(0f, 0.999f)
                val normT = (pxT / safeFrameH).coerceIn(0f, 0.999f)
                val normR = (pxR / safeFrameW).coerceIn(normL + 0.001f, 1f)
                val normB = (pxB / safeFrameH).coerceIn(normT + 0.001f, 1f)
                TrackedModestyBox.createRectF(normL, normT, normR, normB)
            }
        }

        internal fun computeWindowNormRect(
            windowBounds: Rect,
            frameWidth: Int,
            frameHeight: Int,
            physicalW: Int,
            physicalH: Int
        ): RectF {
            val safeFrameW = frameWidth.coerceAtLeast(1).toFloat()
            val safeFrameH = frameHeight.coerceAtLeast(1).toFloat()
            val geom = WindowScaleGeometry.from(
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH,
                dtX = 0f,
                dtY = 0f
            )
            val winNormL = (geom.scaledWinLeft / safeFrameW).coerceIn(0f, 0.999f)
            val winNormR = ((geom.scaledWinLeft + geom.scaledWinWidth) / safeFrameW).coerceIn(winNormL + 0.001f, 1f)
            val winNormT = (geom.scaledWinTop / safeFrameH).coerceIn(0f, 0.999f)
            val winNormB = ((geom.scaledWinTop + geom.scaledWinHeight) / safeFrameH).coerceIn(winNormT + 0.001f, 1f)
            return TrackedModestyBox.createRectF(winNormL, winNormT, winNormR, winNormB)
        }
    }
}
