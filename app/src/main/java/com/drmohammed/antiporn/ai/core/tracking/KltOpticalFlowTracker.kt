package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import java.nio.ByteBuffer

/**
 * محرك تتبع التدفق البصري فائق السرعة والخالي تماماً من تخصيص الذاكرة (Zero-Allocation KLT Tracker).
 *
 * يعتمد على خوارزمية Pyramidal Lucas-Kanade الهرمية لتتبع صناديق الحياء (Modesty Boxes)
 * بدقة وسلاسة بين نبضات استدلال Halalify (60 FPS Tracking)، مما يمنع وميض وتذبذب التعتيم
 * مع استهلاك طاقة ضئيل للغاية للبطارية والمعالج.
 *
 * مميزات المحرك:
 * 1. Zero-Allocation في الحلقة الساخنة (Hot Loop): جميع مصفوفات الإضاءة والنقاط والدلتا محجوزة مسبقاً.
 * 2. هرم بصري ثنائي الطبقات (2-Level Image Pyramid) عبر [KltPyramidHelper] للتعامل مع القفزات والحركات السريعة.
 * 3. حل معادلات الحركة التكراري الدقيق عبر [KltSolver].
 * 4. حساب الوسيط الإحصائي (Median Filter) للإزاحة والمقياس (Scale) عبر [KltMathHelper].
 * 5. إرساء ذكي وتنعيم متبقي (Residual Smoothing) مع كاشف Halalify لمنع القفزات المفاجئة.
 */
class KltOpticalFlowTracker(
    private val windowRadius: Int = DEFAULT_WINDOW_RADIUS,
    private val maxIterations: Int = DEFAULT_MAX_ITERATIONS,
    private val minDeterminant: Float = DEFAULT_MIN_DETERMINANT,
    private val maxResidual: Float = DEFAULT_MAX_RESIDUAL,
    private val convergenceEpsilon: Float = DEFAULT_CONVERGENCE_EPSILON,
    private val minInliers: Int = DEFAULT_MIN_INLIERS,
    private val anchorIouThreshold: Float = DEFAULT_ANCHOR_IOU_THRESHOLD,
    private val anchorSmoothingAlpha: Float = DEFAULT_ANCHOR_SMOOTHING_ALPHA,
    var maxTtlMs: Long = DEFAULT_MAX_TTL_MS,
    private val scaleMinClamp: Float = DEFAULT_SCALE_MIN_CLAMP,
    private val scaleMaxClamp: Float = DEFAULT_SCALE_MAX_CLAMP,
    private val numPyramidLevels: Int = DEFAULT_PYRAMID_LEVELS
) {
    // معالج حل معادلات التدفق البصري Lucas-Kanade
    private val solver = KltSolver(
        windowRadius = windowRadius,
        maxIterations = maxIterations,
        minDeterminant = minDeterminant,
        maxResidual = maxResidual,
        convergenceEpsilon = convergenceEpsilon,
        numPyramidLevels = numPyramidLevels
    )

    // مصفوفات الإضاءة المحجوزة مسبقاً للهرم البصري رباعي الطبقات (L0..L3) Zero-Allocation
    private val prevPyramid = Array(MAX_PYRAMID_LEVELS) { ByteArray(0) }
    private val currPyramid = Array(MAX_PYRAMID_LEVELS) { ByteArray(0) }

    private val prevLuma: ByteArray get() = prevPyramid[0]
    private val currLuma: ByteArray get() = currPyramid[0]

    private val allocatedCapacities = IntArray(MAX_PYRAMID_LEVELS)
    private var lastFrameWidth: Int = 0
    private var lastFrameHeight: Int = 0
    private var hasPrevFrame: Boolean = false

    @Volatile
    var lastGlobalDeltaX: Float = 0f
        private set

    @Volatile
    var lastGlobalDeltaY: Float = 0f
        private set

    // قائمة المسارات النشطة
    private val activeTracks = ArrayList<TrackedModestyBox>(MAX_TRACKS)
    private val entryHysteresisHandler = KltEntryHysteresisHandler()
    private var nextTrackId: Int = 1

    @Volatile
    var instantConfidenceThreshold: Float = DEFAULT_INSTANT_CONFIDENCE_THRESHOLD
        set(value) {
            field = value
            entryHysteresisHandler.instantThreshold = value
        }

    @Volatile
    var candidateConfidenceThreshold: Float = TrackRetentionPolicy.DEFAULT_CANDIDATE_THRESHOLD
        set(value) {
            field = value
            entryHysteresisHandler.candidateThreshold = value
        }

    @Volatile
    var protectionLevel: com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel =
        com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.BALANCED
        set(value) {
            field = value
            entryHysteresisHandler.protectionLevel = value
        }

    @Volatile
    var enableEntryHysteresis: Boolean = true
        set(value) {
            field = value
            entryHysteresisHandler.enableEntryHysteresis = value
        }

    @Volatile
    private var activeMasks: List<MotionResolver.MaskRect> = emptyList()

    fun setActiveMasks(masks: List<MotionResolver.MaskRect>) {
        activeMasks = masks
    }

    @Synchronized
    fun hasPendingCandidates(): Boolean = entryHysteresisHandler.hasPendingCandidates()

    @Synchronized
    fun hasRenderableBoxes(): Boolean =
        activeTracks.isNotEmpty() ||
            entryHysteresisHandler.getProtectedCandidateBoxes(TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO).isNotEmpty()

    @Synchronized
    fun getInconclusiveCandidateCount(): Int = entryHysteresisHandler.inconclusiveCandidateCount

    // مصفوفات الخدش المؤقتة لتتبع الخلفية والحركة العامة والمحلية (Local Neighborhood Flow)
    private val scratchBgPointsX = FloatArray(MAX_BG_POINTS)
    private val scratchBgPointsY = FloatArray(MAX_BG_POINTS)
    private val scratchBgDeltasX = FloatArray(MAX_BG_POINTS)
    private val scratchBgDeltasY = FloatArray(MAX_BG_POINTS)
    private val scratchBgSortX = FloatArray(MAX_BG_POINTS)
    private val scratchBgSortY = FloatArray(MAX_BG_POINTS)
    private val scratchLocalDeltasX = FloatArray(MAX_BG_POINTS)
    private val scratchLocalDeltasY = FloatArray(MAX_BG_POINTS)

    @Volatile
    var lastGeneralChangeRatio: Float = 0f

    // مصفوفات الخدش المؤقتة للنقاط لتفادي أي Garbage Collection (Zero-Allocation)
    private val scratchPrevPointsX = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchPrevPointsY = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchCurrPointsX = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchCurrPointsY = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchPointValid = BooleanArray(MAX_POINTS_PER_BOX)
    private val scratchDeltasX = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchDeltasY = FloatArray(MAX_POINTS_PER_BOX)
    private val scratchScales = FloatArray(MAX_POINTS_PER_BOX * MAX_POINTS_PER_BOX)

    // مصفوفة خدش لإرجاع دلتا النقطة المفردة دون إنشاء كائنات
    private val scratchL0Delta = FloatArray(2)

    // مصفوفات خدش لمطابقة الإرساء (Anchoring)
    private val matchedDetectionFlags = BooleanArray(MAX_TRACKS)
    private val matchedTrackFlags = BooleanArray(MAX_TRACKS)
    private val scratchNormalizedDetections = Array(MAX_TRACKS) { RectF() }

    companion object {
        const val DEFAULT_WINDOW_RADIUS = 3 // نافذة 7x7
        const val DEFAULT_MAX_ITERATIONS = 4
        const val DEFAULT_MIN_DETERMINANT = 1.0f
        const val DEFAULT_MAX_RESIDUAL = 30.0f
        const val DEFAULT_CONVERGENCE_EPSILON = 0.01f
        const val DEFAULT_MIN_INLIERS = 4
        const val DEFAULT_ANCHOR_IOU_THRESHOLD = 0.30f
        const val DEFAULT_ANCHOR_SMOOTHING_ALPHA = 0.75f
        const val DEFAULT_MAX_TTL_MS = 2500L
        const val DEFAULT_SCALE_MIN_CLAMP = 0.95f
        const val DEFAULT_SCALE_MAX_CLAMP = 1.05f
        const val DEFAULT_PYRAMID_LEVELS = 5
        const val MAX_PYRAMID_LEVELS = 5
        const val DEFAULT_INSTANT_CONFIDENCE_THRESHOLD = 0.55f
        const val PENDING_CANDIDATE_TTL_MS = 1_500L
        const val PENDING_CONFIRM_IOU_THRESHOLD = 0.20f

        const val BG_GRID_X = 8
        const val BG_GRID_Y = 8
        const val MAX_BG_POINTS = BG_GRID_X * BG_GRID_Y

        const val GRID_SIDE = 5
        const val MAX_POINTS_PER_BOX = GRID_SIDE * GRID_SIDE // 25 نقطة
        const val MAX_TRACKS = 32
        const val MAX_BUFFER_DIM = 1920
    }

    /**
     * التحقق من وجود مسارات نشطة يتم تتبعها حالياً.
     */
    @Synchronized
    fun hasActiveTracks(): Boolean {
        return activeTracks.isNotEmpty()
    }

    /**
     * إرجاع عدد المسارات النشطة حالياً.
     */
    @Synchronized
    fun getActiveTrackCount(): Int {
        return activeTracks.size
    }

    /**
     * إرجاع نسخة آمنة ومتزامنة من المسارات النشطة الحالية لمنع التعديل المتزامن (Defensive Copy).
     */
    @Synchronized
    fun getActiveTracks(): List<TrackedModestyBox> {
        val copyList = ArrayList<TrackedModestyBox>(activeTracks.size)
        for (i in activeTracks.indices) {
            val t = activeTracks[i]
            copyList.add(
                t.copy(
                    boundingBox = TrackedModestyBox.createRectF(t.boundingBox.left, t.boundingBox.top, t.boundingBox.right, t.boundingBox.bottom),
                    rawBoundingBox = TrackedModestyBox.createRectF(t.rawBoundingBox.left, t.rawBoundingBox.top, t.rawBoundingBox.right, t.rawBoundingBox.bottom)
                )
            )
        }
        return copyList
    }

    /**
     * إرجاع صناديق الحياء النشطة مع نسبة توسيع الأمان كقائمة متزامنة وآمنة (Atomic Snapshot Read).
     * في مستويي STRICT/MAXIMUM يشمل أيضاً المرشحين المقبولين قيد التأكيد مع توسعة آمنة داخل حدود المحتوى.
     */
    @Synchronized
    fun getPaddedBoxes(
        paddingRatio: Float = TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO,
        outList: MutableList<RectF>? = null
    ): List<RectF> {
        val candidateBoxes = entryHysteresisHandler.getProtectedCandidateBoxes(paddingRatio)
        if (activeTracks.isEmpty() && candidateBoxes.isEmpty()) return emptyList()
        val result = outList ?: ArrayList<RectF>(activeTracks.size + candidateBoxes.size)
        if (outList != null) {
            outList.clear()
        }
        for (i in activeTracks.indices) {
            val padded = activeTracks[i].withSafetyPadding(paddingRatio)
            result.add(TrackedModestyBox.createRectF(padded.left, padded.top, padded.right, padded.bottom))
        }
        for (i in candidateBoxes.indices) {
            result.add(candidateBoxes[i])
        }
        return result
    }

    /**
     * مسح جميع المسارات النشطة وإعادة تعيين مخازن الإطارات السابقة (عند تغيير المشهد مثلاً).
     */
    @Synchronized
    fun flush() {
        activeTracks.clear()
        entryHysteresisHandler.clear()
        hasPrevFrame = false
        lastFrameWidth = 0
        lastFrameHeight = 0
        lastGlobalDeltaX = 0f
        lastGlobalDeltaY = 0f
    }

    /**
     * Translates active tracks and pending entry candidates inside [clipNormBounds]
     * (or all tracks if null) by normalized scroll delta `(dxNorm, dyNorm)` in 60Hz Standalone mode.
     */
    @Synchronized
    fun translateTracksInNormBounds(dxNorm: Float, dyNorm: Float, clipNormBounds: RectF? = null) {
        if (!dxNorm.isFinite() || !dyNorm.isFinite()) return
        if (dxNorm == 0f && dyNorm == 0f) return
        val fw = if (lastFrameWidth > 0) lastFrameWidth.toFloat() else 1f
        val fh = if (lastFrameHeight > 0) lastFrameHeight.toFloat() else 1f

        for (i in activeTracks.indices) {
            val track = activeTracks[i]
            val box = track.boundingBox
            if (!KltEntryHysteresisHandler.isCenterInsideNormBounds(box, clipNormBounds)) continue
            if (KltEntryHysteresisHandler.shiftClampedInNormBounds(box, dxNorm, dyNorm, clipNormBounds)) {
                syncRawBoundingBox(track, fw, fh)
            } else {
                track.confidence = 0f
            }
        }
        compactActiveTracks()
        entryHysteresisHandler.translateInNormBounds(dxNorm, dyNorm, clipNormBounds)
    }

    /**
     * Renews anchor timestamps for healthy tracks on confirmed static screens so KLT TTL
     * expiry cannot drop active blur boxes while static frames skip redundant inference.
     */
    @Synchronized
    fun renewHealthyTrackTimestamps(timestampMs: Long) {
        for (i in activeTracks.indices) {
            val track = activeTracks[i]
            if (track.confidence > 0.01f && track.ageFrames == 0) {
                track.lastAnchorTimestampMs = timestampMs
            }
        }
    }

    /**
     * Returns true only when an active track missed a clean-source anchor and is aging out
     * (without triggering on normal 60 FPS KLT optical-flow ageFrames increments).
     */
    @Synchronized
    fun hasUnmatchedCleanTracks(): Boolean =
        activeTracks.any { it.confidence > 0.01f && !it.wasMatchedInCurrentAnchor && it.ageFrames > 0 }

    /**
     * تهيئة أو إرساء صناديق التتبع من مخرجات كاشف Halalify.
     */
    @Synchronized
    fun initOrUpdateAnchors(detections: List<RectF>, frameWidth: Int, frameHeight: Int, timestampMs: Long) {
        initOrUpdateAnchorsInternal(detections, null, frameWidth, frameHeight, timestampMs)
    }

    /**
     * تحميل كشوفات Halalify المتضمنة لتصنيف الجنس مباشرة.
     */
    @Synchronized
    fun initOrUpdateAnchorsFromHalalify(
        detections: List<HalalifyDetection>,
        frameWidth: Int,
        frameHeight: Int,
        timestampMs: Long
    ) {
        if (detections.isEmpty()) {
            initOrUpdateAnchorsInternal(emptyList(), null, frameWidth, frameHeight, timestampMs)
            return
        }
        val boxes = ArrayList<RectF>(detections.size)
        val females = ArrayList<Boolean>(detections.size)
        for (i in detections.indices) {
            val d = detections[i]
            boxes.add(d.boundingBox)
            females.add(d.isFemale)
        }
        initOrUpdateAnchorsInternal(boxes, females, frameWidth, frameHeight, timestampMs)
    }

    /**
     * تحديث الإرساء المكاني عبر الشرائح (Cross-Tile Spatial Merge) وقفل الذاكرة ضد الصناديق الزومبي.
     */
    @Synchronized
    @JvmOverloads
    fun updateAnchorsCrossTile(
        detections: List<RectF>,
        tileNormRect: RectF,
        frameWidth: Int,
        frameHeight: Int,
        timestampMs: Long,
        isCleanSource: Boolean = false,
        confidences: List<Float>? = null,
        snapshotId: Long = TrackRetentionPolicy.UNSPECIFIED_SNAPSHOT_ID,
        sliceKey: String = "",
        contentBoundsNorm: RectF? = null,
        inspectedCropNormRects: List<RectF>? = null
    ) {
        initOrUpdateAnchorsInternal(
            detections = detections,
            isFemaleList = null,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            timestampMs = timestampMs,
            targetTileRect = tileNormRect,
            isCleanSource = isCleanSource,
            confidences = confidences,
            snapshotId = snapshotId,
            sliceKey = sliceKey,
            contentBoundsNorm = contentBoundsNorm,
            inspectedCropNormRects = inspectedCropNormRects
        )
    }

    /**
     * المنطق الجوهري لربط وإرساء المسارات بالكشوفات (Anchor Association & Smoothing).
     */
    private fun initOrUpdateAnchorsInternal(
        detections: List<RectF>,
        isFemaleList: List<Boolean>?,
        frameWidth: Int,
        frameHeight: Int,
        timestampMs: Long,
        targetTileRect: RectF? = null,
        isCleanSource: Boolean = false,
        confidences: List<Float>? = null,
        snapshotId: Long = TrackRetentionPolicy.UNSPECIFIED_SNAPSHOT_ID,
        sliceKey: String = "",
        contentBoundsNorm: RectF? = null,
        inspectedCropNormRects: List<RectF>? = null
    ) {
        val safeWidth = if (frameWidth > 0) frameWidth else 1
        val safeHeight = if (frameHeight > 0) frameHeight else 1
        val rawW = if (lastFrameWidth > 0) lastFrameWidth else safeWidth
        val rawH = if (lastFrameHeight > 0) lastFrameHeight else safeHeight

        for (track in activeTracks) {
            track.wasMatchedInCurrentAnchor = false
        }
        entryHysteresisHandler.pruneExpired(timestampMs)

        // 1. تحويل جميع الكشوفات الواردة إلى إحداثيات موحدة [0..1] مع تطبيق الدمج المكاني
        val (mergedDetections, mergedConfidences) = KltMathHelper.mergeBoxesSpatiallyWithConfidences(
            boxes = detections,
            confidences = confidences,
            maxGapNorm = 40f / safeHeight
        )
        val numDetections = minOf(mergedDetections.size, MAX_TRACKS)
        val numTracks = minOf(activeTracks.size, MAX_TRACKS)

        for (j in 0 until numDetections) {
            val d = mergedDetections[j]
            KltMathHelper.normalizeRect(d, safeWidth, safeHeight, scratchNormalizedDetections[j])
            matchedDetectionFlags[j] = false
        }
        for (i in 0 until numTracks) {
            matchedTrackFlags[i] = false
        }

        // 2. مطابقة جشعة (Greedy IoU Matching) لأعلى تقاطع IoU >= anchorIouThreshold
        while (true) {
            var bestIou = anchorIouThreshold
            var bestTrackIdx = -1
            var bestDetIdx = -1

            for (i in 0 until numTracks) {
                if (matchedTrackFlags[i]) continue
                val trackBox = activeTracks[i].boundingBox

                for (j in 0 until numDetections) {
                    if (matchedDetectionFlags[j]) continue
                    val detBox = scratchNormalizedDetections[j]

                    val iou = KltMathHelper.calculateIoU(trackBox, detBox)
                    if (iou > bestIou) {
                        bestIou = iou
                        bestTrackIdx = i
                        bestDetIdx = j
                    }
                }
            }

            if (bestTrackIdx >= 0 && bestDetIdx >= 0) {
                matchedTrackFlags[bestTrackIdx] = true
                matchedDetectionFlags[bestDetIdx] = true

                val track = activeTracks[bestTrackIdx]
                track.wasMatchedInCurrentAnchor = true
                val detBox = scratchNormalizedDetections[bestDetIdx]
                // Eliminate double-EMA lag on clean A11y captures
                val alpha = if (isCleanSource) 1.0f else anchorSmoothingAlpha

                // EMA Smoothing على الإحداثيات الموحدة مع حماية أطراف الشرائح (Tile Boundary Clipping Guard)
                val rawLeft = smoothCoordWithTileGuard(detBox.left, track.boundingBox.left, targetTileRect?.left, true, alpha)
                val rawTop = smoothCoordWithTileGuard(detBox.top, track.boundingBox.top, targetTileRect?.top, true, alpha)
                val rawRight = smoothCoordWithTileGuard(detBox.right, track.boundingBox.right, targetTileRect?.right, false, alpha)
                val rawBottom = smoothCoordWithTileGuard(detBox.bottom, track.boundingBox.bottom, targetTileRect?.bottom, false, alpha)

                val sLeft = rawLeft.coerceIn(0f, 0.999f)
                val sTop = rawTop.coerceIn(0f, 0.999f)
                val sRight = rawRight.coerceIn(sLeft + 0.001f, 1f)
                val sBottom = rawBottom.coerceIn(sTop + 0.001f, 1f)

                TrackedModestyBox.setRect(track.boundingBox, sLeft, sTop, sRight, sBottom)
                syncRawBoundingBox(track, rawW.toFloat(), rawH.toFloat())
                track.lastAnchorTimestampMs = timestampMs
                track.lastVerifiedStabilityMs = timestampMs
                val detConf = mergedConfidences.getOrNull(bestDetIdx) ?: track.detectionConfidence
                track.detectionConfidence = detConf
                track.trackingQuality = 1.0f
                track.confidence = 1.0f
                track.validInliers = MAX_POINTS_PER_BOX
                track.ageFrames = 0
                track.missedAnchorVotes = 0
                track.cleanAbsenceSnapshotIds.clear()
                if (contentBoundsNorm != null) {
                    track.containerBoundsNorm = TrackedModestyBox.createRectF(
                        contentBoundsNorm.left,
                        contentBoundsNorm.top,
                        contentBoundsNorm.right,
                        contentBoundsNorm.bottom
                    )
                }
            } else {
                break
            }
        }

        // 3. إنشاء مسارات جديدة للكشوفات التي لم تتطابق مع أي مسار قائم (نفس بوابة التأكيد على كلا المصدرين)
        for (j in 0 until numDetections) {
            if (!matchedDetectionFlags[j] && activeTracks.size < MAX_TRACKS) {
                val detBox = scratchNormalizedDetections[j]
                val detConfidence = mergedConfidences.getOrNull(j) ?: 1.0f
                val effectiveSliceKey = sliceKey.ifBlank {
                    targetTileRect?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: ""
                }
                if (!entryHysteresisHandler.confirmOrDefer(
                        detBox = detBox,
                        detConfidence = detConfidence,
                        timestampMs = timestampMs,
                        snapshotId = snapshotId,
                        sliceKey = effectiveSliceKey,
                        contentBoundsNorm = contentBoundsNorm
                    )
                ) {
                    continue
                }

                val rawLeft = detBox.left * rawW
                val rawTop = detBox.top * rawH
                val rawRight = detBox.right * rawW
                val rawBottom = detBox.bottom * rawH

                val isFemale = isFemaleList?.getOrNull(j) ?: true
                val newTrack = TrackedModestyBox(
                    id = nextTrackId++,
                    boundingBox = TrackedModestyBox.createRectF(detBox.left, detBox.top, detBox.right, detBox.bottom),
                    rawBoundingBox = TrackedModestyBox.createRectF(rawLeft, rawTop, rawRight, rawBottom),
                    confidence = 1.0f,
                    validInliers = MAX_POINTS_PER_BOX,
                    ageFrames = 0,
                    lastAnchorTimestampMs = timestampMs,
                    isFemale = isFemale,
                    wasMatchedInCurrentAnchor = true,
                    detectionConfidence = detConfidence,
                    trackingQuality = 1.0f,
                    lifecycleState = TrackRetentionPolicy.TrackLifecycleState.CONFIRMED,
                    lastVerifiedStabilityMs = timestampMs,
                    containerBoundsNorm = contentBoundsNorm?.let {
                        TrackedModestyBox.createRectF(it.left, it.top, it.right, it.bottom)
                    }
                )
                activeTracks.add(newTrack)
            }
        }

        // دمج المسارات النشطة مكانياً لتوحيد أجزاء الجسم المنفصلة (دون ضم شخصين متجاورين)
        mergeActiveTracksSpatially(safeHeight)

        // 4. مكافحة الصناديق الزومبي واعية الاحتواء عبر سياسة الاحتفاظ (TrackRetentionPolicy)
        val effectiveInspectedRects = when {
            inspectedCropNormRects != null -> inspectedCropNormRects
            targetTileRect != null -> listOf(targetTileRect)
            else -> emptyList()
        }
        if (effectiveInspectedRects.isNotEmpty()) {
            val masks = activeMasks
            for (track in activeTracks) {
                if (!track.wasMatchedInCurrentAnchor) {
                    val trackArea = KltMathHelper.calculateArea(track.boundingBox)
                    var bestCoverage = 0f
                    if (trackArea > 0f) {
                        for (r in effectiveInspectedRects.indices) {
                            val interArea = KltMathHelper.calculateIntersectionArea(track.boundingBox, effectiveInspectedRects[r])
                            val cov = interArea / trackArea
                            if (cov > bestCoverage) bestCoverage = cov
                        }
                    }

                    val ringChange = if (track.lastOuterRingChangeRatio < 0f && track.maxRingChangeSinceLastAnchor <= 0f) {
                        -1f
                    } else {
                        maxOf(track.lastOuterRingChangeRatio, track.maxRingChangeSinceLastAnchor)
                    }
                    if (!isCleanSource) {
                        track.maxRingChangeSinceLastAnchor = 0f
                    }
                    val cx = (track.boundingBox.left + track.boundingBox.right) * 0.5f
                    val cy = (track.boundingBox.top + track.boundingBox.bottom) * 0.5f
                    val occluded = track.isOccluded || masks.any { it.containsPoint(cx, cy) }
                    val pixelState = TrackRetentionPolicy.classifyProjectionPixelState(ringChange, occluded)

                    entryHysteresisHandler.retentionPolicy.evaluateMissedCoverage(
                        track = track,
                        coverage = bestCoverage,
                        isCleanSource = isCleanSource,
                        timestampMs = timestampMs,
                        snapshotId = snapshotId,
                        ringChangeRatio = ringChange,
                        generalSceneChangeRatio = lastGeneralChangeRatio,
                        pixelState = pixelState
                    )
                }
            }
        }

        // 5. إزالة المسارات الميتة (confidence <= 0.01) والمنتهية الصلاحية (TTL) فوراً
        compactActiveTracks()
        pruneExpiredTracks(timestampMs)
    }

    private fun mergeActiveTracksSpatially(safeHeight: Int) {
        KltOpticalFlowStepHelper.mergeActiveTracksSpatially(
            activeTracks = activeTracks,
            safeHeight = safeHeight,
            lastFrameWidth = lastFrameWidth,
            lastFrameHeight = lastFrameHeight,
            syncRawBoundingBox = ::syncRawBoundingBox
        )
    }

    /**
     * تحديث التتبع لكل إطار فيديو عبر حساب التدفق البصري النقي (Pure KLT Optical Flow).
     */
    @Synchronized
    fun update(
        rawBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampMs: Long
    ): List<TrackedModestyBox> {
        if (width < 4 || height < 4 || width > MAX_BUFFER_DIM || height > MAX_BUFFER_DIM ||
            rowStride <= 0 || pixelStride <= 0
        ) {
            return if (activeTracks.isEmpty()) emptyList() else getActiveTracks()
        }

        pruneExpiredTracks(timestampMs)
        ensureBuffers(width, height)

        // 1. استخراج الإضاءة (Luma) إلى currPyramid[0] وبناء الهرم الرباعي L0..L3 دون تخصيص ذاكرة
        KltPyramidHelper.extractLuma(rawBuffer, width, height, rowStride, pixelStride, currPyramid[0])
        var curW = width
        var curH = height
        for (lvl in 1 until numPyramidLevels) {
            KltPyramidHelper.buildPyramidLevel(currPyramid[lvl - 1], currPyramid[lvl], curW, curH)
            curW = (curW shr 1).coerceAtLeast(1)
            curH = (curH shr 1).coerceAtLeast(1)
        }

        // إذا كان هذا الإطار الأول أو تغيرت أبعاد الشاشة
        if (!hasPrevFrame || width != lastFrameWidth || height != lastFrameHeight) {
            for (i in activeTracks.indices) {
                syncRawBoundingBox(activeTracks[i], width.toFloat(), height.toFloat())
            }
            swapLumaBuffers()
            hasPrevFrame = true
            lastFrameWidth = width
            lastFrameHeight = height
            lastGlobalDeltaX = 0f
            lastGlobalDeltaY = 0f
            return if (activeTracks.isEmpty()) emptyList() else getActiveTracks()
        }

        if (activeTracks.isEmpty()) {
            swapLumaBuffers()
            lastGlobalDeltaX = 0f
            lastGlobalDeltaY = 0f
            return emptyList()
        }

        // 2. تتبع حركة الخلفية والتمرير العام (Background Motion Flow Vector dx, dy)
        val bgValidCount = KltOpticalFlowStepHelper.collectBackgroundMotion(
            solver = solver,
            prevPyramid = prevPyramid,
            currPyramid = currPyramid,
            numPyramidLevels = numPyramidLevels,
            width = width,
            height = height,
            activeTracks = activeTracks,
            activeMasks = activeMasks,
            scratchBgPointsX = scratchBgPointsX,
            scratchBgPointsY = scratchBgPointsY,
            scratchBgDeltasX = scratchBgDeltasX,
            scratchBgDeltasY = scratchBgDeltasY,
            scratchL0Delta = scratchL0Delta
        )

        var globalDx = 0f
        var globalDy = 0f
        if (bgValidCount >= 4) {
            System.arraycopy(scratchBgDeltasX, 0, scratchBgSortX, 0, bgValidCount)
            System.arraycopy(scratchBgDeltasY, 0, scratchBgSortY, 0, bgValidCount)
            KltMathHelper.insertionSortFloats(scratchBgSortX, bgValidCount)
            KltMathHelper.insertionSortFloats(scratchBgSortY, bgValidCount)
            val rawDx = scratchBgSortX[bgValidCount / 2]
            val rawDy = scratchBgSortY[bgValidCount / 2]

            // Deadband filter: إذا كانت الحركة أقل من 0.5 بكسل نعتبرها سكوناً تاماً لمنع الزحف
            if (kotlin.math.abs(rawDx) >= 0.5f) globalDx = rawDx
            if (kotlin.math.abs(rawDy) >= 0.5f) globalDy = rawDy
        }

        lastGlobalDeltaX = globalDx
        lastGlobalDeltaY = globalDy
        val hasGlobalScroll = globalDx != 0f || globalDy != 0f

        // 3. تحديث كل صندوق: التدفق البصري للجوار المحلي (Local Neighborhood Flow) + التتبع الموضعي للنقاط غير المحجوبة
        for (trackIdx in activeTracks.indices) {
            val track = activeTracks[trackIdx]
            val rawBox = track.rawBoundingBox

            // حساب التغير في الحزام المحيط خارج الصندوق مع استبعاد الأقنعة المعتمة
            val ringRatio = KltMathHelper.calculateOuterRingChangeRatio(
                rawBox = rawBox,
                prevLuma = prevLuma,
                currLuma = currLuma,
                width = width,
                height = height,
                occludedMasks = activeMasks
            )
            track.lastOuterRingChangeRatio = ringRatio
            if (ringRatio >= 0f) {
                track.maxRingChangeSinceLastAnchor = maxOf(track.maxRingChangeSinceLastAnchor, ringRatio)
            }
            if (ringRatio < TrackRetentionPolicy.STABLE_RING_THRESHOLD) {
                track.lastVerifiedStabilityMs = timestampMs
            }

            // تجميع نقاط الخلفية الواقعة في الجوار المحلي للصندوق
            KltOpticalFlowStepHelper.resolveLocalTrackMotion(
                rawBox = rawBox,
                width = width,
                height = height,
                bgValidCount = bgValidCount,
                globalDx = globalDx,
                globalDy = globalDy,
                hasGlobalScroll = hasGlobalScroll,
                scratchBgPointsX = scratchBgPointsX,
                scratchBgPointsY = scratchBgPointsY,
                scratchBgDeltasX = scratchBgDeltasX,
                scratchBgDeltasY = scratchBgDeltasY,
                scratchLocalDeltasX = scratchLocalDeltasX,
                scratchLocalDeltasY = scratchLocalDeltasY,
                outDelta = scratchL0Delta
            )
            val trackDx = scratchL0Delta[0]
            val trackDy = scratchL0Delta[1]

            val hasTrackMotion = trackDx != 0f || trackDy != 0f

            // إذا تحرك الجوار المحلي للصندوق، يتحرك الصندوق معه فوراً وبسلاسة
            if (hasTrackMotion) {
                val fw = width.toFloat()
                val fh = height.toFloat()
                val newL = rawBox.left + trackDx
                val newT = rawBox.top + trackDy
                val newR = rawBox.right + trackDx
                val newB = rawBox.bottom + trackDy

                // إذا خرج الصندوق بالكامل من حدود الشاشة، يُحذف فوراً
                if (newB <= 0f || newT >= fh || newR <= 0f || newL >= fw) {
                    track.confidence = 0f
                    track.validInliers = 0
                    continue
                }

                val clampedL = newL.coerceIn(0f, fw)
                val clampedT = newT.coerceIn(0f, fh)
                val clampedR = newR.coerceIn(0f, fw)
                val clampedB = newB.coerceIn(0f, fh)
                if (clampedR - clampedL < 2f || clampedB - clampedT < 2f) {
                    track.confidence = 0f
                    track.validInliers = 0
                    continue
                }

                TrackedModestyBox.setRect(rawBox, clampedL, clampedT, clampedR, clampedB)
                TrackedModestyBox.setRect(
                    track.boundingBox,
                    clampedL / fw,
                    clampedT / fh,
                    clampedR / fw,
                    clampedB / fh
                )
                track.confidence = 1.0f
                val motionMagnitude = kotlin.math.hypot(trackDx.toDouble(), trackDy.toDouble())
                if (motionMagnitude >= 1.5) {
                    track.ageFrames = 0
                }
                continue
            }

            // الشاشة ساكنة دون تمرير عام: فحص حركة الهدف الموضعي إن وُجد
            KltOpticalFlowStepHelper.trackBoxLocalPoints(
                track = track,
                solver = solver,
                prevPyramid = prevPyramid,
                currPyramid = currPyramid,
                numPyramidLevels = numPyramidLevels,
                width = width,
                height = height,
                masks = activeMasks,
                minInliers = minInliers,
                scaleMinClamp = scaleMinClamp,
                scaleMaxClamp = scaleMaxClamp,
                scratchPrevPointsX = scratchPrevPointsX,
                scratchPrevPointsY = scratchPrevPointsY,
                scratchCurrPointsX = scratchCurrPointsX,
                scratchCurrPointsY = scratchCurrPointsY,
                scratchPointValid = scratchPointValid,
                scratchDeltasX = scratchDeltasX,
                scratchDeltasY = scratchDeltasY,
                scratchScales = scratchScales,
                scratchL0Delta = scratchL0Delta
            )
        }

        compactActiveTracks()
        swapLumaBuffers()
        hasPrevFrame = true
        lastFrameWidth = width
        lastFrameHeight = height

        return if (activeTracks.isEmpty()) emptyList() else getActiveTracks()
    }

    private fun swapLumaBuffers() {
        for (lvl in 0 until numPyramidLevels) {
            val tmp = prevPyramid[lvl]
            prevPyramid[lvl] = currPyramid[lvl]
            currPyramid[lvl] = tmp
        }
    }

    private fun ensureBuffers(width: Int, height: Int) {
        var w = width
        var h = height
        for (lvl in 0 until numPyramidLevels) {
            val size = w * h
            if (size > allocatedCapacities[lvl]) {
                prevPyramid[lvl] = ByteArray(size)
                currPyramid[lvl] = ByteArray(size)
                allocatedCapacities[lvl] = size
            }
            w = (w shr 1).coerceAtLeast(1)
            h = (h shr 1).coerceAtLeast(1)
        }
    }

    private fun smoothCoordWithTileGuard(
        detVal: Float,
        trackVal: Float,
        tileEdge: Float?,
        isMinEdge: Boolean,
        alpha: Float
    ): Float {
        if (tileEdge != null && kotlin.math.abs(detVal - tileEdge) <= 0.02f) {
            if ((isMinEdge && trackVal < tileEdge) || (!isMinEdge && trackVal > tileEdge)) {
                return trackVal
            }
        }
        return alpha * detVal + (1f - alpha) * trackVal
    }

    private fun syncRawBoundingBox(track: TrackedModestyBox, fw: Float, fh: Float) {
        val box = track.boundingBox
        TrackedModestyBox.setRect(track.rawBoundingBox, box.left * fw, box.top * fh, box.right * fw, box.bottom * fh)
    }

    private fun pruneExpiredTracks(currentTimestampMs: Long) {
        // Confirmed tracks on static/occluded screens must NEVER be dropped purely due to TTL expiry.
        // Evidence-based eviction happens in evaluateMissedCoverage / off-screen exit / compactActiveTracks.
        var writeIdx = 0
        for (readIdx in 0 until activeTracks.size) {
            val track = activeTracks[readIdx]
            val expiredByTtl = (currentTimestampMs - track.lastAnchorTimestampMs) > maxTtlMs
            val shouldEvict = if (expiredByTtl) {
                entryHysteresisHandler.retentionPolicy.shouldEvictConfirmedTrackOnTimeout(
                    track = track,
                    hasConfirmedCleanNegative = track.trackingQuality <= 0.01f,
                    hasConfirmedSceneExit = false
                )
            } else {
                false
            }
            if (!shouldEvict) {
                if (writeIdx != readIdx) {
                    activeTracks[writeIdx] = track
                }
                writeIdx++
            }
        }
        while (activeTracks.size > writeIdx) {
            activeTracks.removeAt(activeTracks.size - 1)
        }
    }

    private fun compactActiveTracks() {
        var writeIdx = 0
        for (readIdx in 0 until activeTracks.size) {
            val track = activeTracks[readIdx]
            val keep = track.confidence > 0.01f
            if (keep) {
                if (writeIdx != readIdx) {
                    activeTracks[writeIdx] = track
                }
                writeIdx++
            }
        }
        while (activeTracks.size > writeIdx) {
            activeTracks.removeAt(activeTracks.size - 1)
        }
    }
}
