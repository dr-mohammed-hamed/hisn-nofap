package com.drmohammed.antiporn.banking

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.settings.BankingBannerStatus
import com.drmohammed.antiporn.ui.settings.BankingHintTone
import com.drmohammed.antiporn.ui.settings.BankingModeHintResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingModeHintResolverTest {

    private fun status(
        devOptsEnabled: Boolean = false,
        isA11yActiveOrEnabled: Boolean = true,
        canWriteSecure: Boolean = false,
        isSilentEligible: Boolean = true,
        isVisionAiRunning: Boolean = false,
        isWordShieldAllAppsActive: Boolean = false,
        isRecentsLockGuardEnabled: Boolean = false
    ) = BankingBannerStatus(
        devOptsEnabled = devOptsEnabled,
        isA11yActiveOrEnabled = isA11yActiveOrEnabled,
        canWriteSecure = canWriteSecure,
        isSilentEligible = isSilentEligible,
        isVisionAiRunning = isVisionAiRunning,
        isWordShieldAllAppsActive = isWordShieldAllAppsActive,
        isRecentsLockGuardEnabled = isRecentsLockGuardEnabled
    )

    @Test
    fun `shouldSuppressModeHint suppresses only when dev opts on and neither vision ai nor a11y active`() {
        assertTrue(
            BankingModeHintResolver.shouldSuppressModeHint(
                status(devOptsEnabled = true, isVisionAiRunning = false, isA11yActiveOrEnabled = false)
            )
        )
        assertFalse(
            BankingModeHintResolver.shouldSuppressModeHint(
                status(devOptsEnabled = false, isVisionAiRunning = false, isA11yActiveOrEnabled = false)
            )
        )
        assertFalse(
            BankingModeHintResolver.shouldSuppressModeHint(
                status(devOptsEnabled = true, isVisionAiRunning = true, isA11yActiveOrEnabled = false)
            )
        )
        assertFalse(
            BankingModeHintResolver.shouldSuppressModeHint(
                status(devOptsEnabled = true, isVisionAiRunning = false, isA11yActiveOrEnabled = true)
            )
        )
    }

    @Test
    fun `precedence 1 - vision ai running overrides recents and all apps and hides upgrade button`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isVisionAiRunning = true,
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = true,
                canWriteSecure = false,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_vision_ai_active, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 2 - recents lock guard and all apps active with adb permission`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = true,
                canWriteSecure = true,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_recents_and_all_apps, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 2 - recents lock guard and all apps active in qr mode`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = true,
                canWriteSecure = false,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_recents_and_all_apps_qr, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertTrue(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 3 - recents lock guard only with adb permission`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = false,
                isA11yActiveOrEnabled = true,
                canWriteSecure = true,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_recents_lock_guard, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 3 - recents lock guard only in qr mode`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = false,
                isA11yActiveOrEnabled = true,
                canWriteSecure = false,
                isSilentEligible = false
            )
        )
        assertEquals(R.string.banking_mode_hint_recents_lock_guard_qr, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 4 - word shield all apps only with adb permission`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = false,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = true,
                canWriteSecure = true
            )
        )
        assertEquals(R.string.banking_mode_hint_word_shield_all_apps, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 4 - word shield all apps only in qr mode`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = false,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = true,
                canWriteSecure = false,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_word_shield_all_apps_qr, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertTrue(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 5 - a11y off shows success even when recents and all apps flags are enabled`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isRecentsLockGuardEnabled = true,
                isWordShieldAllAppsActive = true,
                isA11yActiveOrEnabled = false,
                canWriteSecure = false,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_a11y_off, result.messageRes)
        assertEquals(BankingHintTone.SUCCESS, result.tone)
        assertTrue(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 6 - a11y on with adb permission shows secondary`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isA11yActiveOrEnabled = true,
                canWriteSecure = true,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_a11y_on_adb, result.messageRes)
        assertEquals(BankingHintTone.SECONDARY, result.tone)
        assertFalse(result.showUpgradeSilentButton)
    }

    @Test
    fun `precedence 7 - a11y on without adb permission shows caution qr`() {
        val result = BankingModeHintResolver.resolve(
            status(
                isA11yActiveOrEnabled = true,
                canWriteSecure = false,
                isSilentEligible = true
            )
        )
        assertEquals(R.string.banking_mode_hint_a11y_on_qr, result.messageRes)
        assertEquals(BankingHintTone.CAUTION, result.tone)
        assertTrue(result.showUpgradeSilentButton)
    }
}
