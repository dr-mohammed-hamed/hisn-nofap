package com.drmohammed.antiporn.ai.overlay

import android.graphics.Rect
import android.graphics.RectF

/**
 * Pure geometry and tracking-math helper for [ScreenBlurOverlayManager].
 */
internal object OverlayRegionMathHelper {

    fun copyRect(l: Float, t: Float, r: Float, b: Float): RectF = RectF().apply {
        left = l; top = t; right = r; bottom = b
    }

    fun copyRect(src: RectF): RectF = copyRect(src.left, src.top, src.right, src.bottom)

    fun isValidRect(r: RectF): Boolean =
        r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite() &&
            r.right > r.left && r.bottom > r.top

    fun mapBoundingBox(
        box: RectF,
        targetWidth: Int,
        targetHeight: Int,
        sourceWidth: Int = 320,
        sourceHeight: Int = 320,
        outRect: RectF = RectF()
    ): RectF {
        val result = outRect
        if (targetWidth <= 0 || targetHeight <= 0 ||
            !box.left.isFinite() || !box.top.isFinite() || !box.right.isFinite() || !box.bottom.isFinite()
        ) {
            result.left = 0f; result.top = 0f; result.right = 0f; result.bottom = 0f
            return result
        }

        val isNormalized = box.left in 0f..1.05f && box.right in 0f..1.05f &&
            box.top in 0f..1.05f && box.bottom in 0f..1.05f

        val l: Float
        val t: Float
        val r: Float
        val b: Float

        when {
            isNormalized -> {
                l = box.left * targetWidth
                t = box.top * targetHeight
                r = box.right * targetWidth
                b = box.bottom * targetHeight
            }
            sourceWidth > 0 && sourceHeight > 0 &&
                box.right <= (sourceWidth * 1.15f) && box.bottom <= (sourceHeight * 1.15f) &&
                (targetWidth != sourceWidth || targetHeight != sourceHeight) -> {
                val scaleX = targetWidth.toFloat() / sourceWidth
                val scaleY = targetHeight.toFloat() / sourceHeight
                l = box.left * scaleX
                t = box.top * scaleY
                r = box.right * scaleX
                b = box.bottom * scaleY
            }
            else -> {
                l = box.left
                t = box.top
                r = box.right
                b = box.bottom
            }
        }

        val minX = minOf(l, r).coerceIn(0f, targetWidth.toFloat())
        val minY = minOf(t, b).coerceIn(0f, targetHeight.toFloat())
        val maxX = maxOf(l, r).coerceIn(0f, targetWidth.toFloat())
        val maxY = maxOf(t, b).coerceIn(0f, targetHeight.toFloat())

        result.left = minX
        result.top = minY
        result.right = maxX
        result.bottom = maxY
        return result
    }

    fun calculateRectIoU(a: RectF, b: RectF): Float {
        val interLeft = maxOf(a.left, b.left)
        val interTop = maxOf(a.top, b.top)
        val interRight = minOf(a.right, b.right)
        val interBottom = minOf(a.bottom, b.bottom)

        val interWidth = maxOf(0f, interRight - interLeft)
        val interHeight = maxOf(0f, interBottom - interTop)
        val interArea = interWidth * interHeight

        if (interArea <= 0f) return 0f

        val areaA = maxOf(0f, a.right - a.left) * maxOf(0f, a.bottom - a.top)
        val areaB = maxOf(0f, b.right - b.left) * maxOf(0f, b.bottom - b.top)
        val unionArea = areaA + areaB - interArea

        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    fun translateRegionsInPlace(
        activeRegions: MutableList<RectF>,
        dx: Float,
        dy: Float,
        clipBounds: Rect?,
        screenW: Int,
        screenH: Int
    ): List<RectF> {
        var writeIdx = 0
        for (i in activeRegions.indices) {
            val r = activeRegions[i]
            val cx = (r.left + r.right) * 0.5f
            val cy = (r.top + r.bottom) * 0.5f
            val inBounds = clipBounds == null || (
                cx >= clipBounds.left && cx <= clipBounds.right &&
                    cy >= clipBounds.top && cy <= clipBounds.bottom
                )
            if (inBounds) {
                r.left += dx
                r.top += dy
                r.right += dx
                r.bottom += dy
                if (clipBounds != null) {
                    r.left = maxOf(r.left, clipBounds.left.toFloat())
                    r.top = maxOf(r.top, clipBounds.top.toFloat())
                    r.right = minOf(r.right, clipBounds.right.toFloat())
                    r.bottom = minOf(r.bottom, clipBounds.bottom.toFloat())
                    if (r.right > r.left + 1f && r.bottom > r.top + 1f) {
                        activeRegions[writeIdx++] = r
                    }
                } else {
                    val completelyOffScreen =
                        r.right <= 0f || r.bottom <= 0f || r.left >= screenW.toFloat() || r.top >= screenH.toFloat()
                    if (!completelyOffScreen && r.right > r.left + 1f && r.bottom > r.top + 1f) {
                        activeRegions[writeIdx++] = r
                    }
                }
            } else {
                activeRegions[writeIdx++] = r
            }
        }
        while (activeRegions.size > writeIdx) {
            activeRegions.removeAt(activeRegions.size - 1)
        }
        return activeRegions.map { copyRect(it) }
    }

    fun smoothRegionsWithEma(
        activeRegions: List<RectF>,
        validRegions: List<RectF>,
        isKltTrackingActive: Boolean,
        alpha: Float
    ): ArrayList<RectF> {
        val processedRegions = ArrayList<RectF>(validRegions.size)
        if (isKltTrackingActive) {
            for (newBox in validRegions) {
                processedRegions.add(copyRect(newBox))
            }
            return processedRegions
        }

        val usedPrev = BooleanArray(activeRegions.size)
        for (newBox in validRegions) {
            var bestMatchIdx = -1
            var bestIou = 0.25f

            for (prevIdx in activeRegions.indices) {
                if (usedPrev[prevIdx]) continue
                val iou = calculateRectIoU(activeRegions[prevIdx], newBox)
                if (iou > bestIou) {
                    bestIou = iou
                    bestMatchIdx = prevIdx
                }
            }

            if (bestMatchIdx >= 0) {
                usedPrev[bestMatchIdx] = true
                val bestMatch = activeRegions[bestMatchIdx]
                processedRegions.add(
                    copyRect(
                        bestMatch.left + alpha * (newBox.left - bestMatch.left),
                        bestMatch.top + alpha * (newBox.top - bestMatch.top),
                        bestMatch.right + alpha * (newBox.right - bestMatch.right),
                        bestMatch.bottom + alpha * (newBox.bottom - bestMatch.bottom)
                    )
                )
            } else {
                processedRegions.add(copyRect(newBox))
            }
        }
        return processedRegions
    }
}
