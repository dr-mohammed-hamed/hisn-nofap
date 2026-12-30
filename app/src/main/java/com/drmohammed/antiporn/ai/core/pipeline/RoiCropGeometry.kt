package com.drmohammed.antiporn.ai.core.pipeline

import kotlin.math.roundToInt

internal data class RoiCropRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

internal data class RoiFilterResult(
    val crops: List<RoiCropRect>,
    val isTextOrBlankOnly: Boolean,
    val usedSafetyFallback: Boolean,
    val activeCellCount: Int
)

/**
 * Pure-Kotlin geometry utilities for ROI box context padding, minimum-size expansion,
 * IoU/containment merging, elongated aspect-ratio splitting, and full-frame fallback slicing.
 */
internal object RoiCropGeometry {

    private const val CONTEXT_PADDING_RATIO = 0.12f
    private const val MERGE_IOU_THRESHOLD = 0.35f
    private const val MERGE_CONTAINMENT_THRESHOLD = 0.70f
    private const val SPLIT_ASPECT_THRESHOLD = 1.45f
    private const val HORIZONTAL_SPLIT_ASPECT_THRESHOLD = 2.0f
    private const val OVERLAP_SLICE_RATIO = 0.60f

    /** Recognize two overlapping slices of one tall ROI, never two separate thumbnails. */
    fun portraitOverview(crops: List<RoiCropRect>): RoiCropRect? {
        if (crops.size != 2) return null
        val (upper, lower) = crops
        if (upper.left != lower.left || upper.right != lower.right ||
            upper.height != lower.height || lower.top <= upper.top || lower.top >= upper.bottom
        ) return null
        val whole = upper.copy(bottom = lower.bottom)
        return whole.takeIf { it.width > 0 && it.height > it.width * SPLIT_ASPECT_THRESHOLD }
    }

    fun buildFullFrameFallbackCrops(width: Int, height: Int): List<RoiCropRect> {
        if (width <= 0 || height <= 0) return emptyList()
        val aspect = maxOf(width, height).toFloat() / minOf(width, height).coerceAtLeast(1).toFloat()
        if (aspect <= SPLIT_ASPECT_THRESHOLD) {
            return listOf(RoiCropRect(0, 0, width, height))
        }
        return if (height >= width) {
            val sliceH = (height * OVERLAP_SLICE_RATIO).roundToInt().coerceIn(1, height)
            listOf(
                RoiCropRect(0, 0, width, sliceH),
                RoiCropRect(0, (height - sliceH).coerceAtLeast(0), width, height)
            )
        } else {
            val sliceW = (width * OVERLAP_SLICE_RATIO).roundToInt().coerceIn(1, width)
            listOf(
                RoiCropRect(0, 0, sliceW, height),
                RoiCropRect((width - sliceW).coerceAtLeast(0), 0, width, height)
            )
        }
    }

    fun applyPaddingAndMinSize(
        box: RoiCropRect,
        frameWidth: Int,
        frameHeight: Int,
        cellW: Int,
        cellH: Int,
        minCropSize: Int
    ): RoiCropRect {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return RoiCropRect(0, 0, 0, 0)
        }
        val boxL = minOf(box.left, box.right).coerceIn(0, frameWidth)
        val boxR = maxOf(box.left, box.right).coerceIn(boxL, frameWidth)
        val boxT = minOf(box.top, box.bottom).coerceIn(0, frameHeight)
        val boxB = maxOf(box.top, box.bottom).coerceIn(boxT, frameHeight)
        val safeCellW = cellW.coerceAtLeast(0)
        val safeCellH = cellH.coerceAtLeast(0)
        val safeMinCrop = minCropSize.coerceAtLeast(1)

        val padX = maxOf(((boxR - boxL) * CONTEXT_PADDING_RATIO).roundToInt(), safeCellW)
        val padY = maxOf(((boxB - boxT) * CONTEXT_PADDING_RATIO).roundToInt(), safeCellH)

        var l = (boxL - padX).coerceIn(0, frameWidth)
        var r = (boxR + padX).coerceIn(l, frameWidth)
        var t = (boxT - padY).coerceIn(0, frameHeight)
        var b = (boxB + padY).coerceIn(t, frameHeight)

        val targetMinW = minOf(safeMinCrop, frameWidth)
        if (r - l < targetMinW) {
            val centerX = (l + r) / 2
            l = (centerX - targetMinW / 2).coerceIn(0, (frameWidth - targetMinW).coerceAtLeast(0))
            r = (l + targetMinW).coerceAtMost(frameWidth)
        }

        val targetMinH = minOf(safeMinCrop, frameHeight)
        if (b - t < targetMinH) {
            val centerY = (t + b) / 2
            t = (centerY - targetMinH / 2).coerceIn(0, (frameHeight - targetMinH).coerceAtLeast(0))
            b = (t + targetMinH).coerceAtMost(frameHeight)
        }

        return RoiCropRect(l, t, r, b)
    }

    fun mergeOverlappingBoxes(boxes: MutableList<RoiCropRect>): MutableList<RoiCropRect> {
        var mergedAny = true
        while (mergedAny && boxes.size > 1) {
            mergedAny = false
            var i = 0
            while (i < boxes.size) {
                var j = i + 1
                while (j < boxes.size) {
                    if (shouldMerge(boxes[i], boxes[j])) {
                        val a = boxes[i]
                        val b = boxes[j]
                        boxes[i] = RoiCropRect(
                            left = minOf(a.left, b.left),
                            top = minOf(a.top, b.top),
                            right = maxOf(a.right, b.right),
                            bottom = maxOf(a.bottom, b.bottom)
                        )
                        boxes.removeAt(j)
                        mergedAny = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }
        return boxes
    }

    fun splitIfElongated(box: RoiCropRect, out: MutableList<RoiCropRect>) {
        val w = box.width
        val h = box.height
        if (w <= 0 || h <= 0) return
        if (h.toFloat() / w.toFloat() > SPLIT_ASPECT_THRESHOLD) {
            val sliceH = (h * OVERLAP_SLICE_RATIO).roundToInt().coerceIn(1, h)
            out.add(RoiCropRect(box.left, box.top, box.right, box.top + sliceH))
            out.add(RoiCropRect(box.left, (box.bottom - sliceH).coerceAtLeast(box.top), box.right, box.bottom))
        } else if (w.toFloat() / h.toFloat() > HORIZONTAL_SPLIT_ASPECT_THRESHOLD) {
            val sliceW = (w * OVERLAP_SLICE_RATIO).roundToInt().coerceIn(1, w)
            out.add(RoiCropRect(box.left, box.top, box.left + sliceW, box.bottom))
            out.add(RoiCropRect((box.right - sliceW).coerceAtLeast(box.left), box.top, box.right, box.bottom))
        } else {
            out.add(box)
        }
    }

    private fun shouldMerge(a: RoiCropRect, b: RoiCropRect): Boolean {
        val interL = maxOf(a.left, b.left)
        val interT = maxOf(a.top, b.top)
        val interR = minOf(a.right, b.right)
        val interB = minOf(a.bottom, b.bottom)
        val interW = (interR - interL).coerceAtLeast(0)
        val interH = (interB - interT).coerceAtLeast(0)
        val interArea = interW.toLong() * interH.toLong()
        if (interArea <= 0L) return false

        val areaA = a.width.toLong() * a.height.toLong()
        val areaB = b.width.toLong() * b.height.toLong()
        val minArea = minOf(areaA, areaB).coerceAtLeast(1L)
        val unionArea = (areaA + areaB - interArea).coerceAtLeast(1L)

        val iou = interArea.toFloat() / unionArea.toFloat()
        val containment = interArea.toFloat() / minArea.toFloat()
        return iou >= MERGE_IOU_THRESHOLD || containment >= MERGE_CONTAINMENT_THRESHOLD
    }
}
