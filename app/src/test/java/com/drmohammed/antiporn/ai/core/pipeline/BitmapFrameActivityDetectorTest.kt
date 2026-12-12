package com.drmohammed.antiporn.ai.core.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BitmapFrameActivityDetectorTest {

    private fun solidFrame(width: Int, height: Int, gray: Int): IntArray {
        val g = gray.coerceIn(0, 255)
        val argb = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        return IntArray(width * height) { argb }
    }

    @Test
    fun testFirstFrame_alwaysReturnsTrue() {
        val detector = BitmapFrameActivityDetector()
        val frame = solidFrame(200, 400, 120)

        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1000L))
        assertEquals(0, detector.consecutiveStaticSkips)
        assertFalse(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testIdenticalConsecutiveFrames_returnsFalseUntilHeartbeat() {
        val detector = BitmapFrameActivityDetector()
        val frame = solidFrame(200, 400, 120)

        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1000L))
        assertFalse(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1500L))
        assertEquals(1, detector.consecutiveStaticSkips)
        assertFalse(detector.hasChanged(frame, 200, 400, nowElapsedMs = 4500L))
        assertEquals(2, detector.consecutiveStaticSkips)

        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 5000L))
        assertTrue(detector.lastTriggerWasHeartbeat)
        assertEquals(0, detector.consecutiveStaticSkips)
    }

    @Test
    fun testShortVerificationHeartbeat_triggersAt1500MsWhenArmed() {
        val detector = BitmapFrameActivityDetector()
        val frame = solidFrame(200, 400, 120)

        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1000L))
        assertFalse(detector.hasChanged(frame, 200, 400, nowElapsedMs = 2000L, shortHeartbeatActive = true))
        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 2500L, shortHeartbeatActive = true))
        assertTrue(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testSmallNoiseBelowThreshold_returnsFalse() {
        val detector = BitmapFrameActivityDetector()
        val frame1 = solidFrame(200, 400, 100)
        val frame2 = solidFrame(200, 400, 110)

        assertTrue(detector.hasChanged(frame1, 200, 400, nowElapsedMs = 1000L))
        assertFalse(detector.hasChanged(frame2, 200, 400, nowElapsedMs = 1400L))
    }

    @Test
    fun testSlowGradualFadeIn_accumulatesAgainstBaselineAndTriggers() {
        val detector = BitmapFrameActivityDetector()
        assertTrue(detector.hasChanged(solidFrame(200, 400, 50), 200, 400, nowElapsedMs = 1000L))
        assertFalse(detector.hasChanged(solidFrame(200, 400, 60), 200, 400, nowElapsedMs = 1380L))
        assertFalse(detector.hasChanged(solidFrame(200, 400, 70), 200, 400, nowElapsedMs = 1760L))
        assertTrue(detector.hasChanged(solidFrame(200, 400, 80), 200, 400, nowElapsedMs = 2140L))
        assertFalse(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testLocalImageChangeAbove1Percent_returnsTrue() {
        val detector = BitmapFrameActivityDetector()
        val width = 200
        val height = 400
        val frame1 = solidFrame(width, height, 60)
        val frame2 = frame1.copyOf()

        // Change a 5% region (50x80 = 4000 / 80000 pixels) by +80 luma
        val bright = (0xFF shl 24) or (140 shl 16) or (140 shl 8) or 140
        for (y in 100 until 180) {
            for (x in 50 until 100) {
                frame2[y * width + x] = bright
            }
        }

        assertTrue(detector.hasChanged(frame1, width, height, nowElapsedMs = 1000L))
        assertTrue(detector.hasChanged(frame2, width, height, nowElapsedMs = 1400L))
        assertTrue(detector.lastChangeRatio >= 0.01f)
        assertFalse(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testForceNextFrame_triggersScanOnIdenticalFrame() {
        val detector = BitmapFrameActivityDetector()
        val frame = solidFrame(200, 400, 120)

        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1000L))
        assertFalse(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1400L))

        detector.forceNextFrame()
        assertTrue(detector.hasChanged(frame, 200, 400, nowElapsedMs = 1500L))
        assertFalse(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testDimensionChange_resetsAndReturnsTrue() {
        val detector = BitmapFrameActivityDetector()
        assertTrue(detector.hasChanged(solidFrame(200, 400, 120), 200, 400, nowElapsedMs = 1000L))
        assertTrue(detector.hasChanged(solidFrame(400, 200, 120), 400, 200, nowElapsedMs = 1400L))
    }

    @Test
    fun testInvalidDimensions_failClosedReturnsTrue() {
        val detector = BitmapFrameActivityDetector()
        assertTrue(detector.hasChanged(IntArray(0), 0, 100, nowElapsedMs = 1000L))
        assertTrue(detector.hasChanged(IntArray(10), 100, 100, nowElapsedMs = 1000L))
    }

    @Test
    fun testIsoluminantChromaTransition_detectsImmediately() {
        val detector = BitmapFrameActivityDetector()
        // Neutral gray (#808080, luma ~128) replaced by warm skin tone (RGB 190, 115, 90, luma ~134)
        val placeholder = solidFrame(200, 400, 128)
        val skinArgb = (0xFF shl 24) or (190 shl 16) or (115 shl 8) or 90
        val skinFrame = IntArray(200 * 400) { skinArgb }

        assertEquals(ActivityCheckResult.CHANGED_VISUAL, detector.evaluate(placeholder, 200, 400, nowElapsedMs = 1000L))
        assertEquals(ActivityCheckResult.CHANGED_VISUAL, detector.evaluate(skinFrame, 200, 400, nowElapsedMs = 1380L))
        assertFalse(detector.lastTriggerWasHeartbeat)
    }

    @Test
    fun testEvaluate_distinguishesVisualUnchangedAndHeartbeat() {
        val detector = BitmapFrameActivityDetector()
        val frame = solidFrame(200, 400, 120)

        assertEquals(ActivityCheckResult.CHANGED_VISUAL, detector.evaluate(frame, 200, 400, nowElapsedMs = 1000L))
        assertEquals(ActivityCheckResult.UNCHANGED, detector.evaluate(frame, 200, 400, nowElapsedMs = 1500L))
        assertEquals(
            ActivityCheckResult.CHANGED_HEARTBEAT,
            detector.evaluate(frame, 200, 400, nowElapsedMs = 5000L)
        )
    }
}
