package com.drmohammed.antiporn.plus.domain

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlusThemeApplierTest {

    @Test
    fun freeUserResolvesToDefaultThemeAndFont() {
        assertEquals(
            PlusThemeId.DEFAULT_EMERALD,
            PlusThemeApplier.resolveTheme(
                isPlusActive = false,
                savedTheme = PlusThemeId.MIDNIGHT_AMOLED
            )
        )
        assertEquals(
            PlusFontId.TAJAWAL,
            PlusThemeApplier.resolveFont(
                isPlusActive = false,
                savedFont = PlusFontId.AMIRI
            )
        )
    }

    @Test
    fun plusUserResolvesToSavedThemeAndFont() {
        assertEquals(
            PlusThemeId.DEEP_SAPPHIRE,
            PlusThemeApplier.resolveTheme(
                isPlusActive = true,
                savedTheme = PlusThemeId.DEEP_SAPPHIRE
            )
        )
        assertEquals(
            PlusFontId.IBM_PLEX_ARABIC,
            PlusThemeApplier.resolveFont(
                isPlusActive = true,
                savedFont = PlusFontId.IBM_PLEX_ARABIC
            )
        )
    }

    @Test
    fun previewOverrideAppliesForFreeAndPlusUsers() {
        assertEquals(
            PlusThemeId.WARM_PARCHMENT,
            PlusThemeApplier.resolveTheme(
                isPlusActive = false,
                savedTheme = PlusThemeId.DEFAULT_EMERALD,
                overrideTheme = PlusThemeId.WARM_PARCHMENT
            )
        )
        assertEquals(
            PlusFontId.CAIRO,
            PlusThemeApplier.resolveFont(
                isPlusActive = false,
                savedFont = PlusFontId.TAJAWAL,
                overrideFont = PlusFontId.CAIRO
            )
        )
        assertEquals(
            PlusThemeId.MINIMAL_SLATE,
            PlusThemeApplier.resolveTheme(
                isPlusActive = true,
                savedTheme = PlusThemeId.DEEP_SAPPHIRE,
                overrideTheme = PlusThemeId.MINIMAL_SLATE
            )
        )
    }

    @Test
    fun overlayMappingCoversAllThemesAndFonts() {
        assertNull(PlusThemeApplier.themeOverlayRes(PlusThemeId.DEFAULT_EMERALD))
        assertEquals(
            R.style.ThemeOverlay_Hisn_Palette_MidnightAmoled,
            PlusThemeApplier.themeOverlayRes(PlusThemeId.MIDNIGHT_AMOLED)
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Palette_DeepSapphire,
            PlusThemeApplier.themeOverlayRes(PlusThemeId.DEEP_SAPPHIRE)
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Palette_WarmParchment,
            PlusThemeApplier.themeOverlayRes(PlusThemeId.WARM_PARCHMENT)
        )
        assertEquals(
            R.style.ThemeOverlay_Hisn_Palette_MinimalSlate,
            PlusThemeApplier.themeOverlayRes(PlusThemeId.MINIMAL_SLATE)
        )

        assertEquals(R.style.ThemeOverlay_Hisn_Font_Tajawal, PlusThemeApplier.fontOverlayRes(PlusFontId.TAJAWAL))
        assertEquals(R.style.ThemeOverlay_Hisn_Font_Cairo, PlusThemeApplier.fontOverlayRes(PlusFontId.CAIRO))
        assertEquals(R.style.ThemeOverlay_Hisn_Font_IbmPlex, PlusThemeApplier.fontOverlayRes(PlusFontId.IBM_PLEX_ARABIC))
        assertEquals(R.style.ThemeOverlay_Hisn_Font_Amiri, PlusThemeApplier.fontOverlayRes(PlusFontId.AMIRI))
    }

    @Test
    fun translucentActivitiesSkipPaletteOverlayToPreserveTransparency() {
        org.junit.Assert.assertFalse(PlusThemeApplier.shouldApplyThemeOverlay(isTranslucent = true))
        org.junit.Assert.assertTrue(PlusThemeApplier.shouldApplyThemeOverlay(isTranslucent = false))
    }

    @Test
    fun crashRecoveryAndTrampolineActivitiesSkipAllOverlays() {
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.ui.crash.CrashRecoveryActivity")
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.banking.SafeBankingLauncherActivity")
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.telegramlink.TelegramLinkRouterActivity")
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.shields.GalaxyStoreLauncherActivity")
        )
        org.junit.Assert.assertFalse(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.MainActivity")
        )
        org.junit.Assert.assertFalse(
            PlusThemeApplier.shouldSkipAllOverlays("com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity")
        )
    }

    @Test
    fun forceReapplyOverridesExistingSignatureAfterSplash() {
        val existing = PlusThemeApplier.AppearanceSignature(
            themeId = PlusThemeId.DEEP_SAPPHIRE,
            fontId = PlusFontId.IBM_PLEX_ARABIC
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldApplyOverlay(existingSignature = null, forceReapply = false)
        )
        org.junit.Assert.assertFalse(
            PlusThemeApplier.shouldApplyOverlay(existingSignature = existing, forceReapply = false)
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldApplyOverlay(existingSignature = existing, forceReapply = true)
        )
    }

    @Test
    fun resumeRecreatesOnlyWhenThemeOrFontSignatureChanged() {
        val base = PlusThemeApplier.AppearanceSignature(
            themeId = PlusThemeId.DEFAULT_EMERALD,
            fontId = PlusFontId.TAJAWAL
        )
        val themeChanged = base.copy(themeId = PlusThemeId.DEEP_SAPPHIRE)
        val fontChanged = base.copy(fontId = PlusFontId.IBM_PLEX_ARABIC)

        org.junit.Assert.assertFalse(
            PlusThemeApplier.shouldRecreateOnResume(appliedSignature = null, currentSignature = themeChanged)
        )
        org.junit.Assert.assertFalse(
            PlusThemeApplier.shouldRecreateOnResume(appliedSignature = base, currentSignature = base)
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldRecreateOnResume(appliedSignature = base, currentSignature = themeChanged)
        )
        org.junit.Assert.assertTrue(
            PlusThemeApplier.shouldRecreateOnResume(appliedSignature = base, currentSignature = fontChanged)
        )
    }

    @Test
    fun everyThemeAndFontEntryHasUniqueOverlayMapping() {
        val themeOverlays = PlusThemeId.entries
            .filter { it != PlusThemeId.DEFAULT_EMERALD }
            .map { PlusThemeApplier.themeOverlayRes(it) }
        org.junit.Assert.assertTrue(themeOverlays.all { it != null })
        assertEquals(themeOverlays.size, themeOverlays.toSet().size)

        val fontOverlays = PlusFontId.entries.map { PlusThemeApplier.fontOverlayRes(it) }
        org.junit.Assert.assertTrue(fontOverlays.all { it != 0 })
        assertEquals(fontOverlays.size, fontOverlays.toSet().size)
    }
}
