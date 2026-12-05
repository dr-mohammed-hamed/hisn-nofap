package com.drmohammed.antiporn.ui.guide

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideZoomMathTest {

    @Test
    fun shouldReleaseTouchToParent_verticalPanAtLeftEdge_returnsFalse() {
        val release = GuideZoomMath.shouldReleaseTouchToParent(
            dx = 2f,
            dy = 25f,
            imageLeft = 0f,
            imageRight = 2000f,
            contentLeft = 0f,
            contentWidth = 1080f
        )
        assertFalse(release)
    }

    @Test
    fun shouldReleaseTouchToParent_horizontalSwipeRightAtLeftEdge_returnsTrue() {
        val release = GuideZoomMath.shouldReleaseTouchToParent(
            dx = 18f,
            dy = 3f,
            imageLeft = 0f,
            imageRight = 2000f,
            contentLeft = 0f,
            contentWidth = 1080f
        )
        assertTrue(release)
    }

    @Test
    fun shouldReleaseTouchToParent_horizontalSwipeLeftAtLeftEdge_returnsFalse() {
        val release = GuideZoomMath.shouldReleaseTouchToParent(
            dx = -18f,
            dy = 2f,
            imageLeft = 0f,
            imageRight = 2000f,
            contentLeft = 0f,
            contentWidth = 1080f
        )
        assertFalse(release)
    }

    @Test
    fun shouldReleaseTouchToParent_horizontalSwipeLeftAtRightEdge_returnsTrue() {
        val release = GuideZoomMath.shouldReleaseTouchToParent(
            dx = -20f,
            dy = 4f,
            imageLeft = -920f,
            imageRight = 1080f,
            contentLeft = 0f,
            contentWidth = 1080f
        )
        assertTrue(release)
    }

    @Test
    fun shouldReleaseTouchToParent_midImageHorizontalPan_returnsFalse() {
        val release = GuideZoomMath.shouldReleaseTouchToParent(
            dx = -15f,
            dy = 2f,
            imageLeft = -200f,
            imageRight = 1800f,
            contentLeft = 0f,
            contentWidth = 1080f
        )
        assertFalse(release)
    }

    @Test
    fun calculateZoomSafeSampleSize_preservesFullResolutionForStandardSlidesOn720p() {
        val sample = GuideZoomMath.calculateZoomSafeSampleSize(
            outWidth = 1376,
            outHeight = 768,
            reqWidth = 720,
            reqHeight = 1280
        )
        assertEquals(1, sample)
    }

    @Test
    fun calculateZoomSafeSampleSize_downsamplesVeryLargeImagesSafely() {
        val sample = GuideZoomMath.calculateZoomSafeSampleSize(
            outWidth = 8000,
            outHeight = 6000,
            reqWidth = 1000,
            reqHeight = 1000
        )
        assertEquals(2, sample)
    }

    @Test
    fun resolveOrientationToggle_togglesBetweenSensorLandscapeAndUnspecified() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            GuideZoomMath.resolveOrientationToggle(isCurrentlyLandscape = false)
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            GuideZoomMath.resolveOrientationToggle(isCurrentlyLandscape = true)
        )
    }

    @Test
    fun sortGuideSlideAssetNames_sortsNumericallyAndIgnoresNonSlides() {
        val sorted = GuideZoomMath.sortGuideSlideAssetNames(
            arrayOf("slide_10.webp", "README.md", "slide_2.webp", "slide_01.webp", "thumb.png")
        )
        assertEquals(
            listOf("guide/slide_01.webp", "guide/slide_2.webp", "guide/slide_10.webp"),
            sorted
        )
    }

    @Test
    fun buildSlideCacheKey_changesWhenViewportSizeBucketChanges() {
        val small = GuideZoomMath.buildSlideCacheKey(0, 540, 960)
        val large = GuideZoomMath.buildSlideCacheKey(0, 1080, 2400)
        assertFalse(small == large)
    }

    @Test
    fun shouldReleaseTouchToParent_zeroContentWidth_returnsFalse() {
        assertFalse(
            GuideZoomMath.shouldReleaseTouchToParent(
                dx = 20f,
                dy = 0f,
                imageLeft = 0f,
                imageRight = 1000f,
                contentLeft = 0f,
                contentWidth = 0f
            )
        )
    }

    @Test
    fun shouldReleaseTouchToParent_imageFitsInsideViewport_returnsTrueOnHorizontalSwipe() {
        assertTrue(
            GuideZoomMath.shouldReleaseTouchToParent(
                dx = -12f,
                dy = 2f,
                imageLeft = 100f,
                imageRight = 980f,
                contentLeft = 0f,
                contentWidth = 1080f
            )
        )
    }

    @Test
    fun sortGuideSlideAssetNames_nullOrEmpty_returnsEmptyList() {
        assertEquals(emptyList<String>(), GuideZoomMath.sortGuideSlideAssetNames(null))
        assertEquals(emptyList<String>(), GuideZoomMath.sortGuideSlideAssetNames(emptyArray()))
    }

    @Test
    fun fallbackSlidePaths_generatesZeroPaddedSequentialPaths() {
        assertEquals(emptyList<String>(), GuideZoomMath.fallbackSlidePaths(0))
        assertEquals(
            listOf("guide/slide_01.webp", "guide/slide_02.webp", "guide/slide_03.webp"),
            GuideZoomMath.fallbackSlidePaths(3)
        )
    }
}
