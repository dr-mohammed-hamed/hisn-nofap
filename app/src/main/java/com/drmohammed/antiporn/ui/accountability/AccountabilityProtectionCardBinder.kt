package com.drmohammed.antiporn.ui.accountability

import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.databinding.FragmentAccountabilityBinding
import java.util.Locale

internal object AccountabilityProtectionCardBinder {

    private const val PLACEHOLDER_CODE = "------"

    fun applySmartSectionOrdering(binding: FragmentAccountabilityBinding, state: AccountabilityUiState) {
        val wardsFirst = state.wards.isNotEmpty() && !state.isSupervised && !state.isTemporaryPairingActive
        val host = binding.layoutHubSectionsHost
        val desiredFirst = if (wardsFirst) binding.sectionWardsContainer else binding.sectionGuardiansContainer
        if (host.getChildAt(0) !== desiredFirst) {
            host.removeView(desiredFirst)
            host.addView(desiredFirst, 0)
        }
    }

    fun bind(binding: FragmentAccountabilityBinding, state: AccountabilityUiState) {
        val context = binding.root.context
        val enabled = !state.isGeneratingPairingCode
        binding.btnGeneratePairingCodeForMe.isEnabled = enabled
        binding.btnGeneratePairingCodeForMe.text = context.getString(
            if (state.isGeneratingPairingCode) R.string.btn_generating_pairing_code else R.string.btn_generate_short
        )
        binding.btnEnableSupervisionWard.isEnabled = enabled
        binding.btnEnableSupervisionWard.text = context.getString(
            if (state.isGeneratingPairingCode) R.string.btn_generating_pairing_code
            else R.string.btn_enable_supervision_ward
        )

        val isCodeLocked = state.isPairingCodeLocked || state.myPairingCode == AccountabilityRepository.CODE_LOCKED
        val showCompact =
            state.wards.isNotEmpty() &&
                !state.isSupervised &&
                !state.isTemporaryPairingActive &&
                !isCodeLocked
        if (showCompact) {
            val hasGuardians = state.guardians.isNotEmpty()
            binding.cardCompactMyProtection.isVisible = true
            binding.tvSectionGuardians.isVisible = hasGuardians
            binding.layoutGuardiansList.isVisible = hasGuardians
            binding.cardOfflineLocalMode.isVisible = false
            binding.cardMyPairingCode.isVisible = false
            return
        }

        binding.cardCompactMyProtection.isVisible = false
        binding.tvSectionGuardians.isVisible = true
        binding.layoutGuardiansList.isVisible = true

        when {
            state.isSupervised || isCodeLocked -> {
                binding.cardOfflineLocalMode.isVisible = false
                binding.cardMyPairingCode.isVisible = false
            }
            !state.isCloudSyncEnabled && !state.isTemporaryPairingActive -> {
                binding.cardOfflineLocalMode.isVisible = true
                binding.cardMyPairingCode.isVisible = false
            }
            else -> {
                binding.cardOfflineLocalMode.isVisible = false
                binding.cardMyPairingCode.isVisible = true
                binding.tvMyPairingCode.text = state.myPairingCode.ifEmpty { PLACEHOLDER_CODE }
                val hasValidCode = state.myPairingCode.isNotBlank() && state.myPairingCode != PLACEHOLDER_CODE
                binding.btnCopyCode.isVisible = hasValidCode
                binding.btnShareCode.isVisible = hasValidCode
                val showTimer = state.isTemporaryPairingActive && state.pairingRemainingMs > 0L
                binding.tvPairingCountdown.isVisible = showTimer
                binding.btnCancelPairingSession.isVisible = showTimer
                if (showTimer) {
                    val mins = (state.pairingRemainingMs / 1000L) / 60L
                    val secs = (state.pairingRemainingMs / 1000L) % 60L
                    binding.tvPairingCountdown.text = context.getString(
                        R.string.label_pairing_countdown,
                        String.format(Locale.US, "%02d:%02d", mins, secs)
                    )
                }
            }
        }
    }
}
