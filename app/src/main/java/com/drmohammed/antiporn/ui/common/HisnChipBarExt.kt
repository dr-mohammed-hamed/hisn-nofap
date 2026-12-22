package com.drmohammed.antiporn.ui.common

import android.view.View
import android.widget.HorizontalScrollView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

object HisnChipBarMath {
    /**
     * Computes the target horizontal scroll X to center [chipLeft]..[chipLeft]+[chipWidth]
     * within a viewport of [viewportWidth], clamped to [0, max(0, contentWidth - viewportWidth)].
     */
    fun computeCenterScrollX(
        chipLeft: Int,
        chipWidth: Int,
        viewportWidth: Int,
        contentWidth: Int
    ): Int {
        if (viewportWidth <= 0 || contentWidth <= viewportWidth) return 0
        val desired = chipLeft - (viewportWidth - chipWidth) / 2
        val maxScroll = (contentWidth - viewportWidth).coerceAtLeast(0)
        return desired.coerceIn(0, maxScroll)
    }

    /**
     * Returns subtle alpha for filter chips:
     * - Checked chips or "All" filter chips always render at full opacity (1.0f).
     * - Unchecked chips with count == 0 dim to 0.80f so populated filters stand out without losing contrast.
     */
    fun filterChipAlpha(count: Int, isChecked: Boolean, isAllFilter: Boolean = false): Float {
        return if (isChecked || isAllFilter || count > 0) 1.0f else 0.80f
    }
}

/**
 * Smoothly scrolls this [HorizontalScrollView] so [chip] is centered within the viewport.
 * Safe to call in both RTL and LTR layouts; no-op if layout has not completed yet.
 */
fun HorizontalScrollView.smoothScrollChipIntoCenter(chip: View) {
    post {
        if (!isAttachedToWindow || !chip.isAttachedToWindow) return@post
        val contentChild = getChildAt(0) ?: return@post
        val targetX = HisnChipBarMath.computeCenterScrollX(
            chipLeft = chip.left + contentChild.left,
            chipWidth = chip.width,
            viewportWidth = width,
            contentWidth = contentChild.width
        )
        smoothScrollTo(targetX, 0)
    }
}

/**
 * Convenience helper: scrolls the parent [HorizontalScrollView] (if any) to center [chip].
 */
fun ChipGroup.scrollChipIntoCenterIfInScrollView(chip: Chip) {
    val hsv = parent as? HorizontalScrollView ?: return
    hsv.smoothScrollChipIntoCenter(chip)
}
