package com.drmohammed.antiporn.ai.core.pipeline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class FrameDifferencerTest {

    private fun createSolidRgbaBuffer(width: Int, height: Int, luma: Int): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(width * height * 4)
        val v = luma.coerceIn(0, 255).toByte()
        for (i in 0 until width * height) {
            buf.put(v)
            buf.put(v)
            buf.put(v)
            buf.put(255.toByte())
        }
        buf.rewind()
        return buf
    }

    @Test
    fun testHasScreenChanged_doesNotDriftBaselineOnUnchangedFrames() {
        var now = 1000L
        val differencer = FrameDifferencer(
            pixelDiffThreshold = 15,
            changeRatioThreshold = 0.05f,
            heartbeatIntervalMs = 10_000L,
            timeProvider = { now }
        )

        val w = 32
        val h = 32
        val stride = w * 4

        // Burn through the 10 forced reset burst frames at baseline luma = 100
        val baseline = createSolidRgbaBuffer(w, h, 100)
        repeat(FrameDifferencer.BURST_FRAMES_ON_RESET) {
            now += 16L
            assertTrue(differencer.hasScreenChanged(baseline.duplicate(), w, h, stride, 4))
        }

        // Gradual fade-in (+10 luma per frame): each single step is < 15 threshold,
        // so step 1 returns false without overwriting baseline=100; step 2 reaches luma=120
        // which differs by 20 > 15 against the true baseline=100 and triggers hasScreenChanged=true!
        now += 16L
        val step1 = createSolidRgbaBuffer(w, h, 110)
        assertFalse("Sub-threshold step should not trigger yet", differencer.hasScreenChanged(step1, w, h, stride, 4))

        now += 16L
        val step2 = createSolidRgbaBuffer(w, h, 120)
        assertTrue(
            "Accumulated drift relative to last scanned baseline must trigger instead of drifting",
            differencer.hasScreenChanged(step2, w, h, stride, 4)
        )
    }

    @Test
    fun testHasScreenChanged_excludesVisibleMaskPixelsAndHandlesFullOcclusion() {
        var now = 1000L
        val differencer = FrameDifferencer(
            stepX = 4,
            stepY = 4,
            pixelDiffThreshold = 15,
            changeRatioThreshold = 0.05f,
            heartbeatIntervalMs = 10_000L,
            timeProvider = { now }
        )
        val w = 32
        val h = 32
        val stride = w * 4
        val baseline = createSolidRgbaBuffer(w, h, 80)
        repeat(FrameDifferencer.BURST_FRAMES_ON_RESET) {
            now += 16L
            differencer.hasScreenChanged(baseline.duplicate(), w, h, stride, 4)
        }

        // Change only the top-left quadrant, then mask it out.
        val topLeftChanged = createSolidRgbaBuffer(w, h, 80)
        for (y in 0 until h / 2) {
            for (x in 0 until w / 2) {
                val off = y * stride + x * 4
                topLeftChanged.put(off, 240.toByte())
                topLeftChanged.put(off + 1, 240.toByte())
                topLeftChanged.put(off + 2, 240.toByte())
            }
        }
        topLeftChanged.rewind()
        val mask = listOf(FrameDifferencer.NormalizedMaskRect(0f, 0f, 0.5f, 0.5f))
        now += 16L
        assertFalse(differencer.hasScreenChanged(topLeftChanged, w, h, stride, 4, excludedMasks = mask))

        // Fully occluded frame produces changeRatio = 0f rather than crashing or dividing by zero.
        val fullMask = listOf(FrameDifferencer.NormalizedMaskRect(0f, 0f, 1f, 1f))
        val bright = createSolidRgbaBuffer(w, h, 250)
        now += 16L
        assertFalse(differencer.hasScreenChanged(bright, w, h, stride, 4, excludedMasks = fullMask))
        assertTrue(differencer.lastChangeRatio == 0f)
    }

    @Test
    fun testConstructor_nonPositiveStepThrowsIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) {
            FrameDifferencer(stepX = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameDifferencer(stepX = -4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameDifferencer(stepY = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameDifferencer(stepY = -2)
        }
    }

    @Test
    fun testHasScreenChanged_invalidStridesFailClosedWithoutCrashing() {
        var now = 1000L
        val differencer = FrameDifferencer(
            heartbeatIntervalMs = 10_000L,
            timeProvider = { now }
        )
        val w = 32
        val h = 32
        val stride = w * 4
        val buf = createSolidRgbaBuffer(w, h, 100)

        // Burn through reset burst so valid identical frames would normally return false.
        repeat(FrameDifferencer.BURST_FRAMES_ON_RESET) {
            now += 16L
            differencer.hasScreenChanged(buf.duplicate(), w, h, stride, 4)
        }
        now += 16L
        assertFalse(differencer.hasScreenChanged(buf.duplicate(), w, h, stride, 4))

        // Invalid rowStride or pixelStride must safely return true (fail-closed) without crashing.
        now += 16L
        assertTrue(differencer.hasScreenChanged(buf.duplicate(), w, h, rowStride = 0, pixelStride = 4))
        assertTrue(differencer.hasScreenChanged(buf.duplicate(), w, h, rowStride = -16, pixelStride = 4))
        assertTrue(
            differencer.hasScreenChanged(
                buf.duplicate(),
                w,
                h,
                rowStride = FrameDifferencer.MAX_DIM * 4 + 4,
                pixelStride = 4
            )
        )
        assertTrue(differencer.hasScreenChanged(buf.duplicate(), w, h, rowStride = stride, pixelStride = 0))
        assertTrue(differencer.hasScreenChanged(buf.duplicate(), w, h, rowStride = stride, pixelStride = -1))
        assertTrue(differencer.hasScreenChanged(buf.duplicate(), w, h, rowStride = stride, pixelStride = 5))

        // Undersized buffer must not throw IndexOutOfBoundsException.
        val tinyBuffer = ByteBuffer.allocateDirect(4)
        differencer.hasScreenChanged(tinyBuffer, w, h, rowStride = stride, pixelStride = 4)
    }

    @Test
    fun r02_fullMaskAppliedThenRemovedOnStaticPage_doesNotCauseFakeHardCut() {
        var now = 100L
        val differencer = FrameDifferencer(
            stepX = 8,
            stepY = 4,
            pixelDiffThreshold = 15,
            changeRatioThreshold = 0.01f,
            heartbeatIntervalMs = 1_000L,
            timeProvider = { now }
        )
        val w = 64
        val h = 64
        val stride = w * 4
        val white = createSolidRgbaBuffer(w, h, 255)
        val black = createSolidRgbaBuffer(w, h, 0)
        val fullMask = listOf(FrameDifferencer.NormalizedMaskRect(0f, 0f, 1f, 1f))

        // Frame 1: white unmasked baseline
        assertTrue(differencer.hasScreenChanged(white.duplicate(), w, h, stride, 4, excludedMasks = emptyList()))

        // Frame 2: black under full mask (curtain) during forced burst frames
        now += 100L
        differencer.hasScreenChanged(black.duplicate(), w, h, stride, 4, excludedMasks = fullMask)

        // Frame 3: same white after mask is removed
        now += 100L
        differencer.hasScreenChanged(white.duplicate(), w, h, stride, 4, excludedMasks = emptyList())

        assertTrue(
            "Removing a full curtain over an unchanged white page must NOT report changeRatio=${differencer.lastChangeRatio} (>= 0.70)",
            differencer.lastChangeRatio < 0.70f
        )
        assertFalse("Mask lift must NOT trigger lastHardCutDetected", differencer.lastHardCutDetected)
    }

    @Test
    fun r02_genuineLargeChangeOutsidePartialMask_triggersSingleHardCut() {
        var now = 100L
        val differencer = FrameDifferencer(8, 4, 15, 0.01f, 1_000L, timeProvider = { now })
        val w = 64
        val h = 64
        val stride = w * 4
        val white = createSolidRgbaBuffer(w, h, 255)
        val dark = createSolidRgbaBuffer(w, h, 10)
        val partialMask = listOf(FrameDifferencer.NormalizedMaskRect(0f, 0f, 0.25f, 0.25f))

        differencer.hasScreenChanged(white.duplicate(), w, h, stride, 4, excludedMasks = partialMask)
        now += 100L
        assertTrue(differencer.hasScreenChanged(dark.duplicate(), w, h, stride, 4, excludedMasks = partialMask))
        assertTrue("Wide real change outside mask must set lastHardCutDetected", differencer.lastHardCutDetected)
        assertTrue(differencer.lastChangeRatio >= 0.70f)

        now += 100L
        differencer.hasScreenChanged(dark.duplicate(), w, h, stride, 4, excludedMasks = partialMask)
        assertFalse("Repeated dark frame must not emit a second hard cut", differencer.lastHardCutDetected)
    }
}
