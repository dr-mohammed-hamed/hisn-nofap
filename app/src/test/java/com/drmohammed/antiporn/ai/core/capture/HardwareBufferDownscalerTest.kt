package com.drmohammed.antiporn.ai.core.capture

import android.annotation.SuppressLint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareBufferDownscalerTest {

    @Test
    fun testComputeScaledDimensions_preservesAspectRatioWithRoundToInt() {
        // 1080x2400 -> maxDim 924: scale = 924 / 2400 = 0.385 -> 1080 * 0.385 = 415.8 -> 416
        assertEquals(416 to 924, HardwareBufferDownscaler.computeScaledDimensions(1080, 2400, 924))
        // Landscape 2400x1080 -> maxDim 924
        assertEquals(924 to 416, HardwareBufferDownscaler.computeScaledDimensions(2400, 1080, 924))
        // No upscaling when already smaller than maxDim
        assertEquals(400 to 600, HardwareBufferDownscaler.computeScaledDimensions(400, 600, 924))
        // Exact maxDim and square aspect ratio
        assertEquals(924 to 924, HardwareBufferDownscaler.computeScaledDimensions(924, 924, 924))
        // Tiny non-degenerate source clamps to at least 1x1
        assertEquals(1 to 1, HardwareBufferDownscaler.computeScaledDimensions(1, 1, 924))
        // Degenerate inputs return 0x0
        assertEquals(0 to 0, HardwareBufferDownscaler.computeScaledDimensions(0, 600, 924))
        assertEquals(0 to 0, HardwareBufferDownscaler.computeScaledDimensions(400, -1, 924))
        assertEquals(0 to 0, HardwareBufferDownscaler.computeScaledDimensions(400, 600, 0))
        assertEquals(0 to 0, HardwareBufferDownscaler.computeScaledDimensions(400, 600, -16))
    }

    @SuppressLint("NewApi")
    @Test
    fun testDownscale_returnsNullEarlyOnInvalidMaxDimOrPreApiQOrNullBuffer() {
        val downscaler = HardwareBufferDownscaler()
        var targetAcquired = false

        assertNull(
            downscaler.downscale(
                hwBuffer = null,
                colorSpace = null,
                maxDim = 0
            ) { _, _ ->
                targetAcquired = true
                null
            }
        )
        assertNull(
            downscaler.downscale(
                hwBuffer = null,
                colorSpace = null,
                maxDim = -100
            ) { _, _ ->
                targetAcquired = true
                null
            }
        )
        assertNull(
            downscaler.downscale(
                hwBuffer = null,
                colorSpace = null,
                maxDim = 924
            ) { _, _ ->
                targetAcquired = true
                null
            }
        )

        downscaler.close()
        assertNull(
            downscaler.downscale(
                hwBuffer = null,
                colorSpace = null,
                maxDim = 924
            ) { _, _ ->
                targetAcquired = true
                null
            }
        )
        assertFalse(targetAcquired)
    }

    @Test
    fun testClose_isIdempotentOnJvm() {
        val downscaler = HardwareBufferDownscaler()
        downscaler.close()
        downscaler.close()
    }
}
