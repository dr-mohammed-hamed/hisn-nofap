package com.drmohammed.antiporn.ui.settings

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R

internal enum class BankingHintTone {
    CAUTION,
    SUCCESS,
    SECONDARY
}

internal data class BankingBannerStatus(
    val devOptsEnabled: Boolean,
    val isA11yActiveOrEnabled: Boolean,
    val canWriteSecure: Boolean,
    val isSilentEligible: Boolean,
    val isVisionAiRunning: Boolean,
    val isWordShieldAllAppsActive: Boolean,
    val isRecentsLockGuardEnabled: Boolean = false
)

internal data class BankingHintPresentation(
    @StringRes val messageRes: Int,
    val tone: BankingHintTone,
    val showUpgradeSilentButton: Boolean
)

/**
 * Pure presentation resolver for the dynamic banking compatibility banner inside
 * [BankingAppsBottomSheet].
 */
internal object BankingModeHintResolver {

    fun shouldSuppressModeHint(status: BankingBannerStatus): Boolean =
        status.devOptsEnabled && !status.isVisionAiRunning && !status.isA11yActiveOrEnabled

    fun resolve(status: BankingBannerStatus): BankingHintPresentation {
        val showUpgradeBtn = !status.isVisionAiRunning && !status.canWriteSecure && status.isSilentEligible
        val (messageRes, tone) = when {
            status.isVisionAiRunning ->
                R.string.banking_mode_hint_vision_ai_active to BankingHintTone.CAUTION

            status.isRecentsLockGuardEnabled && status.isWordShieldAllAppsActive && status.isA11yActiveOrEnabled -> {
                val msg = if (status.canWriteSecure) {
                    R.string.banking_mode_hint_recents_and_all_apps
                } else {
                    R.string.banking_mode_hint_recents_and_all_apps_qr
                }
                msg to BankingHintTone.CAUTION
            }

            status.isRecentsLockGuardEnabled && status.isA11yActiveOrEnabled -> {
                val msg = if (status.canWriteSecure) {
                    R.string.banking_mode_hint_recents_lock_guard
                } else {
                    R.string.banking_mode_hint_recents_lock_guard_qr
                }
                msg to BankingHintTone.CAUTION
            }

            status.isWordShieldAllAppsActive && status.isA11yActiveOrEnabled -> {
                val msg = if (status.canWriteSecure) {
                    R.string.banking_mode_hint_word_shield_all_apps
                } else {
                    R.string.banking_mode_hint_word_shield_all_apps_qr
                }
                msg to BankingHintTone.CAUTION
            }

            !status.isA11yActiveOrEnabled ->
                R.string.banking_mode_hint_a11y_off to BankingHintTone.SUCCESS

            status.canWriteSecure ->
                R.string.banking_mode_hint_a11y_on_adb to BankingHintTone.SECONDARY

            else ->
                R.string.banking_mode_hint_a11y_on_qr to BankingHintTone.CAUTION
        }
        return BankingHintPresentation(
            messageRes = messageRes,
            tone = tone,
            showUpgradeSilentButton = showUpgradeBtn
        )
    }
}
