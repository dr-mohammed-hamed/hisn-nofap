package com.drmohammed.antiporn.wordshield

import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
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

    @Test
    fun `shouldShowEngineStatusBanner shows only when local permission is missing`() {
        val activeConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("alpha"))
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = false,
                runtimeStatus = ShieldRuntimeStatus.ACTIVE,
                config = activeConfig,
                wardHasAccessibilityService = null,
                wardCanWriteSecureSettings = null
            )
        )
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = false,
                runtimeStatus = ShieldRuntimeStatus.READY_ON_DEMAND,
                config = activeConfig,
                wardHasAccessibilityService = null,
                wardCanWriteSecureSettings = null
            )
        )
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = false,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = activeConfig,
                wardHasAccessibilityService = null,
                wardCanWriteSecureSettings = null
            )
        )
        assertTrue(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = false,
                runtimeStatus = ShieldRuntimeStatus.SAVED_PENDING_PERMISSION,
                config = activeConfig,
                wardHasAccessibilityService = null,
                wardCanWriteSecureSettings = null
            )
        )
    }

    @Test
    fun `shouldShowEngineStatusBanner shows only when remote is active and lacks a11y and wss`() {
        val activeConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("alpha"))
        val inactiveConfig = WordShieldConfig(isEnabled = false, blockedWords = listOf("alpha"))
        val invalidWordsConfig = WordShieldConfig(isEnabled = true, blockedWords = listOf("---", "a"))

        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = activeConfig,
                wardHasAccessibilityService = true,
                wardCanWriteSecureSettings = false
            )
        )
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = activeConfig,
                wardHasAccessibilityService = false,
                wardCanWriteSecureSettings = true
            )
        )
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = inactiveConfig,
                wardHasAccessibilityService = false,
                wardCanWriteSecureSettings = false
            )
        )
        assertFalse(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = invalidWordsConfig,
                wardHasAccessibilityService = false,
                wardCanWriteSecureSettings = false
            )
        )
        assertTrue(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = activeConfig,
                wardHasAccessibilityService = false,
                wardCanWriteSecureSettings = false
            )
        )
        assertTrue(
            WordShieldSettingsActivity.shouldShowEngineStatusBanner(
                isRemote = true,
                runtimeStatus = ShieldRuntimeStatus.OFF,
                config = activeConfig,
                wardHasAccessibilityService = null,
                wardCanWriteSecureSettings = null
            )
        )
    }

    @Test
    fun `normalizedWordSet uses canonical Arabic equivalence and filters invalid tokens`() {
        val normalized = WordShieldSettingsActivity.normalizedWordSet(
            listOf("إباحة", "اباحه", "إِبَاحَةٌ", "---", "a", "و", "Alpha", "alpha")
        )
        assertEquals(setOf("اباحه", "alpha"), normalized)
    }

    @Test
    fun `applyQuickAdd classifies added duplicate and rejected tokens accurately`() {
        val initial = WordShieldConfig(isEnabled = true, blockedWords = listOf("إباحة", "alpha"))
        val outcome = com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsDataHelper.applyQuickAdd(
            initial,
            "اباحه, جديد, ---, a, Alpha, و, كلمة"
        )
        assertEquals(2, outcome.result.addedCount)
        assertEquals(2, outcome.result.duplicateCount)
        assertEquals(3, outcome.result.rejectedCount)
        assertEquals(listOf("إباحة", "alpha", "جديد", "كلمة"), outcome.updatedConfig.blockedWords)
    }

    @Test
    fun `restoreWord reinserts at bounded index and skips duplicates or invalid tokens`() {
        val current = WordShieldConfig(isEnabled = true, blockedWords = listOf("first", "third"))
        val restored = com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsDataHelper.restoreWord(current, "second", 1)
        assertEquals(listOf("first", "second", "third"), restored.blockedWords)
        assertEquals(
            restored.blockedWords,
            com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsDataHelper.restoreWord(restored, "SECOND", 0).blockedWords
        )
        assertEquals(
            restored.blockedWords,
            com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsDataHelper.restoreWord(restored, "x", 0).blockedWords
        )
    }

    @Test
    fun `WordChipAdapter resolveChangePayload returns PAYLOAD_VISIBILITY only for visibility toggles`() {
        val aHidden = com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.WordRowItem("alpha", false)
        val aShown = com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.WordRowItem("alpha", true)
        val bHidden = com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.WordRowItem("beta", false)

        assertEquals(
            com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.PAYLOAD_VISIBILITY,
            com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.resolveChangePayload(aHidden, aShown)
        )
        assertEquals(
            null,
            com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.resolveChangePayload(aHidden, aHidden)
        )
        assertEquals(
            null,
            com.drmohammed.antiporn.wordshield.ui.WordChipAdapter.resolveChangePayload(aHidden, bHidden)
        )
    }
}
