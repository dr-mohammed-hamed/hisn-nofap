package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF

/**
 * دوال رياضية وتحويلات هندسية مساعدة لمحرك التتبع البصري KLT (خالية من تخصيص الذاكرة).
 */
internal object KltMathHelper {

    /**
     * ترتيب داخلي سريع لمصفوفة الأعداد العشرية (Insertion Sort) لتفادي إنشاء أي كائنات.
     */
    fun insertionSortFloats(arr: FloatArray, count: Int) {
        for (i in 1 until count) {
            val key = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > key) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = key
        }
    }

    /**
     * حساب نسبة التقاطع على الاتحاد (IoU) بين مستطيلين محددين.
     */
    fun calculateIoU(a: RectF, b: RectF): Float {
        val interLeft = maxOf(a.left, b.left)
        val interTop = maxOf(a.top, b.top)
        val interRight = minOf(a.right, b.right)
        val interBottom = minOf(a.bottom, b.bottom)

        if (interRight <= interLeft || interBottom <= interTop) return 0f

        val interArea = (interRight - interLeft) * (interBottom - interTop)
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        val unionArea = areaA + areaB - interArea

        return if (unionArea <= 0f) 0f else interArea / unionArea
    }

    /**
     * تحويل إحداثيات الصندوق إلى النطاق الموحد [0..1].
     */
    fun normalizeRect(
        rect: RectF,
        width: Int,
        height: Int,
        outRect: RectF
    ) {
        val isNormalized = rect.left in 0f..1.05f &&
                rect.right in 0f..1.05f &&
                rect.top in 0f..1.05f &&
                rect.bottom in 0f..1.05f

        if (isNormalized) {
            outRect.left = rect.left.coerceIn(0f, 1f)
            outRect.top = rect.top.coerceIn(0f, 1f)
            outRect.right = rect.right.coerceIn(outRect.left, 1f)
            outRect.bottom = rect.bottom.coerceIn(outRect.top, 1f)
        } else {
            val w = width.toFloat()
            val h = height.toFloat()
            val l = (rect.left / w).coerceIn(0f, 1f)
            val t = (rect.top / h).coerceIn(0f, 1f)
            val r = (rect.right / w).coerceIn(l, 1f)
            val b = (rect.bottom / h).coerceIn(t, 1f)
            outRect.left = l
            outRect.top = t
            outRect.right = r
            outRect.bottom = b
        }
    }

    fun calculateIntersectionArea(a: RectF, b: RectF): Float {
        val interLeft = maxOf(a.left, b.left)
        val interTop = maxOf(a.top, b.top)
        val interRight = minOf(a.right, b.right)
        val interBottom = minOf(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f
        return (interRight - interLeft) * (interBottom - interTop)
    }

    fun calculateArea(r: RectF): Float {
        val w = maxOf(0f, r.right - r.left)
        val h = maxOf(0f, r.bottom - r.top)
        return w * h
    }

    /**
     * التحقق مما إذا كان صندوقان مؤهلين للدمج المكاني (Cross-Tile Spatial Merge) دون ضم شخصين متجاورين:
     * 1. احتواء أحد الصندوقين للآخر بنسبة >= 70% (تكرار نفس الهدف عبر شريحة شاملة وجزئية).
     * 2. أو تداخل أفقي مرتفع (>= 70%) مع تقارب العرض (>= 70%) وتلامس/فجوة رأسية ضيقة
     *    (أجزاء لنفس الشخص مقطوعة عند حد شريحة).
     * لا يُدمج شخصان متجاوران أفقيًا أو بمجرد القرب المكاني.
     */
    fun canMergeSpatially(a: RectF, b: RectF, maxGapNorm: Float): Boolean {
        val wA = maxOf(0.001f, a.right - a.left)
        val wB = maxOf(0.001f, b.right - b.left)
        val minW = minOf(wA, wB)

        val interX = maxOf(0f, minOf(a.right, b.right) - maxOf(a.left, b.left))
        val horizOverlapRatio = interX / minW

        val areaA = calculateArea(a)
        val areaB = calculateArea(b)
        val interArea = calculateIntersectionArea(a, b)
        val minArea = minOf(areaA, areaB)
        if (minArea > 0f && (interArea / minArea) >= 0.70f) {
            return true
        }

        // Cross-tile fragment merge only when horizontal alignment & widths strongly match
        // AND the vertical gap is tiny (never merging adjacent distinct people).
        if (horizOverlapRatio >= 0.70f) {
            val widthRatio = minW / maxOf(wA, wB)
            if (widthRatio >= 0.70f) {
                val verticalGap = if (a.bottom <= b.top) {
                    b.top - a.bottom
                } else if (b.bottom <= a.top) {
                    a.top - b.bottom
                } else {
                    0f
                }
                if (verticalGap <= maxGapNorm) {
                    return true
                }
            }
        }

        return false
    }

    /**
     * تنفيذ الدمج المكاني التكراري لقائمة صناديق لتوحيد أجزاء الجسم الممتدة عبر الشرائح.
     */
    fun mergeBoxesSpatially(boxes: List<RectF>, maxGapNorm: Float): List<RectF> {
        return mergeBoxesSpatiallyWithConfidences(boxes, null, maxGapNorm).first
    }

    /**
     * تنفيذ الدمج المكاني التكراري مع الحفاظ على أعلى ثقة مرتبطة بكل صندوق مدمج.
     */
    fun mergeBoxesSpatiallyWithConfidences(
        boxes: List<RectF>,
        confidences: List<Float>?,
        maxGapNorm: Float
    ): Pair<List<RectF>, List<Float>> {
        if (boxes.size <= 1) {
            val confCopy = if (confidences != null) {
                ArrayList<Float>(boxes.size).apply {
                    for (i in boxes.indices) add(confidences.getOrNull(i) ?: 1.0f)
                }
            } else {
                List(boxes.size) { 1.0f }
            }
            return boxes to confCopy
        }
        val result = ArrayList<RectF>(boxes.size)
        val resultConf = ArrayList<Float>(boxes.size)
        for (i in boxes.indices) {
            val b = boxes[i]
            result.add(TrackedModestyBox.createRectF(b.left, b.top, b.right, b.bottom))
            resultConf.add(confidences?.getOrNull(i) ?: 1.0f)
        }

        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            var i = 0
            while (i < result.size) {
                var j = i + 1
                while (j < result.size) {
                    val boxA = result[i]
                    val boxB = result[j]
                    if (canMergeSpatially(boxA, boxB, maxGapNorm)) {
                        boxA.left = minOf(boxA.left, boxB.left)
                        boxA.top = minOf(boxA.top, boxB.top)
                        boxA.right = maxOf(boxA.right, boxB.right)
                        boxA.bottom = maxOf(boxA.bottom, boxB.bottom)
                        resultConf[i] = maxOf(resultConf[i], resultConf[j])
                        result.removeAt(j)
                        resultConf.removeAt(j)
                        mergedAny = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }
        return result to resultConf
    }

    /**
     * حساب نسبة تغير الإضاءة في حزام محيط خارجي (Outer Context Ring) بعرض 16px خارج حدود الصندوق.
     * يستبعد النقاط المعتمة داخل الصندوق ويرصد بدقة هل تغير المشهد المحيط بالهدف أم لا.
     */
    fun calculateOuterRingChangeRatio(
        rawBox: RectF,
        prevLuma: ByteArray,
        currLuma: ByteArray,
        width: Int,
        height: Int,
        occludedMasks: List<MotionResolver.MaskRect> = emptyList()
    ): Float {
        if (prevLuma.isEmpty() || currLuma.isEmpty() || width <= 0 || height <= 0) return 0f
        val padX = (rawBox.right - rawBox.left) * TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO
        val padY = (rawBox.bottom - rawBox.top) * TrackedModestyBox.DEFAULT_SAFETY_PADDING_RATIO
        val renderedL = rawBox.left - padX
        val renderedT = rawBox.top - padY
        val renderedR = rawBox.right + padX
        val renderedB = rawBox.bottom + padY

        val ringThickness = 16
        val l = (renderedL - ringThickness).toInt().coerceIn(0, width - 1)
        val t = (renderedT - ringThickness).toInt().coerceIn(0, height - 1)
        val r = (renderedR + ringThickness).toInt().coerceIn(0, width - 1)
        val b = (renderedB + ringThickness).toInt().coerceIn(0, height - 1)

        val rBoxL = renderedL.toInt()
        val rBoxT = renderedT.toInt()
        val rBoxR = renderedR.toInt()
        val rBoxB = renderedB.toInt()

        var changedCount = 0
        var sampleCount = 0
        val step = 4
        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()

        for (y in t..b step step) {
            val rowOffset = y * width
            val yNorm = y * invH
            for (x in l..r step step) {
                // استبعاد أي نقطة تقع داخل مساحة التعتيم المرسومة فعلياً
                if (x in rBoxL..rBoxR && y in rBoxT..rBoxB) continue
                // استبعاد أي نقطة تقع داخل أي قناع تعتيم نشط آخر
                if (occludedMasks.isNotEmpty()) {
                    val xNorm = x * invW
                    var covered = false
                    for (m in occludedMasks.indices) {
                        if (occludedMasks[m].containsPoint(xNorm, yNorm)) {
                            covered = true
                            break
                        }
                    }
                    if (covered) continue
                }

                val idx = rowOffset + x
                if (idx < prevLuma.size && idx < currLuma.size) {
                    val p = prevLuma[idx].toInt() and 0xFF
                    val c = currLuma[idx].toInt() and 0xFF
                    if (kotlin.math.abs(p - c) > 20) {
                        changedCount++
                    }
                    sampleCount++
                }
            }
        }

        // Return -1f sentinel when zero unoccluded outer-ring samples were available (UNKNOWN_OCCLUDED).
        return if (sampleCount > 0) changedCount.toFloat() / sampleCount.toFloat() else -1f
    }
}
