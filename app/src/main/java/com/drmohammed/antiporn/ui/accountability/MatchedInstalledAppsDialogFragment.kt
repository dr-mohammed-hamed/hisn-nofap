package com.drmohammed.antiporn.ui.accountability

import android.app.Dialog
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.MatchedInstalledApp
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class MatchedInstalledAppsDialogFragment : DialogFragment() {

    private var checkedStates: BooleanArray = BooleanArray(0)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val packageNames = arguments?.getStringArrayList(ARG_PACKAGE_NAMES).orEmpty()
        val appNames = arguments?.getStringArrayList(ARG_APP_NAMES).orEmpty()
        val count = minOf(packageNames.size, appNames.size)
        val labels = Array(count) { i -> appNames[i] }

        checkedStates = savedInstanceState?.getBooleanArray(STATE_CHECKED)
            ?.takeIf { it.size == count }
            ?: BooleanArray(count) { true }

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_freeze_matched_installed_title)
            .setMultiChoiceItems(labels, checkedStates) { _, which, isChecked ->
                if (which in checkedStates.indices) {
                    checkedStates[which] = isChecked
                }
            }
            .setPositiveButton(R.string.btn_freeze_selected_now) { _, _ ->
                val selected = ArrayList<String>()
                for (i in 0 until count) {
                    if (checkedStates[i]) selected += packageNames[i]
                }
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putStringArrayList(RESULT_SELECTED_PACKAGES, selected) }
                )
            }
            .setNegativeButton(R.string.btn_skip_new_installs_only, null)
            .create()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBooleanArray(STATE_CHECKED, checkedStates)
    }

    companion object {
        const val TAG = "MatchedInstalledAppsDialogFragment"
        const val REQUEST_KEY = "req_freeze_matched_installed_apps"
        const val RESULT_SELECTED_PACKAGES = "result_selected_packages"
        private const val ARG_PACKAGE_NAMES = "arg_package_names"
        private const val ARG_APP_NAMES = "arg_app_names"
        private const val STATE_CHECKED = "state_checked"

        fun newInstance(matches: List<MatchedInstalledApp>): MatchedInstalledAppsDialogFragment =
            MatchedInstalledAppsDialogFragment().apply {
                arguments = Bundle().apply {
                    putStringArrayList(ARG_PACKAGE_NAMES, ArrayList(matches.map { it.packageName }))
                    putStringArrayList(ARG_APP_NAMES, ArrayList(matches.map { it.appName }))
                }
            }
    }
}
