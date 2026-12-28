package com.drmohammed.antiporn.ai.core.pipeline

import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * كاشف التغير اللحظي للإطارات (Level 0: Frame Differencing)
 * ينفذ فحصاً رياضياً سريعاً في الذاكرة في أقل من 0.2ms عبر عينات بكسلات متباعدة
 * يدعم الفحص الذكي للصور الساكنة (Smart Static Burst) مع نبضة فحص دورية (Heartbeat) كل ثانية واحدة
 */
class FrameDifferencer(
    private val stepX: Int = 8, // قفزة أفقية كل 8 بكسلات
    private val stepY: Int = 4, // قفزة رأسية كل 4 أسطر
    private val pixelDiffThreshold: Int = 15, // حد الفارق في قيمة الإضاءة للبكسل الواحد
    private val changeRatioThreshold: Float = 0.01f, // إذا تغير أكثر من 1% من العينات تعتبر الشاشة متحركة
    private val heartbeatIntervalMs: Long = 1000L,
    private val timeProvider: () -> Long = {
        try {
            SystemClock.elapsedRealtime()
        } catch (_: RuntimeException) {
            System.currentTimeMillis()
        }
    }
) {
    init {
        require(stepX > 0) { "stepX must be > 0" }
        require(stepY > 0) { "stepY must be > 0" }
    }

    private var previousSamples: IntArray? = null
    private var previousValid: BooleanArray? = null
    private var currentSamples: IntArray? = null
    private var currentValid: BooleanArray? = null
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var hasBaseline: Boolean = false
    private var forcedBurstFrames: Int = BURST_FRAMES_ON_RESET
    private var lastScanTimeMs: Long = 0L

    @Volatile
    var lastChangeRatio: Float = 0f
        private set

    @Volatile
    var lastHardCutDetected: Boolean = false
        private set

    @Volatile
    var lastInsufficientOverlap: Boolean = false
        private set

    @Volatile
    var lastNewlyRevealedCount: Int = 0
        private set

    companion object {
        /** Upper bound shared with detectors — caps IntArray allocs against tampered dims. */
        const val MAX_DIM = 1920
        const val BURST_FRAMES_ON_RESET = 10
        const val HARD_CUT_THRESHOLD = 0.70f
        private const val MIN_COMPARABLE_OVERLAP_RATIO = 0.15f
    }

    /**
     * Normalized `[left, top, right, bottom]` rectangle representing drawn overlay pixels
     * to exclude from scene-change and static-screen calculations.
     */
    data class NormalizedMaskRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        fun contains(normX: Float, normY: Float): Boolean =
            normX >= left && normX <= right && normY >= top && normY <= bottom
    }

    @Volatile
    private var visibleMasks: List<NormalizedMaskRect> = emptyList()

    fun setVisibleMasks(masks: List<NormalizedMaskRect>) {
        visibleMasks = masks.toList()
    }

    /**
     * فحص ما إذا كان الإطار قد تغير مقارنة بالإطار السابق باستخدام بايتات الصورة الخام RGBA
     * @param rawBuffer مصفوفة البايتات الخام المباشرة من Image.planes[0].buffer
     * @param width عرض الصورة بالبكسل (افتراضياً 320)
     * @param height ارتفاع الصورة بالبكسل (افتراضياً 320)
     * @param rowStride عدد البايتات بين سطر وآخر متضمناً الحشو (Padding)
     * @param pixelStride تباعد البكسل في الذاكرة (عادة 4 لـ RGBA_8888)
     * @param excludedMasks أقنعة مستبعدة اختيارياً لهذا الإطار؛ إذا كانت فارغة يُستخدم آخر قناع مرئي مسجّل.
     */
    @Synchronized
    fun hasScreenChanged(
        rawBuffer: ByteBuffer,
        width: Int = 320,
        height: Int = 320,
        rowStride: Int = 320 * 4,
        pixelStride: Int = 4,
        excludedMasks: List<NormalizedMaskRect>? = null
    ): Boolean {
        // CRITICAL: degenerate dims must fail CLOSED (scan) — never silent-skip (fail-open).
        if (width <= 0 || height <= 0 || width > MAX_DIM || height > MAX_DIM) return true
        if (rowStride <= 0 || rowStride > MAX_DIM * 4 || pixelStride <= 0 || pixelStride > 4) return true
        val samplesX = (width + stepX - 1) / stepX
        val samplesY = (height + stepY - 1) / stepY
        val totalSamples = samplesX * samplesY
        if (totalSamples <= 0) return true

        if (previousSamples == null || previousSamples?.size != totalSamples ||
            width != lastWidth || height != lastHeight
        ) {
            previousSamples = IntArray(totalSamples)
            previousValid = BooleanArray(totalSamples)
            currentSamples = IntArray(totalSamples)
            currentValid = BooleanArray(totalSamples)
            lastWidth = width
            lastHeight = height
            hasBaseline = false
        }

        val prev = previousSamples ?: return true
        val prevValid = previousValid ?: BooleanArray(totalSamples).also { previousValid = it }
        val curr = currentSamples ?: IntArray(totalSamples).also { currentSamples = it }
        val currValid = currentValid ?: BooleanArray(totalSamples).also { currentValid = it }
        val masks = excludedMasks ?: visibleMasks
        val hasMasks = masks.isNotEmpty()
        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()

        val now = timeProvider()
        val isHeartbeat = (now - lastScanTimeMs >= heartbeatIntervalMs)
        val isForced = (forcedBurstFrames > 0)
        if (isForced) {
            forcedBurstFrames--
        }

        var changedCount = 0
        var unmaskedCount = 0
        var comparableCount = 0
        var newlyRevealedCount = 0
        var sampleIdx = 0
        val bufferCapacity = rawBuffer.capacity()

        for (y in 0 until height step stepY) {
            val rowOffset = y * rowStride
            val normY = y * invH
            for (x in 0 until width step stepX) {
                val byteOffset = rowOffset + x * pixelStride
                if (byteOffset >= 0 && byteOffset + 2 < bufferCapacity && sampleIdx < totalSamples) {
                    val normX = x * invW
                    val isMasked = hasMasks && masks.any { it.contains(normX, normY) }
                    if (isMasked) {
                        // Never write curtain/overlay luma into the content baseline.
                        currValid[sampleIdx] = false
                    } else {
                        val r = rawBuffer.get(byteOffset).toInt() and 0xFF
                        val g = rawBuffer.get(byteOffset + 1).toInt() and 0xFF
                        val b = rawBuffer.get(byteOffset + 2).toInt() and 0xFF

                        // حساب الإضاءة السريعة Y = 0.299R + 0.587G + 0.114B (تقريب عدد صحيح دقيق)
                        val luma = (r * 299 + g * 587 + b * 114) / 1000
                        curr[sampleIdx] = luma
                        currValid[sampleIdx] = true
                        unmaskedCount++

                        if (hasBaseline && prevValid[sampleIdx]) {
                            comparableCount++
                            if (abs(luma - prev[sampleIdx]) > pixelDiffThreshold) {
                                changedCount++
                            }
                        } else if (hasBaseline) {
                            newlyRevealedCount++
                        }
                    }

                    sampleIdx++
                }
            }
        }

        val minComparableForDecision = if (unmaskedCount > 0) {
            maxOf(1, (unmaskedCount * MIN_COMPARABLE_OVERLAP_RATIO).toInt())
        } else {
            1
        }
        val insufficientOverlap = hasBaseline && (unmaskedCount == 0 || comparableCount < minComparableForDecision)
        val changeRatio = if (!hasBaseline) {
            0f
        } else if (unmaskedCount == 0 || comparableCount == 0 || insufficientOverlap) {
            0f
        } else {
            changedCount.toFloat() / comparableCount.toFloat()
        }

        lastChangeRatio = changeRatio
        lastInsufficientOverlap = insufficientOverlap
        lastNewlyRevealedCount = newlyRevealedCount
        // Never emit a hard scene cut on initial frame, full occlusion, or insufficient baseline overlap.
        lastHardCutDetected = hasBaseline && !insufficientOverlap && changeRatio >= HARD_CUT_THRESHOLD

        val hasChanged = !hasBaseline ||
            newlyRevealedCount > 0 ||
            (!insufficientOverlap && changeRatio >= changeRatioThreshold) ||
            (unmaskedCount > 0 && (isForced || isHeartbeat))

        if (hasChanged || newlyRevealedCount > 0) {
            // Update baseline strictly for visible unmasked samples; preserve occluded samples' prior content baseline.
            for (i in 0 until sampleIdx) {
                if (currValid[i]) {
                    prev[i] = curr[i]
                    prevValid[i] = true
                }
            }
            if (unmaskedCount > 0) {
                hasBaseline = true
                lastScanTimeMs = now
            }
        }

        return hasChanged
    }

    @Synchronized
    fun reset() {
        previousSamples = null
        previousValid = null
        currentSamples = null
        currentValid = null
        lastWidth = 0
        lastHeight = 0
        hasBaseline = false
        forcedBurstFrames = BURST_FRAMES_ON_RESET
        lastScanTimeMs = 0L
        lastChangeRatio = 0f
        lastHardCutDetected = false
        lastInsufficientOverlap = false
        lastNewlyRevealedCount = 0
    }

    /**
     * هل المشهد ساكن تماماً (نسبة التغير أقل من العتبة المحددة، افتراضياً 2%)
     */
    fun isSceneStatic(threshold: Float = 0.02f): Boolean {
        return lastChangeRatio < threshold
    }

    /**
     * هل حدثت حركة معتبرة (مثل التمرير السريع باليد، نسبة التغير أكبر من العتبة، افتراضياً 5%)
     */
    fun isSignificantMotion(threshold: Float = 0.05f): Boolean {
        return lastChangeRatio >= threshold
    }
}
