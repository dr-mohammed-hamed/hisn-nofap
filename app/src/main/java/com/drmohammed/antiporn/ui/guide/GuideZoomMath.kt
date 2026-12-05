package com.drmohammed.antiporn.ui.guide

import android.content.pm.ActivityInfo
import java.util.Locale
import kotlin.math.abs

/**
 * Pure, JVM-testable geometry, caching, rotation, and asset-discovery helpers
 * for the in-app guide viewer.
 */
object GuideZoomMath {

    private val SLIDE_FILE_REGEX = Regex("^slide_(\\d+)\\.(webp|png|jpe?g)$", RegexOption.IGNORE_CASE)

    /**
     * Returns true only when the user is dragging predominantly horizontally and
     * the zoomed image can no longer pan in that horizontal direction, allowing
     * ViewPager2 to intercept the swipe cleanly without hijacking vertical pans.
     */
    fun shouldReleaseTouchToParent(
        dx: Float,
        dy: Float,
        imageLeft: Float,
        imageRight: Float,
        contentLeft: Float,
        contentWidth: Float,
        edgeEpsilonPx: Float = 1f
    ): Boolean {
        if (contentWidth <= 0f) return false
        val isHorizontalIntent = abs(dx) > abs(dy)
        if (!isHorizontalIntent) return false

        val imageWidth = imageRight - imageLeft
        if (imageWidth <= contentWidth + edgeEpsilonPx) return true

        val atLeftEdge = dx > 0f && imageLeft >= contentLeft - edgeEpsilonPx
        val atRightEdge = dx < 0f && imageRight <= contentLeft + contentWidth + edgeEpsilonPx
        return atLeftEdge || atRightEdge
    }

    /**
     * Computes a power-of-two inSampleSize while preserving headroom for zooming
     * so 16:9 guide slides remain sharp at 2x-3.5x zoom on 720p or split-screen viewports.
     */
    fun calculateZoomSafeSampleSize(
        outWidth: Int,
        outHeight: Int,
        reqWidth: Int,
        reqHeight: Int,
        zoomHeadroomMultiplier: Int = 2
    ): Int {
        if (outWidth <= 0 || outHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        val multiplier = zoomHeadroomMultiplier.coerceAtLeast(1)
        val targetWidth = (reqWidth.toLong() * multiplier).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val targetHeight = (reqHeight.toLong() * multiplier).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        var inSampleSize = 1
        if (outHeight > targetHeight || outWidth > targetWidth) {
            val halfHeight = outHeight / 2
            val halfWidth = outWidth / 2
            while ((halfHeight / inSampleSize) >= targetHeight && (halfWidth / inSampleSize) >= targetWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /**
     * Builds a resolution-aware LruCache key so a slide decoded in split-screen
     * or portrait is re-decoded cleanly if the viewport grows significantly.
     */
    fun buildSlideCacheKey(position: Int, reqWidth: Int, reqHeight: Int): String {
        val bucketW = ((reqWidth.coerceAtLeast(1) + 63) / 64) * 64
        val bucketH = ((reqHeight.coerceAtLeast(1) + 63) / 64) * 64
        return "${position}_${bucketW}x${bucketH}"
    }

    /**
     * Toggles between sensor landscape and unspecified (auto-rotate restored)
     * so leaving landscape does not permanently lock the screen to portrait.
     */
    fun resolveOrientationToggle(isCurrentlyLandscape: Boolean): Int {
        return if (isCurrentlyLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    /**
     * Filters and naturally sorts guide slide asset filenames (e.g., slide_01.webp .. slide_15.webp)
     * into full asset paths ("guide/<filename>").
     */
    fun sortGuideSlideAssetNames(fileNames: Array<String>?): List<String> {
        if (fileNames.isNullOrEmpty()) return emptyList()
        return fileNames
            .mapNotNull { name ->
                val match = SLIDE_FILE_REGEX.matchEntire(name) ?: return@mapNotNull null
                val number = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                number to "guide/$name"
            }
            .sortedBy { it.first }
            .map { it.second }
    }

    fun fallbackSlidePaths(count: Int): List<String> {
        if (count <= 0) return emptyList()
        return (1..count).map { index ->
            "guide/slide_%02d.webp".format(Locale.US, index)
        }
    }
}
