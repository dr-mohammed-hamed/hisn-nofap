package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class GateChooseLockDialogFragment : DialogFragment() {

    private var selected = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val labels = arguments?.getStringArray(EXTRA_LABELS).orEmpty()
        val footer = arguments?.getString(EXTRA_FOOTER)

        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.gate_choose_lock_title)
            .setItems(labels) { _, which ->
                if (!selected && isAdded) {
                    selected = true
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_SELECTED_INDEX to which)
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled(requestKey)
            }

        if (!footer.isNullOrBlank()) {
            builder.setMessage(footer)
        }
        return builder.create()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        emitCancelled(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY)
    }

    private fun emitCancelled(requestKey: String) {
        if (!selected && isAdded) {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_KEY_CANCELLED to true)
            )
        }
    }

    companion object {
        const val TAG = "GateChooseLockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_LABELS = "labels"
        const val EXTRA_FOOTER = "footer"
        const val DEFAULT_REQUEST_KEY = "gate_choose_lock_result"
        const val RESULT_KEY_SELECTED_INDEX = "selected_index"
        const val RESULT_KEY_CANCELLED = "cancelled"

        fun newInstance(
            requestKey: String,
            labels: Array<String>,
            footer: String?
        ): GateChooseLockDialogFragment = GateChooseLockDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_REQUEST_KEY to requestKey,
                EXTRA_LABELS to labels,
                EXTRA_FOOTER to footer
            )
        }
    }
}

class GateBlockedConditionsDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val message = arguments?.getString(EXTRA_MESSAGE).orEmpty()
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.gate_blocked_conditions_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
    }

    companion object {
        const val TAG = "GateBlockedConditionsDialog"
        private const val EXTRA_MESSAGE = "message"

        fun newInstance(message: String): GateBlockedConditionsDialogFragment =
            GateBlockedConditionsDialogFragment().apply {
                arguments = bundleOf(EXTRA_MESSAGE to message)
            }
    }
}
