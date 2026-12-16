package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.res.Resources
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivitySelfControlLockSettingsBinding
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import java.util.Locale
import java.util.concurrent.TimeUnit

internal object SelfControlLockSettingsRenderer {

    fun render(
        binding: ActivitySelfControlLockSettingsBinding,
        resources: Resources,
        state: LockSettingsUiState,
        chipIdsByHours: Map<Int, Int>
    ) {
        val getString: (Int) -> String = { res -> resources.getString(res) }
        val activeCount = state.activeLocks.size
        binding.tvSummaryTitle.text = if (activeCount == 0) {
            getString(R.string.lock_summary_none)
        } else {
            val modeStr = getString(
                if (state.combinationMode == LockCombinationMode.ALL_REQUIRED) {
                    R.string.lock_combination_and
                } else {
                    R.string.lock_combination_or
                }
            )
            resources.getString(R.string.lock_summary_active_count, activeCount, modeStr)
        }

        binding.cardCombinationMode.isVisible = activeCount >= 2
        val targetBtn = if (state.combinationMode == LockCombinationMode.ANY_ONE) {
            R.id.btnModeOr
        } else {
            R.id.btnModeAnd
        }
        if (binding.toggleCombinationMode.checkedButtonId != targetBtn) {
            binding.toggleCombinationMode.check(targetBtn)
        }
        binding.tvCombinationDesc.setText(
            if (state.combinationMode == LockCombinationMode.ANY_ONE) {
                R.string.lock_combination_or_desc
            } else {
                R.string.lock_combination_and_desc
            }
        )
        binding.cardOrTimeLockWarning.isVisible =
            state.combinationMode == LockCombinationMode.ANY_ONE &&
                SelfControlLockType.TIME_LOCK_VAULT in state.activeLocks

        binding.switchWillpower.isChecked = SelfControlLockType.WILLPOWER_WINDOW in state.activeLocks
        val startStr = formatMinutes(state.willpowerConfig.startMinuteOfDay)
        val endStr = formatMinutes(state.willpowerConfig.endMinuteOfDay)
        val daysCount = state.willpowerConfig.allowedDays.size
        val daysLabel = resources.getQuantityString(R.plurals.lock_willpower_days_fmt, daysCount, daysCount)
        binding.tvWillpowerSummary.text = "$daysLabel • $startStr – $endStr"

        binding.switchTimeLock.isChecked = SelfControlLockType.TIME_LOCK_VAULT in state.activeLocks
        binding.switchTimeLock.isEnabled = !state.timeLockActive
        binding.btnConfigureTimeLock.setText(
            if (state.timeLockActive) R.string.lock_timelock_extend_action else R.string.lock_timelock_set_action
        )
        binding.tvTimeLockSummary.text = if (state.timeLockActive) {
            val hours = TimeUnit.MILLISECONDS.toHours(state.timeLockRemainingMs)
            val rawMins = TimeUnit.MILLISECONDS.toMinutes(state.timeLockRemainingMs) % 60
            val mins = if (hours == 0L && state.timeLockRemainingMs > 0L) rawMins.coerceAtLeast(1L) else rawMins
            resources.getString(R.string.lock_timelock_active_remaining, hours, mins)
        } else {
            getString(R.string.lock_timelock_desc)
        }

        binding.switchParagraph.isChecked = SelfControlLockType.MOTIVATIONAL_PARAGRAPH in state.activeLocks

        binding.switchSecretCode.isChecked = SelfControlLockType.RANDOM_SECRET_CODE in state.activeLocks
        binding.tvSecretCodeSummary.setText(
            when {
                state.isLegacyPin -> R.string.lock_secret_legacy_pin_active
                state.hasSecretCode -> R.string.lock_secret_configured
                else -> R.string.lock_secret_not_configured
            }
        )

        binding.switchQrLock.isChecked = SelfControlLockType.QR_CODE in state.activeLocks

        binding.switchNfcLock.isChecked = SelfControlLockType.NFC_TAG in state.activeLocks
        binding.tvNfcSummary.text = if (state.hasNfcTag) {
            resources.getString(R.string.lock_nfc_configured, state.nfcTagLabel.orEmpty())
        } else {
            getString(R.string.lock_nfc_not_configured)
        }

        binding.switchCharger.isChecked = SelfControlLockType.CHARGER in state.activeLocks
        binding.tvChargerSummary.setText(
            if (state.isChargingNow) R.string.lock_charger_plugged else R.string.lock_charger_unplugged
        )

        binding.tvEmergencyDelayCurrent.text = resources.getString(
            R.string.lock_emergency_delay_current,
            formatHoursLabel(resources, state.emergencyDelayHours)
        )
        val matchingChipId = chipIdsByHours[state.emergencyDelayHours]
        if (matchingChipId != null) {
            binding.chipGroupEmergencyPresets.check(matchingChipId)
        } else {
            binding.chipGroupEmergencyPresets.clearCheck()
        }
    }

    fun formatHoursLabel(resources: Resources, hours: Int): String = when {
        hours % 24 == 0 && hours >= 24 -> resources.getString(R.string.lock_preset_days_fmt, hours / 24)
        else -> resources.getString(R.string.lock_preset_hours_fmt, hours)
    }

    private fun formatMinutes(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)
}
