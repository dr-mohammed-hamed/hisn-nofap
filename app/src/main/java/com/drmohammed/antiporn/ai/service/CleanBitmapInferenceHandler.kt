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
import com.drmohammed.antiporn.ai.core.pipeline.RoiCropGeometry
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
    private val onStaticScreenCallback: () -> Unit = {},
    private val onCleanSceneCut: (Long) -> Long? = { it }
) {
    enum class EvaluationOutcome {
        CONFIRMED_CLEAN_NEGATIVE,
        POSITIVE_DETECTIONS,
        SKIPPED_TEXT_ONLY,
        SKIPPED_NO_ROI,
        SKIPPED_CACHED,
        SKIPPED_STATIC,
        CAPTURE_ERROR
    }

    @Volatile
    var maxCropsOverride: Int? = null

    @Volatile
    var lastOutcome: EvaluationOutcome = EvaluationOutcome.SKIPPED_STATIC
        private set

    @Volatile
    var currentSensitivityKey: String = "BALANCED"

    @Volatile
    var currentCaptureSourceKey: String = "CLEAN_WINDOW"

    @Volatile
    var currentModelVersionKey: String = "default"

    @Volatile
    var disableCropCacheForLegacyMode: Boolean = false

    private val cleanSnapshotIdCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var portraitRetry: Pair<Long, RoiCropRect>? = null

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
        portraitRetry = null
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

        val hasPendingCandidates = kltTracker?.hasPendingCandidates() == true
        val hasDyingTracks = kltTracker?.hasUnmatchedCleanTracks() == true
        val bypassStaticAndCacheForConfirm = hasPendingCandidates || hasDyingTracks
        val activityResult = if (forceScan || bypassStaticAndCacheForConfirm) {
            activityDetector.forceNextFrame()
            evaluateActivity(false)
        } else {
            evaluateActivity(pendingTextSkipVerification)
        }

        if (activityResult == ActivityCheckResult.UNCHANGED) {
            lastOutcome = EvaluationOutcome.SKIPPED_STATIC
            metricsTracker.recordSkippedStaticFrame()
            metricsTracker.recordSkipReason(EvaluationOutcome.SKIPPED_STATIC.name)
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            onMetricsUpdated(metricsTracker.snapshot())
            kltTracker?.renewHealthyTrackTimestamps(captureTimestamp)
            retainActiveOverlay()
            onStaticScreenCallback()
            return
        }

        val hardCut = activityDetector.lastHardCutDetected && !disableCropCacheForLegacyMode
        val frameGeneration = if (hardCut) {
            val next = onCleanSceneCut(captureGen) ?: return
            cropDHashCache.clear()
            roiPreFilter.reset()
            forceNextFrameScan()
            next
        } else captureGen
        val isHeartbeatTrigger = activityResult == ActivityCheckResult.CHANGED_HEARTBEAT
        val verificationDueByTime = pendingTextSkipVerification &&
            firstTextSkipElapsedMs > 0L &&
            (captureTimestamp - firstTextSkipElapsedMs >= BitmapFrameActivityDetector.DEFAULT_SHORT_VERIFICATION_HEARTBEAT_MS)
        val isShortVerificationTrigger =
            !forceScan && pendingTextSkipVerification && (isHeartbeatTrigger || verificationDueByTime)
        val hasActiveTracks = kltTracker?.hasActiveTracks() == true

        val selectedCrops: List<RoiCropRect> = if (hardCut) {
            // Get one immediate whole-person prediction, then check detail even if the page settles.
            listOf(RoiCropRect(0, 0, cleanWidth, cleanHeight))
        } else if (isShortVerificationTrigger) {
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
                if (!isActive() || !isCurrentGen(frameGeneration)) return
                if (hasActiveTracks || hasPendingCandidates || forceScan) {
                    // Never drop an active verified blur, starve a pending candidate confirmation, or skip a forced scan solely from heuristic pre-filter.
                    pendingTextSkipVerification = false
                    firstTextSkipElapsedMs = 0L
                    roiPreFilter.buildFullFrameFallbackCrops(cleanWidth, cleanHeight)
                } else {
                    // Heuristic text-only skip is NOT a confirmed clean negative; never clear overlays or emit empty detections.
                    if (!isHeartbeatTrigger) {
                        if (!pendingTextSkipVerification) {
                            firstTextSkipElapsedMs = captureTimestamp
                        }
                        pendingTextSkipVerification = true
                    }
                    lastOutcome = EvaluationOutcome.SKIPPED_TEXT_ONLY
                    metricsTracker.recordSkippedTextOnlyFrame()
                    metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
                    onMetricsUpdated(metricsTracker.snapshot())
                    return
                }
            } else {
                pendingTextSkipVerification = false
                firstTextSkipElapsedMs = 0L
                roiResult.crops
            }
        }

        val portrait = if (maxCrops >= 2 && !disableCropCacheForLegacyMode && !isShortVerificationTrigger) {
            RoiCropGeometry.portraitOverview(selectedCrops)
        } else null
        // Reuse the two existing inference slots to see a subject crossing the split.
        val retry = portrait != null && portraitRetry == (frameGeneration to portrait) &&
            !forceScan && !hasActiveTracks && !hasPendingCandidates && !isHeartbeatTrigger
        val crops = if (retry && portrait != null) {
            val top = portrait.top + (portrait.height - portrait.width) / 2
            listOf(portrait, portrait.copy(top = top, bottom = top + portrait.width))
        } else selectedCrops
        if (crops.isEmpty()) {
            lastOutcome = EvaluationOutcome.SKIPPED_NO_ROI
            metricsTracker.recordSkipReason(EvaluationOutcome.SKIPPED_NO_ROI.name)
            safeLogW("ROI pre-filter returned empty crop list, skipping inference")
            return
        }

        val (physicalW, physicalH) = physicalScreenSizeProvider()
        val allFemaleDetections = ArrayList<HalalifyDetection>(8)
        val freshMappedBoxes = ArrayList<RectF>(8)
        val freshMappedConfidences = ArrayList<Float>(8)
        val freshInspectedCrops = ArrayList<RoiCropRect>(crops.size)
        val cachedOriginBatches = LinkedHashMap<Pair<Long, String>, Pair<ArrayList<RectF>, ArrayList<Float>>>()
        val boundsKey = "${windowBounds.left},${windowBounds.top},${windowBounds.right},${windowBounds.bottom}"
        val freshSnapshotId = cleanSnapshotIdCounter.incrementAndGet()
        var anyCacheHit = false
        var anyDetectorRun = false

        val startInf = nowElapsedMsProvider()
        for (crop in crops) {
            if (!isActive() || !isCurrentGen(frameGeneration)) return
            val sliceKey = "${crop.left},${crop.top},${crop.right},${crop.bottom}"
            val contextKey = CropDHashCache.CacheContextKey(
                sceneGenerationId = frameGeneration,
                boundsKey = boundsKey,
                sensitivity = currentSensitivityKey,
                captureSource = currentCaptureSourceKey,
                modelVersion = currentModelVersionKey
            )
            val dHash = computeCropDHash?.invoke(crop) ?: 0L
            val cachedResult = if (!disableCropCacheForLegacyMode && !forceScan && !hardCut && !retry &&
                !isHeartbeatTrigger && !bypassStaticAndCacheForConfirm && dHash != 0L) {
                cropDHashCache.lookupWithOrigin(dHash, crop.width, crop.height, captureTimestamp, contextKey)
                    ?.takeIf { it.sliceKey.isBlank() || it.sliceKey == sliceKey }
            } else {
                null
            }
            val detections = if (cachedResult != null) {
                anyCacheHit = true
                metricsTracker.recordSkipReason(EvaluationOutcome.SKIPPED_CACHED.name)
                cachedResult.detections
            } else {
                anyDetectorRun = true
                detectCrop(crop).also { freshDetections ->
                    if (!disableCropCacheForLegacyMode && dHash != 0L) {
                        cropDHashCache.put(
                            dHash = dHash,
                            cropWidth = crop.width,
                            cropHeight = crop.height,
                            detections = freshDetections,
                            nowMs = captureTimestamp,
                            contextKey = contextKey,
                            originInferenceId = freshSnapshotId,
                            sliceKey = sliceKey
                        )
                    }
                }
            }
            val femaleDetections = detections.filter { it.isFemale }
            allFemaleDetections.addAll(femaleDetections)
            val mappedWithConf = mapCropDetectionsWithConfidences(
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
            if (cachedResult != null) {
                // Keep cached detections strictly tied to their original inference ID & slice;
                // never add cached empty crops into freshInspectedCrops (prevents false absence eviction).
                val originKey = cachedResult.originInferenceId to cachedResult.sliceKey.ifBlank { sliceKey }
                val batch = cachedOriginBatches.getOrPut(originKey) {
                    ArrayList<RectF>(4) to ArrayList<Float>(4)
                }
                for ((box, conf) in mappedWithConf) {
                    batch.first.add(box)
                    batch.second.add(conf)
                }
            } else {
                freshInspectedCrops.add(crop)
                for ((box, conf) in mappedWithConf) {
                    freshMappedBoxes.add(box)
                    freshMappedConfidences.add(conf)
                }
            }
        }

        val totalInfMs = (nowElapsedMsProvider() - startInf).coerceAtLeast(0L)
        lastOutcome = when {
            allFemaleDetections.isNotEmpty() -> EvaluationOutcome.POSITIVE_DETECTIONS
            !anyDetectorRun && anyCacheHit -> EvaluationOutcome.SKIPPED_CACHED
            else -> EvaluationOutcome.CONFIRMED_CLEAN_NEGATIVE
        }

        if (!anyDetectorRun && anyCacheHit) {
            // Pure cache hit: never cast a new confirmation vote and never record absence.
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            onMetricsUpdated(metricsTracker.snapshot())
            if (hasActiveTracks) {
                retainActiveOverlay()
            }
            return
        }

        synchronized(sceneCommitLock) {
            if (!isActive() || !isCurrentGen(frameGeneration)) return

            portraitRetry = if (!retry && portrait != null && !anyCacheHit && allFemaleDetections.isEmpty()) {
                frameGeneration to portrait
            } else null
            metricsTracker.recordInferenceCompleted(totalInfMs, nowElapsedMsProvider())
            metricsTracker.setAdaptiveIntervalMs(adaptiveIntervalMs)
            onMetricsUpdated(metricsTracker.snapshot())
            notifyDetectionUpdated(allFemaleDetections)

            val safeFrameH = frameHeight.coerceAtLeast(1)
            val windowNormRect = computeWindowNormRect(
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH
            )
            // Compute absence-eligible crop rects strictly from FRESH detector evaluations.
            val freshInspectedCropNormRects = computeInspectedCropNormRects(
                crops = freshInspectedCrops,
                cleanWidth = cleanWidth,
                cleanHeight = cleanHeight,
                windowBounds = windowBounds,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                physicalW = physicalW,
                physicalH = physicalH,
                dtX = dtX,
                dtY = dtY
            )
            val (nmsBoxes, nmsConfidences) = applyCrossCropNms(
                boxes = freshMappedBoxes,
                confidences = freshMappedConfidences,
                iouThreshold = CROSS_CROP_NMS_IOU_THRESHOLD
            )
            val (mergedBoxes, mergedConfidences) = KltMathHelper.mergeBoxesSpatiallyWithConfidences(
                boxes = nmsBoxes,
                confidences = nmsConfidences,
                maxGapNorm = 40f / safeFrameH
            )
            // 1. Apply FRESH detections + fresh-only absence evidence under freshSnapshotId.
            kltTracker?.updateAnchorsCrossTile(
                detections = mergedBoxes,
                tileNormRect = windowNormRect,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                timestampMs = captureTimestamp,
                isCleanSource = true,
                confidences = mergedConfidences,
                snapshotId = freshSnapshotId,
                contentBoundsNorm = windowNormRect,
                inspectedCropNormRects = freshInspectedCropNormRects
            )
            // 2. Re-project any cached positive detections strictly under their ORIGINAL originInferenceId
            //    with empty inspectedCropNormRects so they neither double-vote candidates nor evict confirmed tracks.
            for ((originKey, batch) in cachedOriginBatches) {
                if (batch.first.isEmpty()) continue
                val (cNmsBoxes, cNmsConfs) = applyCrossCropNms(batch.first, batch.second, CROSS_CROP_NMS_IOU_THRESHOLD)
                val (cMergedBoxes, cMergedConfs) = KltMathHelper.mergeBoxesSpatiallyWithConfidences(
                    boxes = cNmsBoxes,
                    confidences = cNmsConfs,
                    maxGapNorm = 40f / safeFrameH
                )
                kltTracker?.updateAnchorsCrossTile(
                    detections = cMergedBoxes,
                    tileNormRect = windowNormRect,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    timestampMs = captureTimestamp,
                    isCleanSource = true,
                    confidences = cMergedConfs,
                    snapshotId = originKey.first,
                    sliceKey = originKey.second,
                    contentBoundsNorm = windowNormRect,
                    inspectedCropNormRects = emptyList()
                )
            }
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
        ): List<RectF> = mapCropDetectionsWithConfidences(
            detections, cleanWidth, cleanHeight, crop, windowBounds,
            frameWidth, frameHeight, physicalW, physicalH, dtX, dtY
        ).map { it.first }

        internal fun mapCropDetectionsWithConfidences(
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
        ): List<Pair<RectF, Float>> {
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

            return detections.mapNotNull { det ->
                val boxLeftNorm = (cropL + det.boundingBox.left * cropW) / safeCleanW
                val boxRightNorm = (cropL + det.boundingBox.right * cropW) / safeCleanW
                val boxTopNorm = (cropT + det.boundingBox.top * cropH) / safeCleanH
                val boxBottomNorm = (cropT + det.boundingBox.bottom * cropH) / safeCleanH

                val pxL = geom.scaledWinLeft + (boxLeftNorm * geom.scaledWinWidth) + geom.dtX
                val pxT = geom.scaledWinTop + (boxTopNorm * geom.scaledWinHeight) + geom.dtY
                val pxR = geom.scaledWinLeft + (boxRightNorm * geom.scaledWinWidth) + geom.dtX
                val pxB = geom.scaledWinTop + (boxBottomNorm * geom.scaledWinHeight) + geom.dtY

                if (!pxL.isFinite() || !pxT.isFinite() || !pxR.isFinite() || !pxB.isFinite()) {
                    return@mapNotNull null
                }

                // Reject boxes that moved completely outside the valid frame before clamping,
                // never turning an off-screen box into a phantom edge strip.
                if (pxR <= 0f || pxL >= safeFrameW || pxB <= 0f || pxT >= safeFrameH) {
                    return@mapNotNull null
                }

                val normL = (pxL / safeFrameW).coerceIn(0f, 0.999f)
                val normT = (pxT / safeFrameH).coerceIn(0f, 0.999f)
                val normR = (pxR / safeFrameW).coerceIn(normL + 0.001f, 1f)
                val normB = (pxB / safeFrameH).coerceIn(normT + 0.001f, 1f)
                TrackedModestyBox.createRectF(normL, normT, normR, normB) to det.confidence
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

        internal fun computeInspectedCropNormRects(
            crops: List<RoiCropRect>,
            cleanWidth: Int,
            cleanHeight: Int,
            windowBounds: Rect,
            frameWidth: Int,
            frameHeight: Int,
            physicalW: Int,
            physicalH: Int,
            dtX: Float,
            dtY: Float
        ): List<RectF> {
            val safeCleanW = cleanWidth.coerceAtLeast(1).toFloat()
            val safeCleanH = cleanHeight.coerceAtLeast(1).toFloat()
            val safeFrameW = frameWidth.coerceAtLeast(1).toFloat()
            val safeFrameH = frameHeight.coerceAtLeast(1).toFloat()
            val geom = WindowScaleGeometry.from(windowBounds, frameWidth, frameHeight, physicalW, physicalH, dtX, dtY)
            return crops.mapNotNull { crop ->
                val clamped = HalalifyGenderDetector.clampCropBounds(
                    crop.left, crop.top, crop.right, crop.bottom, cleanWidth, cleanHeight
                ) ?: return@mapNotNull null
                val lNorm = clamped[0] / safeCleanW
                val tNorm = clamped[1] / safeCleanH
                val rNorm = clamped[2] / safeCleanW
                val bNorm = clamped[3] / safeCleanH
                val pxL = geom.scaledWinLeft + (lNorm * geom.scaledWinWidth) + geom.dtX
                val pxT = geom.scaledWinTop + (tNorm * geom.scaledWinHeight) + geom.dtY
                val pxR = geom.scaledWinLeft + (rNorm * geom.scaledWinWidth) + geom.dtX
                val pxB = geom.scaledWinTop + (bNorm * geom.scaledWinHeight) + geom.dtY
                if (!pxL.isFinite() || !pxT.isFinite() || !pxR.isFinite() || !pxB.isFinite()) return@mapNotNull null
                if (pxR <= 0f || pxL >= safeFrameW || pxB <= 0f || pxT >= safeFrameH) return@mapNotNull null
                val normL = (pxL / safeFrameW).coerceIn(0f, 0.999f)
                val normT = (pxT / safeFrameH).coerceIn(0f, 0.999f)
                val normR = (pxR / safeFrameW).coerceIn(normL + 0.001f, 1f)
                val normB = (pxB / safeFrameH).coerceIn(normT + 0.001f, 1f)
                TrackedModestyBox.createRectF(normL, normT, normR, normB)
            }
        }
    }
}
