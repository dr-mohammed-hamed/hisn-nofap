package com.drmohammed.antiporn.ui.splash

import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import org.junit.Assert.assertEquals
import org.junit.Test

class SplashPresentationPolicyTest {

    @Test
    fun skipsWhenAlreadyShownColdSplash() {
        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = true,
            isLowRam = false,
            isPlusActive = true,
            activeIconId = PlusIconId.PLUS_GOLD,
            activeThemeId = PlusThemeId.MIDNIGHT_AMOLED
        )
        assertEquals(SplashMode.SKIP, decision.mode)
        assertEquals(SplashAccentVariant.EMERALD, decision.accent)
    }

    @Test
    fun skipsOnLowRamEvenWhenPlusGoldIsActive() {
        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = true,
            isPlusActive = true,
            activeIconId = PlusIconId.PLUS_GOLD,
            activeThemeId = PlusThemeId.DEEP_SAPPHIRE
        )
        assertEquals(SplashMode.SKIP, decision.mode)
        assertEquals(SplashAccentVariant.EMERALD, decision.accent)
    }

    @Test
    fun skipsForAllStealthIconsWhenPlusActive() {
        val stealthIcons = listOf(
            PlusIconId.STEALTH_NOTES,
            PlusIconId.STEALTH_CALCULATOR,
            PlusIconId.STEALTH_UTILITY,
            PlusIconId.STEALTH_WEATHER
        )
        for (icon in stealthIcons) {
            val decision = SplashPresentationPolicy.resolve(
                hasShownColdSplash = false,
                isLowRam = false,
                isPlusActive = true,
                activeIconId = icon,
                activeThemeId = PlusThemeId.DEFAULT_EMERALD
            )
            assertEquals("Expected SKIP for $icon", SplashMode.SKIP, decision.mode)
            assertEquals(SplashAccentVariant.EMERALD, decision.accent)
        }
    }

    @Test
    fun freeUserIgnoresSavedPlusIconAndThemeAndUsesEmerald() {
        val savedIcons = listOf(
            PlusIconId.STEALTH_CALCULATOR,
            PlusIconId.PLUS_GOLD,
            PlusIconId.PLUS_MIDNIGHT
        )
        for (icon in savedIcons) {
            val decision = SplashPresentationPolicy.resolve(
                hasShownColdSplash = false,
                isLowRam = false,
                isPlusActive = false,
                activeIconId = icon,
                activeThemeId = PlusThemeId.WARM_PARCHMENT
            )
            assertEquals(SplashMode.ANIMATED_GEOMETRIC_DRAW, decision.mode)
            assertEquals(SplashAccentVariant.EMERALD, decision.accent)
        }
    }

    @Test
    fun plusUserWithGoldOrMidnightIconSelectsMatchingAccent() {
        val goldDecision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = true,
            activeIconId = PlusIconId.PLUS_GOLD,
            activeThemeId = PlusThemeId.DEEP_SAPPHIRE
        )
        assertEquals(SplashMode.ANIMATED_GEOMETRIC_DRAW, goldDecision.mode)
        assertEquals(SplashAccentVariant.GOLD, goldDecision.accent)

        val midnightDecision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = true,
            activeIconId = PlusIconId.PLUS_MIDNIGHT,
            activeThemeId = PlusThemeId.WARM_PARCHMENT
        )
        assertEquals(SplashMode.ANIMATED_GEOMETRIC_DRAW, midnightDecision.mode)
        assertEquals(SplashAccentVariant.MIDNIGHT, midnightDecision.accent)

        val emeraldDecision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = true,
            activeIconId = PlusIconId.PLUS_EMERALD,
            activeThemeId = PlusThemeId.MINIMAL_SLATE
        )
        assertEquals(SplashMode.ANIMATED_GEOMETRIC_DRAW, emeraldDecision.mode)
        assertEquals(SplashAccentVariant.EMERALD, emeraldDecision.accent)
    }

    @Test
    fun plusUserWithDefaultIconAndCustomThemeSelectsThemePrimary() {
        val customThemes = listOf(
            PlusThemeId.MIDNIGHT_AMOLED,
            PlusThemeId.DEEP_SAPPHIRE,
            PlusThemeId.WARM_PARCHMENT,
            PlusThemeId.MINIMAL_SLATE
        )
        for (theme in customThemes) {
            val decision = SplashPresentationPolicy.resolve(
                hasShownColdSplash = false,
                isLowRam = false,
                isPlusActive = true,
                activeIconId = PlusIconId.DEFAULT,
                activeThemeId = theme
            )
            assertEquals("Expected ANIMATED for $theme", SplashMode.ANIMATED_GEOMETRIC_DRAW, decision.mode)
            assertEquals("Expected THEME_PRIMARY for $theme", SplashAccentVariant.THEME_PRIMARY, decision.accent)
        }
    }

    @Test
    fun skipsWhenRestoredState() {
        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = false,
            activeIconId = PlusIconId.DEFAULT,
            activeThemeId = PlusThemeId.DEFAULT_EMERALD,
            isRestoredState = true
        )
        assertEquals(SplashMode.SKIP, decision.mode)
        assertEquals(SplashAccentVariant.EMERALD, decision.accent)
    }

    @Test
    fun skipsOnNonLauncherLaunch() {
        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = false,
            activeIconId = PlusIconId.DEFAULT,
            activeThemeId = PlusThemeId.DEFAULT_EMERALD,
            isLauncherLaunch = false
        )
        assertEquals(SplashMode.SKIP, decision.mode)
        assertEquals(SplashAccentVariant.EMERALD, decision.accent)
    }

    @Test
    fun skipsWhenAppLockIsPending() {
        val decision = SplashPresentationPolicy.resolve(
            hasShownColdSplash = false,
            isLowRam = false,
            isPlusActive = false,
            activeIconId = PlusIconId.DEFAULT,
            activeThemeId = PlusThemeId.DEFAULT_EMERALD,
            isAppLockPending = true
        )
        assertEquals(SplashMode.SKIP, decision.mode)
        assertEquals(SplashAccentVariant.EMERALD, decision.accent)
    }
}
