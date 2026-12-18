package com.drmohammed.antiporn.accessibility.core

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

class StandaloneVisionAiDelegateTest {

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    @Test
    fun testComputeScaledDimensions_portraitDownscalesToMaxDim() {
        val result = StandaloneVisionAiDelegate.computeScaledDimensions(1080, 2400, 924)
        assertEquals(Pair(416, 924), result)
    }

    @Test
    fun testComputeScaledDimensions_smallerThanMaxDim_preservesSize() {
        val result = StandaloneVisionAiDelegate.computeScaledDimensions(400, 800, 924)
        assertEquals(Pair(400, 800), result)
    }

    @Test
    fun testComputeScaledDimensions_invalidDimensions_returnsZeroPair() {
        val result = StandaloneVisionAiDelegate.computeScaledDimensions(0, 100, 924)
        assertEquals(Pair(0, 0), result)
        assertEquals(Pair(0, 0), StandaloneVisionAiDelegate.computeScaledDimensions(100, 100, -1))
    }

    @Test
    fun testComputeScaledDimensions_landscapeAndExactBoundary() {
        assertEquals(Pair(924, 416), StandaloneVisionAiDelegate.computeScaledDimensions(2400, 1080, 924))
        assertEquals(Pair(924, 924), StandaloneVisionAiDelegate.computeScaledDimensions(924, 924, 924))
    }

    @Test
    fun testComputeScaledDimensions_custom416And924Boundaries() {
        assertEquals(Pair(187, 416), StandaloneVisionAiDelegate.computeScaledDimensions(1080, 2400, 416))
        assertEquals(Pair(416, 416), StandaloneVisionAiDelegate.computeScaledDimensions(416, 416, 416))
        assertEquals(Pair(924, 520), StandaloneVisionAiDelegate.computeScaledDimensions(1920, 1080, 924))
    }

    @Test
    fun testSelectBestCaptureWindowIndex_smallFocusedDialogDoesNotBeatLargeTargetApp() {
        val displayArea = 720L * 1600L
        val largeTarget = StandaloneVisionAiDelegate.WindowCandidate(
            area = (displayArea * 0.85).toLong(),
            isFocused = false,
            isTarget = true
        )
        val smallFocusedDialog = StandaloneVisionAiDelegate.WindowCandidate(
            area = (displayArea * 0.10).toLong(),
            isFocused = true,
            isTarget = true
        )
        val nonTargetPopup = StandaloneVisionAiDelegate.WindowCandidate(
            area = (displayArea * 0.08).toLong(),
            isFocused = true,
            isTarget = false
        )

        val bestIdx = StandaloneVisionAiDelegate.selectBestCaptureWindowIndex(
            candidates = listOf(smallFocusedDialog, largeTarget, nonTargetPopup),
            displayArea = displayArea
        )
        assertEquals(1, bestIdx)
    }

    @Test
    fun testSelectBestCaptureWindowIndex_singleSmallTargetGetsFocusAndTargetPriority() {
        val displayArea = 720L * 1600L
        val singleTargetPip = StandaloneVisionAiDelegate.WindowCandidate(
            area = (displayArea * 0.15).toLong(),
            isFocused = true,
            isTarget = true
        )
        val backgroundLauncher = StandaloneVisionAiDelegate.WindowCandidate(
            area = displayArea,
            isFocused = false,
            isTarget = false
        )

        val bestIdx = StandaloneVisionAiDelegate.selectBestCaptureWindowIndex(
            candidates = listOf(backgroundLauncher, singleTargetPip),
            displayArea = displayArea
        )
        assertEquals(1, bestIdx)
    }

    @Test
    fun testReconcileEffectiveWindowBounds_handlesExactInsetAndPhysicalParity() {
        // 1. Exact match within 2px keeps windowBounds
        val insetWin = rect(0, 80, 720, 1520)
        val exact = StandaloneVisionAiDelegate.reconcileEffectiveWindowBounds(
            windowBounds = insetWin,
            hwWidth = 720,
            hwHeight = 1440,
            physicalW = 720,
            physicalH = 1600
        )
        assertEquals(0, exact.left)
        assertEquals(80, exact.top)
        assertEquals(720, exact.right)
        assertEquals(1520, exact.bottom)

        // 2. HardwareBuffer equals full physical screen while windowBounds was inset -> full screen
        val fullBuffer = StandaloneVisionAiDelegate.reconcileEffectiveWindowBounds(
            windowBounds = insetWin,
            hwWidth = 720,
            hwHeight = 1600,
            physicalW = 720,
            physicalH = 1600
        )
        assertEquals(0, fullBuffer.left)
        assertEquals(0, fullBuffer.top)
        assertEquals(720, fullBuffer.right)
        assertEquals(1600, fullBuffer.bottom)

        // 3. Full-screen windowBounds while hwBuffer was cropped/inset -> adjusts to hwBuffer size
        val croppedBuffer = StandaloneVisionAiDelegate.reconcileEffectiveWindowBounds(
            windowBounds = rect(0, 0, 720, 1600),
            hwWidth = 720,
            hwHeight = 1520,
            physicalW = 720,
            physicalH = 1600
        )
        assertEquals(0, croppedBuffer.left)
        assertEquals(0, croppedBuffer.top)
        assertEquals(720, croppedBuffer.right)
        assertEquals(1520, croppedBuffer.bottom)
    }

    @Test
    fun testSelectAvailableSlotIndex_doubleBufferSelection() {
        assertEquals(0, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(false, false)))
        assertEquals(1, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(true, false)))
        assertEquals(0, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(false, true)))
        assertEquals(-1, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(true, true)))
    }

    @Test
    fun testSelectAvailableSlotIndex_withSlotArrayRespectsInUseWhenSlotsNull() {
        val slots = arrayOfNulls<android.graphics.Bitmap>(2)
        assertEquals(1, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(true, false), slots))
        assertEquals(-1, StandaloneVisionAiDelegate.selectAvailableSlotIndex(booleanArrayOf(true, true), slots))
    }
}
