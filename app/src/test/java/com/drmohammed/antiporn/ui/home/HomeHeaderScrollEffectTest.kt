package com.drmohammed.antiporn.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeHeaderScrollEffectTest {

    @Test
    fun `computeProgress clamps negative zero midpoint threshold and overflow`() {
        val threshold = 72
        assertEquals(0f, HomeHeaderScrollEffect.computeProgress(-20, threshold), 0.0001f)
        assertEquals(0f, HomeHeaderScrollEffect.computeProgress(0, threshold), 0.0001f)
        assertEquals(0.5f, HomeHeaderScrollEffect.computeProgress(36, threshold), 0.0001f)
        assertEquals(1f, HomeHeaderScrollEffect.computeProgress(72, threshold), 0.0001f)
        assertEquals(1f, HomeHeaderScrollEffect.computeProgress(240, threshold), 0.0001f)
    }

    @Test
    fun `computeProgress guards zero and negative threshold`() {
        assertEquals(0f, HomeHeaderScrollEffect.computeProgress(50, 0), 0.0001f)
        assertEquals(0f, HomeHeaderScrollEffect.computeProgress(50, -10), 0.0001f)
    }

    @Test
    fun `computeHeaderAlphaByte interpolates between 0 and 242`() {
        assertEquals(0, HomeHeaderScrollEffect.computeHeaderAlphaByte(-0.5f))
        assertEquals(0, HomeHeaderScrollEffect.computeHeaderAlphaByte(0f))
        assertEquals(121, HomeHeaderScrollEffect.computeHeaderAlphaByte(0.5f))
        assertEquals(242, HomeHeaderScrollEffect.computeHeaderAlphaByte(1f))
        assertEquals(242, HomeHeaderScrollEffect.computeHeaderAlphaByte(2f))
        assertEquals(0, HomeHeaderScrollEffect.computeHeaderAlphaByte(Float.NaN))
    }

    @Test
    fun `computeDividerAlpha interpolates between 0 and 0_18`() {
        assertEquals(0f, HomeHeaderScrollEffect.computeDividerAlpha(-1f), 0.0001f)
        assertEquals(0f, HomeHeaderScrollEffect.computeDividerAlpha(0f), 0.0001f)
        assertEquals(0.09f, HomeHeaderScrollEffect.computeDividerAlpha(0.5f), 0.0001f)
        assertEquals(0.18f, HomeHeaderScrollEffect.computeDividerAlpha(1f), 0.0001f)
        assertEquals(0.18f, HomeHeaderScrollEffect.computeDividerAlpha(3f), 0.0001f)
        assertEquals(0f, HomeHeaderScrollEffect.computeDividerAlpha(Float.NaN), 0.0001f)
    }
}
