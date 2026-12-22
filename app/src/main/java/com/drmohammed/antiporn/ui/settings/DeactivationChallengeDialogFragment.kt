package com.drmohammed.antiporn.ui.settings

import android.app.Dialog
import android.os.Bundle
import android.text.TextWatcher
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.DialogDeactivationChallengeBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

/**
 * Rotation-safe Material 3 confirmation challenge requiring the user to type
 * a short phrase before starting the Device Owner deactivation safety delay.
 */
class DeactivationChallengeDialogFragment : DialogFragment() {

    private var _binding: DialogDeactivationChallengeBinding? = null
    private var phraseWatcher: TextWatcher? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val binding = DialogDeactivationChallengeBinding.inflate(layoutInflater)
        _binding = binding

        val args = arguments
        val requestKey = args?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val delayHours = args?.getInt(ARG_DELAY_HOURS, DEFAULT_DELAY_HOURS) ?: DEFAULT_DELAY_HOURS
        val isSupervised = args?.getBoolean(ARG_IS_SUPERVISED, false) ?: false

        val delayLabel = formatDelayHours(delayHours)
        val requiredPhrase = getString(R.string.dialog_deactivation_challenge_phrase)

        binding.tvChallengeDescription.text =
            getString(R.string.dialog_deactivation_challenge_message, delayLabel)
        binding.tvGuardianHint.visibility = if (isSupervised) View.GONE else View.VISIBLE
        binding.tvRequiredPhrase.text = requiredPhrase

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_deactivation_title)
            .setView(binding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.btn_start_deactivation_delay) { _, _ ->
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(RESULT_CONFIRMED to true)
                )
            }
            .create()

        dialog.setOnShowListener {
            val positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val initialText = binding.etChallengeInput.text?.toString().orEmpty()
            positiveButton?.isEnabled = matchesRequiredPhrase(initialText, requiredPhrase)
            phraseWatcher = binding.etChallengeInput.doAfterTextChanged { editable ->
                val typed = editable?.toString().orEmpty()
                positiveButton?.isEnabled = matchesRequiredPhrase(typed, requiredPhrase)
            }
        }

        return dialog
    }

    private fun formatDelayHours(delayHours: Int): String = when {
        delayHours >= 14 * 24 -> getString(R.string.deactivation_delay_14d)
        delayHours >= 7 * 24 -> getString(R.string.deactivation_delay_7d)
        else -> getString(R.string.deactivation_delay_48h)
    }

    override fun onDestroyView() {
        phraseWatcher?.let { watcher ->
            _binding?.etChallengeInput?.removeTextChangedListener(watcher)
        }
        phraseWatcher = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val DEFAULT_REQUEST_KEY = "req_deactivation_challenge"
        const val RESULT_CONFIRMED = "result_confirmed"

        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val ARG_DELAY_HOURS = "arg_delay_hours"
        private const val ARG_IS_SUPERVISED = "arg_is_supervised"
        private const val DEFAULT_DELAY_HOURS = 48

        fun newInstance(
            requestKey: String = DEFAULT_REQUEST_KEY,
            delayHours: Int = DEFAULT_DELAY_HOURS,
            isSupervised: Boolean = false
        ): DeactivationChallengeDialogFragment = DeactivationChallengeDialogFragment().apply {
            arguments = bundleOf(
                ARG_REQUEST_KEY to requestKey,
                ARG_DELAY_HOURS to delayHours,
                ARG_IS_SUPERVISED to isSupervised
            )
        }

        @VisibleForTesting
        internal fun normalizePhrase(input: String): String =
            input.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

        @VisibleForTesting
        internal fun matchesRequiredPhrase(typed: String, required: String): Boolean =
            normalizePhrase(typed) == normalizePhrase(required)
    }
}
