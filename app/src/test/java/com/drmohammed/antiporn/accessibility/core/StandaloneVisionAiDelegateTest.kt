package com.drmohammed.antiporn.accessibility.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StandaloneVisionAiDelegateTest {

    @Test
    fun testComputeScaledDimensions_portraitDownscalesToMaxDim() {
        val result = StandaloneVisionAiDelegate.computeScaledDimensions(1080, 2400, 924)
        assertEquals(Pair(415, 924), result)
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
        assertEquals(Pair(924, 415), StandaloneVisionAiDelegate.computeScaledDimensions(2400, 1080, 924))
        assertEquals(Pair(924, 924), StandaloneVisionAiDelegate.computeScaledDimensions(924, 924, 924))
    }

    @Test
    fun testComputeScaledDimensions_custom416And924Boundaries() {
        assertEquals(Pair(187, 416), StandaloneVisionAiDelegate.computeScaledDimensions(1080, 2400, 416))
        assertEquals(Pair(416, 416), StandaloneVisionAiDelegate.computeScaledDimensions(416, 416, 416))
        assertEquals(Pair(924, 519), StandaloneVisionAiDelegate.computeScaledDimensions(1920, 1080, 924))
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
