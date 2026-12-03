package com.drmohammed.antiporn.ui.settings

import android.app.Dialog
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.AppLanguage
import com.drmohammed.antiporn.core.locale.AppLocaleManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Rotation-safe single-choice dialog for switching the app language.
 * Dynamically renders all entries in [AppLanguage] so adding new languages needs zero UI changes.
 */
class LanguagePickerDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY

        val languages = AppLanguage.entries
        val labels = languages.map { it.getDisplayLabel(ctx) }.toTypedArray()
        val currentLanguage = AppLocaleManager.getSelectedLanguage()
        val checkedIndex = languages.indexOf(currentLanguage).coerceAtLeast(0)

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_language_dialog_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = languages.getOrElse(which) { AppLanguage.SYSTEM }
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(RESULT_LANGUAGE_TAG to selected.languageTag)
                )
                dialog.dismiss()
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .create()
    }

    companion object {
        const val TAG = "tag_language_picker"
        const val DEFAULT_REQUEST_KEY = "req_select_language"
        const val RESULT_LANGUAGE_TAG = "result_language_tag"
        private const val ARG_REQUEST_KEY = "arg_request_key"

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): LanguagePickerDialogFragment {
            return LanguagePickerDialogFragment().apply {
                arguments = bundleOf(ARG_REQUEST_KEY to requestKey)
            }
        }
    }
}
