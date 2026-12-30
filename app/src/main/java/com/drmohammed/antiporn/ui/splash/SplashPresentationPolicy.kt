package com.drmohammed.antiporn.ui.splash

import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId

enum class SplashMode {
    SKIP,
    ANIMATED_GEOMETRIC_DRAW
}

enum class SplashAccentVariant {
    EMERALD,
    GOLD,
    MIDNIGHT,
    THEME_PRIMARY
}

data class SplashPresentationDecision(
    val mode: SplashMode,
    val accent: SplashAccentVariant
)

/**
 * Pure-JVM policy determining whether the in-app geometric AVD splash overlay should run
 * on cold start and which accent palette it should use.
 *
 * Skips on warm starts, restored state (rotation/theme change/`recreate()`), non-launcher
 * launches (widgets, notifications, deep links), pending app-lock prompts, low-RAM devices,
 * and stealth icons across all supported API levels so stealth icons never leak the shield.
 */
object SplashPresentationPolicy {

    fun isStealthIcon(iconId: PlusIconId): Boolean = when (iconId) {
        PlusIconId.STEALTH_NOTES,
        PlusIconId.STEALTH_CALCULATOR,
        PlusIconId.STEALTH_UTILITY,
        PlusIconId.STEALTH_WEATHER -> true
        PlusIconId.DEFAULT,
        PlusIconId.PLUS_GOLD,
        PlusIconId.PLUS_MIDNIGHT,
        PlusIconId.PLUS_EMERALD -> false
    }

    fun resolve(
        hasShownColdSplash: Boolean,
        isLowRam: Boolean,
        isPlusActive: Boolean,
        activeIconId: PlusIconId,
        activeThemeId: PlusThemeId,
        isRestoredState: Boolean = false,
        isLauncherLaunch: Boolean = true,
        isAppLockPending: Boolean = false
    ): SplashPresentationDecision {
        val effectiveIcon = if (isPlusActive) activeIconId else PlusIconId.DEFAULT
        val effectiveTheme = if (isPlusActive) activeThemeId else PlusThemeId.DEFAULT_EMERALD

        if (
            hasShownColdSplash ||
            isLowRam ||
            isRestoredState ||
            !isLauncherLaunch ||
            isAppLockPending ||
            isStealthIcon(effectiveIcon)
        ) {
            return SplashPresentationDecision(
                mode = SplashMode.SKIP,
                accent = SplashAccentVariant.EMERALD
            )
        }

        val accent = when {
            effectiveIcon == PlusIconId.PLUS_GOLD -> SplashAccentVariant.GOLD
            effectiveIcon == PlusIconId.PLUS_MIDNIGHT -> SplashAccentVariant.MIDNIGHT
            effectiveIcon == PlusIconId.PLUS_EMERALD -> SplashAccentVariant.EMERALD
            effectiveTheme != PlusThemeId.DEFAULT_EMERALD -> SplashAccentVariant.THEME_PRIMARY
            else -> SplashAccentVariant.EMERALD
        }

        return SplashPresentationDecision(
            mode = SplashMode.ANIMATED_GEOMETRIC_DRAW,
            accent = accent
        )
    }
}
