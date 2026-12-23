package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity.Companion.FreezeDurationPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordShieldSettingsHelpersTest {

    @Test
    fun `resolveFreezeDurationPreset maps standard presets and falls back to custom`() {
        assertEquals(FreezeDurationPreset.M5, WordShieldSettingsActivity.resolveFreezeDurationPreset(5))
        assertEquals(FreezeDurationPreset.M15, WordShieldSettingsActivity.resolveFreezeDurationPreset(15))
        assertEquals(FreezeDurationPreset.M30, WordShieldSettingsActivity.resolveFreezeDurationPreset(30))
        assertEquals(FreezeDurationPreset.H1, WordShieldSettingsActivity.resolveFreezeDurationPreset(60))
        assertEquals(FreezeDurationPreset.CUSTOM, WordShieldSettingsActivity.resolveFreezeDurationPreset(10))
        assertEquals(FreezeDurationPreset.CUSTOM, WordShieldSettingsActivity.resolveFreezeDurationPreset(120))
        assertEquals(FreezeDurationPreset.CUSTOM, WordShieldSettingsActivity.resolveFreezeDurationPreset(1))
    }

    @Test
    fun `shouldShowHighImpactCaution flags fortress and freeze above 120 minutes`() {
        assertTrue(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.APPLY_FORTRESS, 5))
        assertTrue(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.APPLY_FORTRESS, 1))
        assertFalse(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.EXIT_AND_FREEZE, 120))
        assertTrue(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.EXIT_AND_FREEZE, 121))
        assertFalse(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.EXIT_AND_FREEZE, 30))
        assertFalse(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.EXIT_ONLY, 300))
        assertFalse(WordShieldSettingsActivity.shouldShowHighImpactCaution(WordShieldReaction.ERASE_ONLY, 300))
    }
}
