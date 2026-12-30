package com.drmohammed.antiporn.ui.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Protects center [AlertDialog] forms against accidental outside taps and unsaved Back-key loss.
 * Free of Koin/Room/Firebase dependencies so it is safe to use from `:crash_reporter`.
 */
class HisnEditableDialogGuard(
    private val context: Context,
    private val dialog: AlertDialog,
    private val isDirty: () -> Boolean,
    private val onConfirmDiscard: () -> Unit
) {
    private var allowImmediate: Boolean = false
    private var discardDialog: AlertDialog? = null
    private var backCallback: OnBackPressedCallback? = null

    fun attach() {
        dialog.setCanceledOnTouchOutside(false)
        backCallback?.remove()
        if (dialog is ComponentDialog) {
            val onBack = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!allowImmediate && isDirty()) {
                        showDiscardDialog()
                    } else {
                        allowImmediate = true
                        isEnabled = false
                        dialog.cancel()
                    }
                }
            }
            dialog.onBackPressedDispatcher.addCallback(dialog, onBack)
            backCallback = onBack
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                !event.isCanceled &&
                !allowImmediate &&
                isDirty()
            ) {
                showDiscardDialog()
                true
            } else {
                false
            }
        }
    }

    fun allowImmediateDismiss() {
        allowImmediate = true
    }

    fun requestCancel() {
        if (!allowImmediate && isDirty()) {
            showDiscardDialog()
        } else {
            allowImmediate = true
            onConfirmDiscard()
            dialog.dismiss()
        }
    }

    fun detach() {
        backCallback?.remove()
        backCallback = null
        discardDialog?.dismiss()
        discardDialog = null
        dialog.setOnKeyListener(null)
    }

    private fun showDiscardDialog() {
        val hostActivity = context.findHostActivity()
        if ((hostActivity != null && (hostActivity.isFinishing || hostActivity.isDestroyed)) ||
            !dialog.isShowing
        ) {
            return
        }
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                allowImmediate = true
                onConfirmDiscard()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }

    private tailrec fun Context.findHostActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findHostActivity()
        else -> null
    }
}
