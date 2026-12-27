package com.drmohammed.antiporn.ui.accountability

import android.app.Dialog
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Guards remote draft edits inside [AppControlBottomSheet] against accidental dismissal
 * via Back key, outside scrim tap, swipe-to-hide, or `onCancel`.
 */
internal class AppControlSheetRemoteDismissGuard(
    private val fragment: BottomSheetDialogFragment,
    private val viewModel: RemoteAppManagerViewModel,
    private val targetPackageName: String
) {
    private var discardDialog: AlertDialog? = null
    private var behaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null
    var allowImmediateDismiss: Boolean = false

    fun setupKeyGuard() {
        val currentDialog = fragment.dialog ?: return
        currentDialog.setOnKeyListener { _, keyCode, event ->
            if (!viewModel.uiState.value.isLocalMode &&
                keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                viewModel.hasRemoteSheetDraftChanges(targetPackageName)
            ) {
                showDiscardDialog()
                true
            } else {
                false
            }
        }
    }

    fun attachTouchAndDragGuards() {
        val currentDialog = fragment.dialog ?: return
        currentDialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
            ?.setOnClickListener {
                if (shouldInterceptDismiss()) {
                    showDiscardDialog()
                } else if (fragment.isCancelable) {
                    currentDialog.cancel()
                }
            }
        val behavior = (currentDialog as? BottomSheetDialog)?.behavior ?: return
        behaviorCallback?.let { behavior.removeBottomSheetCallback(it) }
        val callback = object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (shouldInterceptDismiss() && newState == BottomSheetBehavior.STATE_HIDDEN) {
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                    showDiscardDialog()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        }
        behaviorCallback = callback
        behavior.addBottomSheetCallback(callback)
    }

    fun handleCancel(): Boolean {
        if (shouldInterceptDismiss()) {
            showDiscardDialog()
            return true
        }
        return false
    }

    fun destroy(dialog: Dialog?) {
        behaviorCallback?.let { cb ->
            (dialog as? BottomSheetDialog)?.behavior?.removeBottomSheetCallback(cb)
        }
        behaviorCallback = null
        discardDialog?.dismiss()
        discardDialog = null
    }

    private fun shouldInterceptDismiss(): Boolean =
        !viewModel.uiState.value.isLocalMode &&
            !allowImmediateDismiss &&
            viewModel.hasRemoteSheetDraftChanges(targetPackageName)

    private fun showDiscardDialog() {
        val act = fragment.activity ?: return
        if (!fragment.isAdded || act.isFinishing || act.isDestroyed) return
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                viewModel.discardRemoteSheetSession(targetPackageName)
                allowImmediateDismiss = true
                fragment.dismissAllowingStateLoss()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }
}
