package com.drmohammed.antiporn.plus.ui.backdrop

import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HisnBackdropStyleSpecTest {

    @Test
    fun `OFF style returns exact OFF spec across all themes and modes`() {
        for (theme in PlusThemeId.entries) {
            for (isNight in listOf(false, true)) {
                for (isWaqfa in listOf(false, true)) {
                    val spec = HisnBackdropStyleSpec.resolve(theme, PlusBackdropStyleId.OFF, isNight, isWaqfa)
                    assertEquals(HisnBackdropStyleSpec.OFF, spec)
                }
            }
        }
    }

    @Test
    fun `SHARP style is zero-bitmap with stronger strokes than SOFT_BLUR`() {
        for (theme in PlusThemeId.entries) {
            for (isNight in listOf(false, true)) {
                for (isWaqfa in listOf(false, true)) {
                    val soft = HisnBackdropStyleSpec.resolve(theme, PlusBackdropStyleId.SOFT_BLUR, isNight, isWaqfa)
                    val sharp = HisnBackdropStyleSpec.resolve(theme, PlusBackdropStyleId.SHARP, isNight, isWaqfa)
                    val isAmoledNight = theme == PlusThemeId.MIDNIGHT_AMOLED && isNight

                    assertTrue("Expected SHARP primary stroke > SOFT_BLUR for $theme night=$isNight waqfa=$isWaqfa", sharp.primaryStrokeAlpha > soft.primaryStrokeAlpha)
                    assertTrue("Expected SHARP secondary stroke > SOFT_BLUR for $theme night=$isNight waqfa=$isWaqfa", sharp.secondaryStrokeAlpha > soft.secondaryStrokeAlpha)
                    assertTrue("Expected SHARP accent stroke > SOFT_BLUR for $theme night=$isNight waqfa=$isWaqfa", sharp.accentStrokeAlpha > soft.accentStrokeAlpha)
                    assertTrue("Expected SHARP primary stroke width > SOFT_BLUR", sharp.primaryStrokeDp > soft.primaryStrokeDp)
                    assertTrue("Expected SHARP secondary stroke width > SOFT_BLUR", sharp.secondaryStrokeDp > soft.secondaryStrokeDp)
                    assertTrue("Expected SHARP accent stroke width > SOFT_BLUR", sharp.accentStrokeDp > soft.accentStrokeDp)
                    assertFalse("Expected SHARP to avoid ambient bitmap", sharp.useAmbientLayer)
                    assertEquals(0f, sharp.ambientAlpha, 0f)
                    if (isAmoledNight) {
                        assertEquals(0f, soft.fillAlpha, 0f)
                        assertEquals(0f, sharp.fillAlpha, 0f)
                        assertFalse(soft.useAmbientLayer)
                    } else {
                        assertTrue("Expected SHARP fill > SOFT_BLUR for $theme night=$isNight waqfa=$isWaqfa", sharp.fillAlpha > soft.fillAlpha)
                        assertTrue(soft.useAmbientLayer)
                        assertTrue(soft.ambientAlpha > 0f)
                    }
                }
            }
        }
    }

    @Test
    fun `effective stroke visibility after center veil remains noticeable yet calm and within unit range`() {
        for (theme in PlusThemeId.entries) {
            for (style in listOf(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.SHARP)) {
                for (isNight in listOf(false, true)) {
                    for (isWaqfa in listOf(false, true)) {
                        val spec = HisnBackdropStyleSpec.resolve(theme, style, isNight, isWaqfa)
                        assertTrue(spec.ambientAlpha in 0f..1f)
                        assertTrue(spec.fillAlpha in 0f..1f)
                        assertTrue(spec.primaryStrokeAlpha in 0f..1f)
                        assertTrue(spec.secondaryStrokeAlpha in 0f..1f)
                        assertTrue(spec.accentStrokeAlpha in 0f..1f)
                        assertTrue(spec.centerVeilAlpha in 0f..1f)

                        val isAmoledNight = theme == PlusThemeId.MIDNIGHT_AMOLED && isNight
                        val effectiveCenterStroke = spec.primaryStrokeAlpha * (1f - spec.centerVeilAlpha)
                        val minFloor = when {
                            isAmoledNight -> 0.055f
                            isWaqfa -> 0.065f
                            else -> 0.075f
                        }
                        assertTrue(
                            "Effective stroke too faint ($effectiveCenterStroke) for $theme $style night=$isNight waqfa=$isWaqfa",
                            effectiveCenterStroke >= minFloor
                        )
                        assertTrue(
                            "Primary stroke too harsh (${spec.primaryStrokeAlpha}) for $theme $style night=$isNight waqfa=$isWaqfa",
                            spec.primaryStrokeAlpha <= 0.24f
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `MIDNIGHT_AMOLED night mode disables ambient wash fills and center veil to preserve true black`() {
        for (style in listOf(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.SHARP)) {
            for (isWaqfa in listOf(false, true)) {
                val spec = HisnBackdropStyleSpec.resolve(
                    PlusThemeId.MIDNIGHT_AMOLED,
                    style,
                    isNight = true,
                    isWaqfaMode = isWaqfa
                )
                assertEquals(0f, spec.ambientAlpha, 0f)
                assertEquals(0f, spec.fillAlpha, 0f)
                assertEquals(0f, spec.centerVeilAlpha, 0f)
                assertFalse(spec.useAmbientLayer)
                assertFalse(spec.useCenterVeil)
                assertTrue(spec.primaryStrokeAlpha in 0.055f..0.10f)
            }
        }
    }

    @Test
    fun `Waqfa mode is strictly calmer than main app across visible styles`() {
        for (theme in PlusThemeId.entries) {
            for (style in listOf(PlusBackdropStyleId.SOFT_BLUR, PlusBackdropStyleId.SHARP)) {
                for (isNight in listOf(false, true)) {
                    val main = HisnBackdropStyleSpec.resolve(theme, style, isNight, isWaqfaMode = false)
                    val waqfa = HisnBackdropStyleSpec.resolve(theme, style, isNight, isWaqfaMode = true)
                    assertTrue(waqfa.primaryStrokeAlpha < main.primaryStrokeAlpha)
                    assertTrue(waqfa.secondaryStrokeAlpha < main.secondaryStrokeAlpha)
                    assertTrue(waqfa.accentStrokeAlpha < main.accentStrokeAlpha)
                    if (main.fillAlpha > 0f) {
                        assertTrue(waqfa.fillAlpha < main.fillAlpha)
                    } else {
                        assertEquals(0f, waqfa.fillAlpha, 0f)
                    }
                    if (main.useAmbientLayer) {
                        assertTrue(waqfa.ambientAlpha < main.ambientAlpha)
                    } else {
                        assertEquals(0f, waqfa.ambientAlpha, 0f)
                    }
                }
            }
        }
    }
}
