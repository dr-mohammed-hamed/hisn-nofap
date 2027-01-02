package com.drmohammed.antiporn.ui.control.other

import com.drmohammed.antiporn.core.model.DevicePolicyBundle

/**
 * Pure state machine tracking queued local saves and accumulated post-save prompts
 * across chained saves in [OtherSettingsDraftController].
 */
internal class OtherSettingsPendingLocalSaveState {

    internal data class SettledPrompts(
        val showOnboarding: Boolean,
        val showBankingHint: Boolean,
        val showBatteryPrompt: Boolean
    )

    var hasQueuedLocalSave: Boolean = false
        private set
    var pendingNeedsA11yOnboarding: Boolean = false
        private set
    var pendingShowRecentsBankingHint: Boolean = false
        private set
    var pendingBatteryExemptionPrompt: Boolean = false
        private set

    fun onSaveRequestedWhileSaving() {
        hasQueuedLocalSave = true
    }

    fun accumulateFromSaveSuccess(
        needsA11yOnboarding: Boolean,
        showRecentsBankingHint: Boolean,
        batteryExemptionTriggered: Boolean
    ) {
        pendingNeedsA11yOnboarding = pendingNeedsA11yOnboarding || needsA11yOnboarding
        pendingShowRecentsBankingHint = pendingShowRecentsBankingHint || showRecentsBankingHint
        pendingBatteryExemptionPrompt = pendingBatteryExemptionPrompt || batteryExemptionTriggered
    }

    /**
     * Returns `true` when a follow-up queued save should start immediately (and consumes the queue flag).
     */
    fun shouldRunQueuedSave(hasUnsavedChanges: Boolean): Boolean {
        val shouldRun = hasQueuedLocalSave && hasUnsavedChanges
        hasQueuedLocalSave = false
        return shouldRun
    }

    /**
     * Resolves accumulated prompts gated on [finalSavedPolicy] and resets all pending flags.
     */
    fun consumeSettledPrompts(finalSavedPolicy: DevicePolicyBundle): SettledPrompts {
        val settled = SettledPrompts(
            showOnboarding = pendingNeedsA11yOnboarding && finalSavedPolicy.isRecentsLockGuardEnabled,
            showBankingHint = pendingShowRecentsBankingHint && finalSavedPolicy.isRecentsLockGuardEnabled,
            showBatteryPrompt = pendingBatteryExemptionPrompt && finalSavedPolicy.isBackgroundKeepAliveEnabled
        )
        clear()
        return settled
    }

    fun clear() {
        hasQueuedLocalSave = false
        pendingNeedsA11yOnboarding = false
        pendingShowRecentsBankingHint = false
        pendingBatteryExemptionPrompt = false
    }
}
