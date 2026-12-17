package com.drmohammed.antiporn.ui.settings

import android.app.Dialog
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.theme.AppThemeManager
import com.drmohammed.antiporn.core.theme.AppThemeMode
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Rotation-safe single-choice dialog for switching the application theme mode.
 */
class ThemePickerDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY

        val modes = AppThemeMode.entries
        val labels = modes.map { it.getDisplayLabel(ctx) }.toTypedArray()
        val currentMode = AppThemeManager.getSelectedTheme(ctx)
        val checkedIndex = modes.indexOf(currentMode).coerceAtLeast(0)

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_theme_dialog_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = modes.getOrElse(which) { AppThemeMode.SYSTEM }
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(RESULT_THEME_KEY to selected.storageKey)
                )
                dialog.dismiss()
            }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .create()
    }

    companion object {
        const val TAG = "tag_theme_picker"
        const val DEFAULT_REQUEST_KEY = "req_select_theme"
        const val RESULT_THEME_KEY = "result_theme_key"
        private const val ARG_REQUEST_KEY = "arg_request_key"

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): ThemePickerDialogFragment {
            return ThemePickerDialogFragment().apply {
                arguments = bundleOf(ARG_REQUEST_KEY to requestKey)
            }
        }
    }
}
