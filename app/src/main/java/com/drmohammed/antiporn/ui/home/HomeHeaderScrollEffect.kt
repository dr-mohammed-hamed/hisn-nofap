package com.drmohammed.antiporn.ui.home

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import kotlin.math.roundToInt

/**
 * Zero-allocation scroll effect that smoothly transitions the pinned Home header
 * from transparent to a tinted surface with a subtle bottom hairline divider.
 */
internal class HomeHeaderScrollEffect private constructor(
    private val scrollView: ScrollView,
    private val appBar: AppBarLayout,
    private val divider: View,
    private val thresholdPx: Int
) {
    private val surfaceColor: Int = MaterialColors.getColor(
        appBar,
        com.google.android.material.R.attr.colorSurface,
        Color.TRANSPARENT
    )
    private val backgroundDrawable = ColorDrawable(Color.TRANSPARENT)
    private var lastScrollY: Int = Int.MIN_VALUE
    private var isDetached: Boolean = false

    init {
        appBar.background = backgroundDrawable
        applyForScrollY(scrollView.scrollY)
        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (!isDetached) {
                applyForScrollY(scrollY)
            }
        }
    }

    private fun applyForScrollY(scrollY: Int) {
        if (scrollY == lastScrollY) return
        lastScrollY = scrollY
        val progress = computeProgress(scrollY, thresholdPx)
        val alphaByte = computeHeaderAlphaByte(progress)
        backgroundDrawable.color = ColorUtils.setAlphaComponent(surfaceColor, alphaByte)
        divider.alpha = computeDividerAlpha(progress)
    }

    fun detach() {
        if (isDetached) return
        isDetached = true
        scrollView.setOnScrollChangeListener(null)
    }

    companion object {
        internal const val FADE_DISTANCE_DP = 24f
        internal const val MAX_HEADER_ALPHA_BYTE = 242
        internal const val MAX_DIVIDER_ALPHA = 0.18f

        fun attach(
            scrollView: ScrollView,
            appBar: AppBarLayout,
            divider: View
        ): HomeHeaderScrollEffect {
            val thresholdPx = (FADE_DISTANCE_DP * scrollView.resources.displayMetrics.density).roundToInt()
            return HomeHeaderScrollEffect(
                scrollView = scrollView,
                appBar = appBar,
                divider = divider,
                thresholdPx = thresholdPx
            )
        }

        internal fun computeProgress(scrollY: Int, thresholdPx: Int): Float {
            if (thresholdPx <= 0) return 0f
            return (scrollY.toFloat() / thresholdPx.toFloat()).coerceIn(0f, 1f)
        }

        internal fun computeHeaderAlphaByte(progress: Float): Int {
            val clamped = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
            return (clamped * MAX_HEADER_ALPHA_BYTE).roundToInt().coerceIn(0, MAX_HEADER_ALPHA_BYTE)
        }

        internal fun computeDividerAlpha(progress: Float): Float {
            val clamped = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
            return clamped * MAX_DIVIDER_ALPHA
        }
    }
}
