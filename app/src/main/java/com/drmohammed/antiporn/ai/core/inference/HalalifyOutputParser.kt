package com.drmohammed.antiporn.ai.core.inference

import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.model.HalalifyDetection
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure output-tensor decoder and Non-Maximum Suppression (NMS) utility for [HalalifyGenderDetector].
 * Decodes `[1, 7, 14365]` (channels-first or channels-last) YOLO26n-P2 tensors back into
 * normalized `[0..1]` source coordinates after reversing letterbox scaling and padding.
 */
internal object HalalifyOutputParser {

    data class ParseOutcome(
        val detections: List<HalalifyDetection>,
        val maxRawFemaleConfidence: Float
    )

    fun parse(
        output: Array<Array<FloatArray>>,
        origWidth: Int,
        origHeight: Int,
        scale: Float,
        padX: Float,
        padY: Float,
        confidenceThreshold: Float,
        iouThreshold: Float,
        onUnsupportedShape: (Int, Int) -> Unit = { _, _ -> }
    ): ParseOutcome {
        if (output.isEmpty() || output[0].isEmpty() || origWidth <= 0 || origHeight <= 0 || scale <= 0f) {
            return ParseOutcome(emptyList(), 0f)
        }

        val matrix = output[0]
        val isChannelsFirst = matrix.size == HalalifyGenderDetector.OUTPUT_CHANNELS
        val isChannelsLast = matrix[0].size == HalalifyGenderDetector.OUTPUT_CHANNELS

        if (!isChannelsFirst && !isChannelsLast) {
            onUnsupportedShape(matrix.size, matrix[0].size)
            return ParseOutcome(emptyList(), 0f)
        }

        val numCandidates = if (isChannelsFirst) matrix[0].size else matrix.size
        val candidates = ArrayList<HalalifyDetection>(minOf(numCandidates, 128))

        val ch0Row = if (isChannelsFirst) matrix[0] else null
        val ch1Row = if (isChannelsFirst) matrix[1] else null
        val ch2Row = if (isChannelsFirst) matrix[2] else null
        val ch3Row = if (isChannelsFirst) matrix[3] else null
        val femaleRow = if (isChannelsFirst) matrix[4] else null
        val maleRow = if (isChannelsFirst) matrix[5] else null
        val ignoreRow = if (isChannelsFirst) matrix[6] else null

        // Tensor-level coordinate scale check (breaks on anchor 0 for pixel-space outputs)
        // so a tiny 1px corner box in pixel space is never mis-multiplied by 416.
        var isNormalizedCoords = true
        for (i in 0 until numCandidates) {
            val raw0 = ch0Row?.get(i) ?: matrix[i][0]
            val raw1 = ch1Row?.get(i) ?: matrix[i][1]
            val raw2 = ch2Row?.get(i) ?: matrix[i][2]
            val raw3 = ch3Row?.get(i) ?: matrix[i][3]
            val cx = raw2 * 0.5f
            val cy = raw3 * 0.5f
            val w = raw0 * 2.0f
            val h = raw1 * 2.0f
            if ((cx.isFinite() && abs(cx) > 1.5f) ||
                (cy.isFinite() && abs(cy) > 1.5f) ||
                (w.isFinite() && abs(w) > 1.5f) ||
                (h.isFinite() && abs(h) > 1.5f)
            ) {
                isNormalizedCoords = false
                break
            }
        }

        // Exact sub-pixel un-letterbox span matching Canvas.drawBitmap(resizedW, resizedH)
        val resizedW = (origWidth * scale).roundToInt().coerceAtLeast(1).toFloat()
        val resizedH = (origHeight * scale).roundToInt().coerceAtLeast(1).toFloat()

        var maxFemale = 0f

        for (i in 0 until numCandidates) {
            val sFemale = femaleRow?.get(i) ?: matrix[i][4]
            val sMale = maleRow?.get(i) ?: matrix[i][5]
            val sIgnore = ignoreRow?.get(i) ?: matrix[i][6]

            if (!sFemale.isFinite() || !sMale.isFinite() || !sIgnore.isFinite()) continue

            if (sFemale > maxFemale) {
                maxFemale = sFemale
            }

            // الشرط المحدد: إذا كانت القناة 4 (female) أكبر من القنوات الأخرى وثقتها >= confidenceThreshold
            if (sFemale < confidenceThreshold || sFemale <= sMale || sFemale <= sIgnore) {
                continue
            }

            val raw0 = ch0Row?.get(i) ?: matrix[i][0]
            val raw1 = ch1Row?.get(i) ?: matrix[i][1]
            val raw2 = ch2Row?.get(i) ?: matrix[i][2]
            val raw3 = ch3Row?.get(i) ?: matrix[i][3]

            // فك التبديل الحتمي للقنوات الناتج عن تحويل ONNX -> TFLite:
            // Channel 0 = raw_x1 = width / 2.0f
            // Channel 1 = raw_y1 = height / 2.0f
            // Channel 2 = raw_x2 = 2.0f * cx
            // Channel 3 = raw_y2 = 2.0f * cy
            var cx = raw2 * 0.5f
            var cy = raw3 * 0.5f
            var w = raw0 * 2.0f
            var h = raw1 * 2.0f

            if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) {
                continue
            }

            if (isNormalizedCoords) {
                cx *= HalalifyGenderDetector.MODEL_INPUT_SIZE
                cy *= HalalifyGenderDetector.MODEL_INPUT_SIZE
                w *= HalalifyGenderDetector.MODEL_INPUT_SIZE
                h *= HalalifyGenderDetector.MODEL_INPUT_SIZE
            }

            val x1 = cx - w * 0.5f
            val y1 = cy - h * 0.5f
            val x2 = cx + w * 0.5f
            val y2 = cy + h * 0.5f

            // فك الـ Letterbox: طرح الحشو والقسمة على أبعاد الرسم الفعلية (resizedW x resizedH)
            val normLeft = ((x1 - padX) / resizedW).coerceIn(0f, 1f)
            val normTop = ((y1 - padY) / resizedH).coerceIn(0f, 1f)
            val normRight = ((x2 - padX) / resizedW).coerceIn(0f, 1f)
            val normBottom = ((y2 - padY) / resizedH).coerceIn(0f, 1f)

            if (normRight <= normLeft || normBottom <= normTop) continue

            candidates.add(
                HalalifyDetection(
                    isFemale = true,
                    confidence = sFemale,
                    boundingBox = HalalifyDetection.createRectF(normLeft, normTop, normRight, normBottom)
                )
            )
        }

        if (candidates.isEmpty()) {
            return ParseOutcome(emptyList(), maxFemale)
        }

        return ParseOutcome(applyNms(candidates, iouThreshold), maxFemale)
    }

    fun applyNms(
        candidates: MutableList<HalalifyDetection>,
        iouThreshold: Float,
        maxDetections: Int = HalalifyGenderDetector.MAX_DETECTIONS
    ): List<HalalifyDetection> {
        candidates.sortByDescending { it.confidence }

        val selected = ArrayList<HalalifyDetection>(minOf(candidates.size, maxDetections))

        for (candidate in candidates) {
            var suppressed = false
            for (chosen in selected) {
                if (calculateIoU(candidate.boundingBox, chosen.boundingBox) > iouThreshold) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) {
                selected.add(candidate)
                if (selected.size >= maxDetections) break
            }
        }

        return selected
    }

    fun calculateIoU(a: RectF, b: RectF): Float {
        val intersectionLeft = maxOf(a.left, b.left)
        val intersectionTop = maxOf(a.top, b.top)
        val intersectionRight = minOf(a.right, b.right)
        val intersectionBottom = minOf(a.bottom, b.bottom)

        val intersectionW = maxOf(0f, intersectionRight - intersectionLeft)
        val intersectionH = maxOf(0f, intersectionBottom - intersectionTop)
        val intersectionArea = intersectionW * intersectionH

        if (intersectionArea <= 0f) return 0f

        val areaA = maxOf(0f, a.right - a.left) * maxOf(0f, a.bottom - a.top)
        val areaB = maxOf(0f, b.right - b.left) * maxOf(0f, b.bottom - b.top)
        val unionArea = areaA + areaB - intersectionArea

        return if (unionArea > 0f) intersectionArea / unionArea else 0f
    }
}
