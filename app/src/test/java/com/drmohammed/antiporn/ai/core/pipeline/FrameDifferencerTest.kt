package com.drmohammed.antiporn.ai.core.pipeline

import org.junit.Assert.assertFalse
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
}
