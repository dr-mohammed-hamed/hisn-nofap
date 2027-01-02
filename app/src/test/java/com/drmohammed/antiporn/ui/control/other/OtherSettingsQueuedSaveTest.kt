package com.drmohammed.antiporn.ui.control.other

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherSettingsQueuedSaveTest {

    @Test
    fun queuedSave_preservesAccumulatedPromptsAcrossChainedSavesWhenFinalPolicyKeepsFeaturesOn() {
        val state = OtherSettingsPendingLocalSaveState()
        val finalPolicyOn = DevicePolicyBundle.defaultPolicy().copy(
            isRecentsLockGuardEnabled = true,
            isBackgroundKeepAliveEnabled = true
        )

        // Toggle ON -> save #1 starts; while in flight, user toggles another setting -> queued unconditionally.
        state.onSaveRequestedWhileSaving()
        assertTrue(state.hasQueuedLocalSave)

        // Save #1 finishes with prompts needed.
        state.accumulateFromSaveSuccess(
            needsA11yOnboarding = true,
            showRecentsBankingHint = true,
            batteryExemptionTriggered = true
        )
        // Queued save #2 starts (consumes hasQueuedLocalSave, preserves pending prompt flags).
        assertTrue(state.shouldRunQueuedSave(hasUnsavedChanges = true))
        assertFalse(state.hasQueuedLocalSave)
        assertTrue(state.pendingNeedsA11yOnboarding)
        assertTrue(state.pendingShowRecentsBankingHint)
        assertTrue(state.pendingBatteryExemptionPrompt)

        // Save #2 finishes with no new prompt flags and no more queued changes -> all 3 prompts emitted once.
        state.accumulateFromSaveSuccess(
            needsA11yOnboarding = false,
            showRecentsBankingHint = false,
            batteryExemptionTriggered = false
        )
        assertFalse(state.shouldRunQueuedSave(hasUnsavedChanges = false))
        val settled = state.consumeSettledPrompts(finalPolicyOn)
        assertTrue(settled.showOnboarding)
        assertTrue(settled.showBankingHint)
        assertTrue(settled.showBatteryPrompt)

        // All flags cleared after consume.
        assertFalse(state.pendingNeedsA11yOnboarding)
        assertFalse(state.pendingShowRecentsBankingHint)
        assertFalse(state.pendingBatteryExemptionPrompt)
    }

    @Test
    fun queuedSave_suppressesPromptsWhenFollowUpSaveTurnsFeaturesBackOff() {
        val state = OtherSettingsPendingLocalSaveState()
        val finalPolicyOff = DevicePolicyBundle.defaultPolicy().copy(
            isRecentsLockGuardEnabled = false,
            isBackgroundKeepAliveEnabled = false
        )

        state.onSaveRequestedWhileSaving()
        state.accumulateFromSaveSuccess(
            needsA11yOnboarding = true,
            showRecentsBankingHint = true,
            batteryExemptionTriggered = true
        )
        assertTrue(state.shouldRunQueuedSave(hasUnsavedChanges = true))

        val settled = state.consumeSettledPrompts(finalPolicyOff)
        assertFalse(settled.showOnboarding)
        assertFalse(settled.showBankingHint)
        assertFalse(settled.showBatteryPrompt)
    }

    @Test
    fun clear_resetsAllPendingAndQueuedFlagsOnFailure() {
        val state = OtherSettingsPendingLocalSaveState()
        state.onSaveRequestedWhileSaving()
        state.accumulateFromSaveSuccess(
            needsA11yOnboarding = true,
            showRecentsBankingHint = true,
            batteryExemptionTriggered = true
        )

        state.clear()

        assertFalse(state.hasQueuedLocalSave)
        assertFalse(state.pendingNeedsA11yOnboarding)
        assertFalse(state.pendingShowRecentsBankingHint)
        assertFalse(state.pendingBatteryExemptionPrompt)
    }
}
