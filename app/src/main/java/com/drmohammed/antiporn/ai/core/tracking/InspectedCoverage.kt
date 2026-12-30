package com.drmohammed.antiporn.ai.core.tracking

import android.graphics.RectF

/** Only fresh crops from one clean snapshot can jointly prove absence. */
internal fun inspectedCoverage(box: RectF, crops: List<RectF>, clean: Boolean): Float {
    val area = KltMathHelper.calculateArea(box)
    if (area <= 0f || crops.isEmpty()) return 0f
    if (!clean || crops.size == 1) {
        return crops.maxOf { KltMathHelper.calculateIntersectionArea(box, it) } / area
    }

    // Sweep the small set of crop edges. Count overlapping pixels once, excluding gaps.
    val sorted = crops.sortedBy { it.top }
    var covered = 0f
    var x = box.left
    while (x < box.right) {
        var nextX = box.right
        var y = box.top
        var height = 0f
        for (crop in sorted) {
            if (crop.left > x) nextX = minOf(nextX, crop.left)
            if (crop.right > x) nextX = minOf(nextX, crop.right)
            if (crop.left > x || crop.right <= x) continue
            val bottom = minOf(crop.bottom, box.bottom)
            val top = maxOf(y, crop.top)
            if (bottom > top) {
                height += bottom - top
                y = bottom
            }
        }
        covered += height * (nextX - x)
        x = nextX
    }
    return (covered / area).coerceIn(0f, 1f)
}
