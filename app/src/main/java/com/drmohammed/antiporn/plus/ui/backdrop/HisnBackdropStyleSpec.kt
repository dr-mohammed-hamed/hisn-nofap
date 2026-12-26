package com.drmohammed.antiporn.plus.ui.backdrop

import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId

/**
 * Pure, JVM-testable rendering parameters for [HisnGeometricBackdropDrawable].
 *
 * Calibrated so the geometric theme backdrop is immediately noticeable, modern,
 * calm, and non-intrusive around floating cards in both Day and Night modes.
 */
internal data class HisnBackdropStyleSpec(
    val ambientAlpha: Float,
    val fillAlpha: Float,
    val primaryStrokeAlpha: Float,
    val secondaryStrokeAlpha: Float,
    val accentStrokeAlpha: Float,
    val primaryStrokeDp: Float,
    val secondaryStrokeDp: Float,
    val accentStrokeDp: Float,
    val centerVeilAlpha: Float,
    val useAmbientLayer: Boolean,
    val useCenterVeil: Boolean
) {
    companion object {
        val OFF = HisnBackdropStyleSpec(
            ambientAlpha = 0f,
            fillAlpha = 0f,
            primaryStrokeAlpha = 0f,
            secondaryStrokeAlpha = 0f,
            accentStrokeAlpha = 0f,
            primaryStrokeDp = 0f,
            secondaryStrokeDp = 0f,
            accentStrokeDp = 0f,
            centerVeilAlpha = 0f,
            useAmbientLayer = false,
            useCenterVeil = false
        )

        fun resolve(
            themeId: PlusThemeId,
            styleId: PlusBackdropStyleId,
            isNight: Boolean,
            isWaqfaMode: Boolean
        ): HisnBackdropStyleSpec {
            if (styleId == PlusBackdropStyleId.OFF) return OFF

            val isAmoledNight = themeId == PlusThemeId.MIDNIGHT_AMOLED && isNight
            val isSharp = styleId == PlusBackdropStyleId.SHARP
            val waqfaFactor = if (isWaqfaMode) 0.86f else 1.0f
            val themeFactor = when (themeId) {
                PlusThemeId.MINIMAL_SLATE -> 0.88f
                PlusThemeId.WARM_PARCHMENT -> 0.96f
                else -> 1.0f
            }
            val factor = waqfaFactor * themeFactor

            val ambientAlpha = when {
                isAmoledNight || isSharp -> 0f
                styleId == PlusBackdropStyleId.SOFT_BLUR && isNight -> 0.22f * factor
                else -> 0.18f * factor
            }

            val fillAlpha = when {
                isAmoledNight -> 0f
                styleId == PlusBackdropStyleId.SOFT_BLUR && isNight -> 0.065f * factor
                styleId == PlusBackdropStyleId.SOFT_BLUR -> 0.050f * factor
                isNight -> 0.080f * factor
                else -> 0.065f * factor
            }

            val primaryStrokeAlpha = when {
                isAmoledNight && styleId == PlusBackdropStyleId.SOFT_BLUR -> 0.065f * factor
                isAmoledNight -> 0.095f * factor
                styleId == PlusBackdropStyleId.SOFT_BLUR && isNight -> 0.140f * factor
                styleId == PlusBackdropStyleId.SOFT_BLUR -> 0.115f * factor
                isNight -> 0.215f * factor
                else -> 0.185f * factor
            }

            val centerVeilAlpha = when {
                isAmoledNight -> 0f
                isNight -> 0.20f
                else -> 0.22f
            }

            return HisnBackdropStyleSpec(
                ambientAlpha = ambientAlpha,
                fillAlpha = fillAlpha,
                primaryStrokeAlpha = primaryStrokeAlpha,
                secondaryStrokeAlpha = primaryStrokeAlpha * 0.78f,
                accentStrokeAlpha = primaryStrokeAlpha * 0.82f,
                primaryStrokeDp = if (isSharp) 1.35f else 1.15f,
                secondaryStrokeDp = if (isSharp) 1.10f else 0.95f,
                accentStrokeDp = if (isSharp) 1.00f else 0.90f,
                centerVeilAlpha = centerVeilAlpha,
                useAmbientLayer = !isAmoledNight && !isSharp,
                useCenterVeil = !isAmoledNight
            )
        }
    }
}
