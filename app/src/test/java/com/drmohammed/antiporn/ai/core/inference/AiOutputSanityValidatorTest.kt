package com.drmohammed.antiporn.ai.core.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteOrder

class AiOutputSanityValidatorTest {

    private fun allocateYoloTensor(
        channels: Int = HalalifyGenderDetector.OUTPUT_CHANNELS,
        candidates: Int = HalalifyGenderDetector.NUM_CANDIDATES
    ): Array<Array<FloatArray>> = Array(1) { Array(channels) { FloatArray(candidates) } }

    @Test
    fun testCreateDeterministicTestInputBuffer_hasExpectedShapeOrderAndNonBlankValues() {
        val buf1 = AiOutputSanityValidator.createDeterministicTestInputBuffer()
        val buf2 = AiOutputSanityValidator.createDeterministicTestInputBuffer()

        val expectedBytes = 1 * 416 * 416 * 3 * 4
        assertTrue(buf1.isDirect)
        assertEquals(ByteOrder.nativeOrder(), buf1.order())
        assertEquals(expectedBytes, buf1.capacity())
        assertEquals(0, buf1.position())

        val floats1 = FloatArray(1 * 416 * 416 * 3)
        val floats2 = FloatArray(1 * 416 * 416 * 3)
        buf1.asFloatBuffer().get(floats1)
        buf2.asFloatBuffer().get(floats2)

        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE
        var nonZeroCount = 0
        for (i in floats1.indices) {
            val v = floats1[i]
            assertTrue("Value at $i must be finite", v.isFinite())
            assertTrue("Value at $i must be in [0, 1]", v in 0f..1f)
            assertEquals("Buffer must be deterministic at $i", v, floats2[i], 0f)
            if (v > 0f) nonZeroCount++
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        assertTrue("Buffer must not be blank", nonZeroCount > floats1.size / 2)
        assertTrue("Buffer must contain gradient/checkerboard variation", (maxVal - minVal) > 0.5f)
    }

    @Test
    fun testValidateOutput_passesWithinFp16PixelSpaceAndConfidenceTolerance() {
        val ref = allocateYoloTensor()
        val cand = allocateYoloTensor()

        // Pixel-space coordinates [0..832]: FP16 1 ULP is 0.25-0.50; small FP16 drift must pass
        ref[0][0][100] = 200f
        cand[0][0][100] = 200.50f
        ref[0][2][100] = 600f
        cand[0][2][100] = 601.5f // 0.25% drift, realistic FP16 rounding at 600px
        ref[0][4][100] = 0.85f
        cand[0][4][100] = 0.74f // confidence delta 0.11f <= 0.15f

        val result = AiOutputSanityValidator.validateOutput(ref, cand)
        assertTrue(result.isValid)
        assertFalse(result.hasNonFinite)
        assertEquals(1.5f, result.maxAbsDelta, 0.001f)
    }

    @Test
    fun testValidateOutput_rejectsNanOrInfAnywhereInTensor() {
        val ref = allocateYoloTensor()
        ref[0][4][0] = 0.5f
        val candNan = allocateYoloTensor()
        candNan[0][4][0] = 0.5f
        candNan[0][6][HalalifyGenderDetector.NUM_CANDIDATES - 1] = Float.NaN

        val nanResult = AiOutputSanityValidator.validateOutput(ref, candNan)
        assertFalse(nanResult.isValid)
        assertTrue(nanResult.hasNonFinite)

        val candInf = allocateYoloTensor()
        candInf[0][4][0] = 0.5f
        candInf[0][2][5000] = Float.POSITIVE_INFINITY
        val infResult = AiOutputSanityValidator.validateOutput(ref, candInf)
        assertFalse(infResult.isValid)
        assertTrue(infResult.hasNonFinite)
    }

    @Test
    fun testValidateOutput_rejectsExcessiveBoxDeltaNormalizedAndPixelSpaceAndConfidenceDelta() {
        // Normalized [0..1] box delta > 0.20f on meaningful detection anchor (conf >= 0.15f)
        val refNorm = allocateYoloTensor()
        val candNorm = allocateYoloTensor()
        refNorm[0][4][10] = 0.80f
        candNorm[0][4][10] = 0.80f
        refNorm[0][1][10] = 0.50f
        candNorm[0][1][10] = 0.75f // delta = 0.25f > 0.20f
        val normResult = AiOutputSanityValidator.validateOutput(refNorm, candNorm)
        assertFalse(normResult.isValid)
        assertFalse(normResult.hasNonFinite)
        assertEquals(0.25f, normResult.maxAbsDelta, 0.001f)

        // Pixel-space [0..832] excessive box delta (> 4.0f and > 2% of 200f) on meaningful detection anchor
        val refPx = allocateYoloTensor()
        val candPx = allocateYoloTensor()
        refPx[0][4][10] = 0.80f
        candPx[0][4][10] = 0.80f
        refPx[0][1][10] = 200f
        candPx[0][1][10] = 212f // delta = 12f > 4.0f
        val pxResult = AiOutputSanityValidator.validateOutput(refPx, candPx)
        assertFalse(pxResult.isValid)
        assertFalse(pxResult.hasNonFinite)
        assertEquals(12f, pxResult.maxAbsDelta, 0.001f)

        // Class confidence delta > 0.15f even when box channels are identical
        val refConf = allocateYoloTensor()
        val candConf = allocateYoloTensor()
        refConf[0][4][10] = 0.80f
        candConf[0][4][10] = 0.62f // delta = 0.18f > 0.15f
        val confResult = AiOutputSanityValidator.validateOutput(refConf, candConf)
        assertFalse(confResult.isValid)
        assertFalse(confResult.hasNonFinite)
        assertEquals(0.18f, confResult.maxAbsDelta, 0.001f)
    }

    @Test
    fun testValidateOutput_ignoresBackgroundAnchorBoxNoiseBelowConfidenceThreshold() {
        val ref = allocateYoloTensor()
        val cand = allocateYoloTensor()

        // Meaningful detection anchor matches closely
        ref[0][0][0] = 200f
        cand[0][0][0] = 200.5f
        ref[0][4][0] = 0.85f
        cand[0][4][0] = 0.83f

        // Empty background anchor (max conf = 0.05 < 0.15) has large FP16 box coordinate jitter
        ref[0][0][42] = 12f
        cand[0][0][42] = 180f
        ref[0][4][42] = 0.05f
        cand[0][4][42] = 0.04f

        val result = AiOutputSanityValidator.validateOutput(ref, cand)
        assertTrue("Background anchor box noise (< 0.15 conf) must not false-reject FP16", result.isValid)
        assertEquals(0.5f, result.maxAbsDelta, 0.001f)
    }

    @Test
    fun testValidateOutput_rejectsNanConfidenceLimitExplicitConfidenceOverrideAndAllZeroTensor() {
        val ref = allocateYoloTensor(channels = 7, candidates = 10)
        val cand = allocateYoloTensor(channels = 7, candidates = 10)
        ref[0][4][0] = 0.80f
        cand[0][4][0] = 0.68f // delta = 0.12f

        // NaN maxConfidenceDelta must not bypass validation
        assertFalse(AiOutputSanityValidator.validateOutput(ref, cand, maxDelta = 0.20f, maxConfidenceDelta = Float.NaN).isValid)

        // Explicit maxConfidenceDelta = 0.05f must be respected even when maxDelta > 0.20f
        assertFalse(AiOutputSanityValidator.validateOutput(ref, cand, maxDelta = 0.50f, maxConfidenceDelta = 0.05f).isValid)

        // All-zero dead-GPU candidate must be rejected
        val allZeroRef = allocateYoloTensor(channels = 7, candidates = 10)
        val allZeroCand = allocateYoloTensor(channels = 7, candidates = 10)
        assertFalse(AiOutputSanityValidator.validateOutput(allZeroRef, allZeroCand).isValid)
    }

    @Test
    fun testValidateOutput_rejectsEmptyOrMismatchedShapes() {
        val ref = allocateYoloTensor(channels = 7, candidates = 10)
        val wrongCand = allocateYoloTensor(channels = 7, candidates = 9)
        assertFalse(AiOutputSanityValidator.validateOutput(ref, wrongCand).isValid)
        assertFalse(AiOutputSanityValidator.validateOutput(emptyArray(), emptyArray()).isValid)
    }

    @Test
    fun testIsGpuMeaningfullyFaster_enforcesSpeedupRatioAndZeroGuardsInMsAndMicros() {
        assertTrue(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 85L, xnnpackMedianMs = 100L))
        assertTrue(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 15L, xnnpackMedianMs = 40L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 86L, xnnpackMedianMs = 100L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 40L, xnnpackMedianMs = 40L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 0L, xnnpackMedianMs = 50L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 0L, xnnpackMedianMs = 0L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = -1L, xnnpackMedianMs = 50L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFaster(gpuMedianMs = 10L, xnnpackMedianMs = -1L))

        assertTrue(AiOutputSanityValidator.isGpuMeaningfullyFasterMicros(gpuMedianUs = 400L, xnnpackMedianUs = 800L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFasterMicros(gpuMedianUs = 700L, xnnpackMedianUs = 800L))
        assertFalse(AiOutputSanityValidator.isGpuMeaningfullyFasterMicros(gpuMedianUs = 0L, xnnpackMedianUs = 800L))
    }
}
