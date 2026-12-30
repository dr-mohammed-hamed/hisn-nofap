package com.drmohammed.antiporn.ui.control.web

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.DialogCreateWebsiteGroupBinding
import com.drmohammed.antiporn.ui.common.HisnEditableDialogGuard
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Simple dialog for creating a named custom website group with one or more domains.
 */
class CreateWebsiteGroupDialogFragment : DialogFragment() {

    private var _binding: DialogCreateWebsiteGroupBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding accessed outside view lifecycle")
    private var isSubmitted = false
    private var editableGuard: HisnEditableDialogGuard? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogCreateWebsiteGroupBinding.inflate(layoutInflater)
        val isAllowed = arguments?.getBoolean(ARG_IS_ALLOWED, false) ?: false

        if (savedInstanceState != null) {
            binding.etGroupName.setText(savedInstanceState.getString(STATE_GROUP_NAME).orEmpty())
            binding.etGroupDomains.setText(savedInstanceState.getString(STATE_GROUP_DOMAINS).orEmpty())
        }

        binding.etGroupName.doAfterTextChanged { binding.tilGroupName.error = null }
        binding.etGroupDomains.doAfterTextChanged { binding.tilGroupDomains.error = null }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_create_group_title)
            .setView(binding.root)
            .setPositiveButton(R.string.dialog_create_group_btn_create, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        editableGuard = HisnEditableDialogGuard(
            context = requireContext(),
            dialog = dialog,
            isDirty = {
                !isSubmitted && (
                    _binding?.etGroupName?.text?.isNotBlank() == true ||
                        _binding?.etGroupDomains?.text?.isNotBlank() == true
                    )
            },
            onConfirmDiscard = { /* no-op */ }
        ).also { it.attach() }

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                submitGroup(isAllowed)
            }
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
                editableGuard?.requestCancel()
            }
        }
        return dialog
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        _binding?.let { b ->
            outState.putString(STATE_GROUP_NAME, b.etGroupName.text?.toString().orEmpty())
            outState.putString(STATE_GROUP_DOMAINS, b.etGroupDomains.text?.toString().orEmpty())
        }
    }

    private fun submitGroup(isAllowed: Boolean) {
        if (isSubmitted) return
        val name = binding.etGroupName.text?.toString()?.trim().orEmpty()
        if (name.isBlank()) {
            binding.tilGroupName.error = getString(R.string.dialog_create_group_error_name)
            return
        }

        val rawDomains = binding.etGroupDomains.text?.toString().orEmpty()
        val tokens = WebsiteRulesListBuilder.tokenizeInput(rawDomains)
        val (valid, invalid) = WebsiteRulesListBuilder.sanitizeTokens(tokens, isAllowed)

        if (valid.isEmpty() || invalid.isNotEmpty()) {
            binding.tilGroupDomains.error = getString(R.string.dialog_create_group_error_domains)
            return
        }

        isSubmitted = true
        editableGuard?.allowImmediateDismiss()
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                RESULT_GROUP_NAME to name,
                RESULT_DOMAINS to ArrayList(valid),
                RESULT_IS_ALLOWED to isAllowed
            )
        )
        if (!isStateSaved) dismiss() else dismissAllowingStateLoss()
    }

    override fun onDestroyView() {
        editableGuard?.detach()
        editableGuard = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "CreateWebsiteGroupDialog"
        const val REQUEST_KEY = "create_website_group_result"
        const val RESULT_GROUP_NAME = "result_group_name"
        const val RESULT_DOMAINS = "result_domains"
        const val RESULT_IS_ALLOWED = "result_is_allowed"
        private const val ARG_IS_ALLOWED = "arg_is_allowed"
        private const val STATE_GROUP_NAME = "state_group_name"
        private const val STATE_GROUP_DOMAINS = "state_group_domains"

        fun newInstance(isAllowed: Boolean): CreateWebsiteGroupDialogFragment {
            return CreateWebsiteGroupDialogFragment().apply {
                arguments = bundleOf(ARG_IS_ALLOWED to isAllowed)
            }
        }
    }
}
