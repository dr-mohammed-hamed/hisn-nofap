package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import org.junit.Assert.assertEquals
import org.junit.Test

class PlusBackdropResolverTest {

    @Test
    fun `fromWire maps valid values and defaults null or unknown to SOFT_BLUR`() {
        assertEquals(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.fromWire(null))
        assertEquals(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.fromWire(""))
        assertEquals(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.fromWire("UNKNOWN_STYLE"))
        assertEquals(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.fromWire("SOFT_BLUR"))
        assertEquals(PlusBackdropStyleId.SHARP, PlusBackdropStyleId.fromWire("SHARP"))
        assertEquals(PlusBackdropStyleId.OFF, PlusBackdropStyleId.fromWire("OFF"))
    }

    @Test
    fun `default PlusAppearancePrefs backdropStyleId is SOFT_BLUR`() {
        assertEquals(PlusBackdropStyleId.SOFT_BLUR, PlusAppearancePrefs().backdropStyleId)
    }

    @Test
    fun `resolveBackdropStyle returns OFF for free user regardless of savedStyle`() {
        assertEquals(
            PlusBackdropStyleId.OFF,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = false,
                savedStyle = PlusBackdropStyleId.SOFT_BLUR
            )
        )
        assertEquals(
            PlusBackdropStyleId.OFF,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = false,
                savedStyle = PlusBackdropStyleId.SHARP
            )
        )
        assertEquals(
            PlusBackdropStyleId.OFF,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = false,
                savedStyle = PlusBackdropStyleId.OFF
            )
        )
    }

    @Test
    fun `resolveBackdropStyle returns savedStyle for Plus user`() {
        assertEquals(
            PlusBackdropStyleId.SOFT_BLUR,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = true,
                savedStyle = PlusBackdropStyleId.SOFT_BLUR
            )
        )
        assertEquals(
            PlusBackdropStyleId.SHARP,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = true,
                savedStyle = PlusBackdropStyleId.SHARP
            )
        )
        assertEquals(
            PlusBackdropStyleId.OFF,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = true,
                savedStyle = PlusBackdropStyleId.OFF
            )
        )
    }

    @Test
    fun `resolveBackdropStyle overrideStyle takes precedence even for free user`() {
        assertEquals(
            PlusBackdropStyleId.SHARP,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = false,
                savedStyle = PlusBackdropStyleId.OFF,
                overrideStyle = PlusBackdropStyleId.SHARP
            )
        )
        assertEquals(
            PlusBackdropStyleId.SOFT_BLUR,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = false,
                savedStyle = PlusBackdropStyleId.OFF,
                overrideStyle = PlusBackdropStyleId.SOFT_BLUR
            )
        )
        assertEquals(
            PlusBackdropStyleId.OFF,
            PlusThemeApplier.resolveBackdropStyle(
                isPlusActive = true,
                savedStyle = PlusBackdropStyleId.SHARP,
                overrideStyle = PlusBackdropStyleId.OFF
            )
        )
    }

    @Test
    fun `resolveTabVeilMultiplier matches tab and assistant chat state`() {
        assertEquals(1.0f, PlusThemeApplier.resolveTabVeilMultiplier(0, false), 0.0001f)
        assertEquals(1.0f, PlusThemeApplier.resolveTabVeilMultiplier(0, true), 0.0001f)
        assertEquals(1.0f, PlusThemeApplier.resolveTabVeilMultiplier(2, false), 0.0001f)
        assertEquals(1.0f, PlusThemeApplier.resolveTabVeilMultiplier(3, false), 0.0001f)
        assertEquals(1.0f, PlusThemeApplier.resolveTabVeilMultiplier(4, true), 0.0001f)
        assertEquals(0.60f, PlusThemeApplier.resolveTabVeilMultiplier(1, false), 0.0001f)
        assertEquals(0.20f, PlusThemeApplier.resolveTabVeilMultiplier(1, true), 0.0001f)
    }
}
