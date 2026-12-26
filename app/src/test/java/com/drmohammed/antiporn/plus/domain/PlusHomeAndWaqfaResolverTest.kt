package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusHomeAndWaqfaResolverTest {

    @Test
    fun resolveHomePresentation_whenFree_alwaysFallsBackToDefaultClassicNoRibbonNoPledge() {
        val prefs = PlusAppearancePrefs(
            showHomeRibbon = true,
            heroStyleId = PlusHeroStyleId.GEOMETRIC,
            heroCustomPledge = "الثبات أمانة"
        )
        val result = PlusHomeAndWaqfaResolver.resolveHomePresentation(isPlusActive = false, prefs = prefs)

        assertFalse(result.showRibbon)
        assertEquals(PlusHeroStyleId.CLASSIC, result.heroStyle)
        assertNull(result.customPledge)
    }

    @Test
    fun resolveHomePresentation_whenPlusActive_respectsRibbonDefaultOnAndOptOut() {
        val defaultOn = PlusHomeAndWaqfaResolver.resolveHomePresentation(
            isPlusActive = true,
            prefs = PlusAppearancePrefs()
        )
        assertTrue(defaultOn.showRibbon)
        assertEquals(PlusHeroStyleId.CLASSIC, defaultOn.heroStyle)
        assertNull(defaultOn.customPledge)

        val optedOut = PlusHomeAndWaqfaResolver.resolveHomePresentation(
            isPlusActive = true,
            prefs = PlusAppearancePrefs(showHomeRibbon = false, heroStyleId = PlusHeroStyleId.MINIMAL)
        )
        assertFalse(optedOut.showRibbon)
        assertEquals(PlusHeroStyleId.MINIMAL, optedOut.heroStyle)
    }

    @Test
    fun resolveHomePresentation_trimsAndCapsCustomPledgeAt120Chars() {
        val blank = PlusHomeAndWaqfaResolver.resolveHomePresentation(
            isPlusActive = true,
            prefs = PlusAppearancePrefs(heroCustomPledge = "   \n  ")
        )
        assertNull(blank.customPledge)

        val longPledge = "   " + "أ".repeat(150) + "   "
        val capped = PlusHomeAndWaqfaResolver.resolveHomePresentation(
            isPlusActive = true,
            prefs = PlusAppearancePrefs(heroCustomPledge = longPledge)
        )
        assertEquals(120, capped.customPledge?.length)
        assertEquals("أ".repeat(120), capped.customPledge)
    }

    @Test
    fun resolveWaqfaThemeOverlayRes_mapsAllFiveStylesAndFreeFallback() {
        assertNull(
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.CLASSIC)
            )
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Waqfa_DawnCalm,
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.DAWN_CALM)
            )
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Waqfa_NightSerenity,
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.NIGHT_SERENITY)
            )
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Waqfa_WarmPaper,
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.WARM_PAPER)
            )
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Waqfa_PureMinimal,
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.PURE_MINIMAL)
            )
        )
        assertNull(
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = false,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.NIGHT_SERENITY)
            )
        )
    }

    @Test
    fun resolveWaqfaThemeOverlayRes_honorsPreviewOverrideForFreeUsers() {
        val prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.CLASSIC)
        assertEquals(
            R.style.ThemeOverlay_Hisn_Waqfa_WarmPaper,
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = false,
                prefs = prefs,
                previewOverride = PlusWaqfaStyleId.WARM_PAPER
            )
        )
        assertNull(
            PlusHomeAndWaqfaResolver.resolveWaqfaThemeOverlayRes(
                isPlusActive = true,
                prefs = PlusAppearancePrefs(waqfaStyleId = PlusWaqfaStyleId.DAWN_CALM),
                previewOverride = PlusWaqfaStyleId.CLASSIC
            )
        )
    }
}
