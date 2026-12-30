package com.drmohammed.antiporn.ui.common

import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Centralized dismissal, swipe-drag, outside-tap, and Predictive Back guard for all Hisn
 * [BottomSheetDialogFragment] surfaces.
 *
 * Lifecycle contract:
 * 1. Call [attach] inside `onViewCreated` AFTER `configureLandscapeFriendlySheet(...)`.
 * 2. Call [syncState] whenever draft dirty state or busy state changes.
 * 3. Call [markCompletedAndDismiss] (or [allowImmediateDismiss]) when committing/exiting intentionally.
 * 4. Delegate `override fun onCancel(dialog: DialogInterface)` to [handleOnCancel].
 * 5. Call [detach] inside `onDestroyView`.
 */
class HisnSheetDismissGuard(
    private val fragment: BottomSheetDialogFragment,
    private val policy: HisnSheetDismissPolicy,
    private val isDirty: () -> Boolean = { false },
    private val isBusy: () -> Boolean = { false },
    private val disableSwipeToDismiss: Boolean = false,
    /**
     * Invoked when the user confirms discarding unsaved edits. Implementations that override this
     * MUST dismiss the sheet (the guard sets `allowImmediate = true` before invoking it).
     */
    private val onConfirmDiscard: () -> Unit = {
        if (fragment.isAdded) {
            fragment.dismissAllowingStateLoss()
        }
    }
) {
    private var allowImmediate: Boolean = false
    private var discardDialog: AlertDialog? = null
    private var behaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null
    private var backCallback: OnBackPressedCallback? = null
    private var attachedDialog: BottomSheetDialog? = null

    fun allowImmediateDismiss() {
        allowImmediate = true
        syncState()
    }

    fun markCompletedAndDismiss() {
        allowImmediate = true
        syncState()
        if (fragment.isAdded) {
            if (!fragment.isStateSaved) fragment.dismiss() else fragment.dismissAllowingStateLoss()
        }
    }

    fun attach() {
        val dlg = fragment.dialog as? BottomSheetDialog ?: return
        attachedDialog = dlg

        // Keep framework cancelability enabled so touch_outside & Back reach our interceptors;
        // we control actual dismissal deterministically via listeners + behavior.isDraggable.
        dlg.setCanceledOnTouchOutside(false)

        val wireListeners: (BottomSheetDialog) -> Unit = { currentDialog ->
            currentDialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
                ?.setOnClickListener {
                    handleTrigger(HisnSheetDismissTrigger.OUTSIDE_TAP)
                }

            val behavior = currentDialog.behavior
            behaviorCallback?.let { behavior.removeBottomSheetCallback(it) }
            val cb = object : BottomSheetBehavior.BottomSheetCallback() {
                override fun onStateChanged(bottomSheet: View, newState: Int) {
                    if (newState == BottomSheetBehavior.STATE_HIDDEN) {
                        val action = HisnSheetDismissDecisionEngine.evaluate(
                            policy = policy,
                            trigger = HisnSheetDismissTrigger.SWIPE_HIDDEN,
                            isDirty = isDirty(),
                            isBusy = isBusy(),
                            allowImmediateDismiss = allowImmediate
                        )
                        if (action != HisnSheetDismissAction.ALLOW_DISMISS) {
                            if (fragment.isAdded && !fragment.isStateSaved) {
                                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                            }
                            if (action == HisnSheetDismissAction.SHOW_DISCARD_CONFIRM) {
                                showDiscardDialog()
                            }
                        }
                    }
                }

                override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
            }
            behaviorCallback = cb
            behavior.addBottomSheetCallback(cb)
            syncState()
        }

        // Predictive Back (API 33+) + standard AndroidX Back dispatcher on ComponentDialog
        backCallback?.remove()
        val onBack = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (
                    HisnSheetDismissDecisionEngine.evaluate(
                        policy = policy,
                        trigger = HisnSheetDismissTrigger.BACK_PRESS,
                        isDirty = isDirty(),
                        isBusy = isBusy(),
                        allowImmediateDismiss = allowImmediate
                    )
                ) {
                    HisnSheetDismissAction.ALLOW_DISMISS -> {
                        allowImmediate = true
                        isEnabled = false
                        dlg.cancel()
                    }
                    HisnSheetDismissAction.IGNORE -> Unit
                    HisnSheetDismissAction.SHOW_DISCARD_CONFIRM -> showDiscardDialog()
                }
            }
        }
        (dlg as ComponentDialog).onBackPressedDispatcher.addCallback(
            fragment.viewLifecycleOwner,
            onBack
        )
        backCallback = onBack

        // Legacy KEYCODE_BACK fallback for OEMs / pre-API 33 dialogs
        dlg.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                !event.isCanceled
            ) {
                val action = HisnSheetDismissDecisionEngine.evaluate(
                    policy = policy,
                    trigger = HisnSheetDismissTrigger.BACK_PRESS,
                    isDirty = isDirty(),
                    isBusy = isBusy(),
                    allowImmediateDismiss = allowImmediate
                )
                when (action) {
                    HisnSheetDismissAction.ALLOW_DISMISS -> false
                    HisnSheetDismissAction.IGNORE -> true
                    HisnSheetDismissAction.SHOW_DISCARD_CONFIRM -> {
                        showDiscardDialog()
                        true
                    }
                }
            } else {
                false
            }
        }

        wireListeners(dlg)
        // Re-wire after dialog window attaches touch_outside view
        dlg.window?.decorView?.post {
            if (fragment.isAdded && attachedDialog === dlg) {
                wireListeners(dlg)
            }
        }
    }

    /**
     * Re-evaluates `behavior.isDraggable` and Back callback state. Call whenever dirty or busy changes.
     */
    fun syncState() {
        val dlg = attachedDialog ?: (fragment.dialog as? BottomSheetDialog) ?: return
        val draggable = HisnSheetDismissDecisionEngine.shouldAllowDrag(
            policy = policy,
            isDirty = isDirty(),
            isBusy = isBusy(),
            disableSwipeToDismiss = disableSwipeToDismiss
        )
        dlg.behavior.isDraggable = draggable
        dlg.behavior.isHideable = draggable || allowImmediate
        backCallback?.isEnabled = !allowImmediate
    }

    /**
     * Call from `override fun onCancel(dialog: DialogInterface)`.
     * Returns `true` if dismissal was intercepted (caller should NOT call `super.onCancel(dialog)`).
     */
    fun handleOnCancel(): Boolean {
        val action = HisnSheetDismissDecisionEngine.evaluate(
            policy = policy,
            trigger = HisnSheetDismissTrigger.SYSTEM_CANCEL,
            isDirty = isDirty(),
            isBusy = isBusy(),
            allowImmediateDismiss = allowImmediate
        )
        return when (action) {
            HisnSheetDismissAction.ALLOW_DISMISS -> false
            HisnSheetDismissAction.IGNORE -> true
            HisnSheetDismissAction.SHOW_DISCARD_CONFIRM -> {
                showDiscardDialog()
                true
            }
        }
    }

    /**
     * Call from explicit Close / Cancel buttons inside editable sheets when you want a dirty check.
     */
    fun requestClose() {
        handleTrigger(HisnSheetDismissTrigger.BACK_PRESS)
    }

    fun detach() {
        val dlg = attachedDialog ?: (fragment.dialog as? BottomSheetDialog)
        dlg?.findViewById<View>(com.google.android.material.R.id.touch_outside)
            ?.setOnClickListener(null)
        behaviorCallback?.let { cb -> dlg?.behavior?.removeBottomSheetCallback(cb) }
        behaviorCallback = null
        backCallback?.remove()
        backCallback = null
        dlg?.setOnKeyListener(null)
        discardDialog?.dismiss()
        discardDialog = null
        attachedDialog = null
    }

    private fun handleTrigger(trigger: HisnSheetDismissTrigger) {
        when (
            HisnSheetDismissDecisionEngine.evaluate(
                policy = policy,
                trigger = trigger,
                isDirty = isDirty(),
                isBusy = isBusy(),
                allowImmediateDismiss = allowImmediate
            )
        ) {
            HisnSheetDismissAction.ALLOW_DISMISS -> {
                allowImmediate = true
                syncState()
                val dlg = attachedDialog
                if (dlg != null) {
                    dlg.cancel()
                } else if (fragment.isAdded) {
                    fragment.dismissAllowingStateLoss()
                }
            }
            HisnSheetDismissAction.IGNORE -> Unit
            HisnSheetDismissAction.SHOW_DISCARD_CONFIRM -> showDiscardDialog()
        }
    }

    private fun showDiscardDialog() {
        val act = fragment.activity ?: return
        if (!fragment.isAdded || act.isFinishing || act.isDestroyed) return
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                allowImmediate = true
                syncState()
                onConfirmDiscard()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }
}
