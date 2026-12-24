package com.drmohammed.antiporn.ui.accountability

import android.app.Dialog
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.lang.ref.WeakReference

internal class NewInstallFreezeDiscardGuard(
    private val hasDraftChanges: () -> Boolean,
    private val isCancelableProvider: () -> Boolean,
    private val onConfirmDiscard: () -> Unit
) {
    private var allowImmediateDismiss = false
    private var discardDialog: AlertDialog? = null
    private var attachedDialog: WeakReference<Dialog>? = null
    private var sheetBehaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null

    fun markImmediateDismissAllowed() {
        allowImmediateDismiss = true
    }

    fun shouldInterceptDismiss(): Boolean = !allowImmediateDismiss && hasDraftChanges()

    fun attachKeyListener(dialog: Dialog?) {
        attachedDialog = dialog?.let { WeakReference(it) }
        dialog?.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                shouldInterceptDismiss()
            ) {
                showDiscardDialog(dialog.context)
                true
            } else {
                false
            }
        }
    }

    fun attachTouchAndDragGuards(dialog: Dialog?) {
        val currentDialog = dialog ?: return
        currentDialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
            ?.setOnClickListener {
                if (shouldInterceptDismiss()) {
                    showDiscardDialog(currentDialog.context)
                } else if (isCancelableProvider()) {
                    currentDialog.cancel()
                }
            }
        val behavior = (currentDialog as? BottomSheetDialog)?.behavior ?: return
        sheetBehaviorCallback?.let { behavior.removeBottomSheetCallback(it) }
        val callback = object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (shouldInterceptDismiss() && newState == BottomSheetBehavior.STATE_HIDDEN) {
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                    showDiscardDialog(currentDialog.context)
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        }
        sheetBehaviorCallback = callback
        behavior.addBottomSheetCallback(callback)
    }

    fun showDiscardDialog(context: android.content.Context?) {
        val ctx = context ?: return
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                allowImmediateDismiss = true
                onConfirmDiscard()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }

    fun release() {
        discardDialog?.dismiss()
        discardDialog = null
        val currentDialog = attachedDialog?.get()
        currentDialog?.setOnKeyListener(null)
        sheetBehaviorCallback?.let { callback ->
            (currentDialog as? BottomSheetDialog)?.behavior?.removeBottomSheetCallback(callback)
        }
        attachedDialog = null
        sheetBehaviorCallback = null
    }
}
