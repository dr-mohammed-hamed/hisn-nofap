package com.drmohammed.antiporn.ui.common

enum class HisnSheetDismissPolicy {
    /** Read-only or instant-save sheets. Outside tap & swipe dismiss unless busy or swipe disabled. */
    FREE_DISMISS,

    /** Editable draft forms & multi-select pickers. Disables drag when dirty; confirms discard on outside tap / Back. */
    GUARDED_DRAFT,

    /** Active scans, typing challenges, setup wizards. Drag always disabled; stray outside taps ignored; Back confirms if dirty. */
    ACTIVE_FLOW
}

enum class HisnSheetDismissTrigger {
    OUTSIDE_TAP,
    SWIPE_HIDDEN,
    BACK_PRESS,
    SYSTEM_CANCEL
}

enum class HisnSheetDismissAction {
    ALLOW_DISMISS,
    IGNORE,
    SHOW_DISCARD_CONFIRM
}

/**
 * Pure deterministic decision engine for BottomSheet and Editable Dialog dismissal.
 */
object HisnSheetDismissDecisionEngine {

    fun shouldAllowDrag(
        policy: HisnSheetDismissPolicy,
        isDirty: Boolean,
        isBusy: Boolean,
        disableSwipeToDismiss: Boolean
    ): Boolean {
        if (isBusy || disableSwipeToDismiss) return false
        return when (policy) {
            HisnSheetDismissPolicy.FREE_DISMISS -> true
            HisnSheetDismissPolicy.GUARDED_DRAFT -> !isDirty
            HisnSheetDismissPolicy.ACTIVE_FLOW -> false
        }
    }

    fun evaluate(
        policy: HisnSheetDismissPolicy,
        trigger: HisnSheetDismissTrigger,
        isDirty: Boolean,
        isBusy: Boolean,
        allowImmediateDismiss: Boolean
    ): HisnSheetDismissAction {
        if (allowImmediateDismiss) return HisnSheetDismissAction.ALLOW_DISMISS
        if (isBusy) return HisnSheetDismissAction.IGNORE

        return when (policy) {
            HisnSheetDismissPolicy.FREE_DISMISS -> HisnSheetDismissAction.ALLOW_DISMISS

            HisnSheetDismissPolicy.GUARDED_DRAFT -> {
                if (isDirty) HisnSheetDismissAction.SHOW_DISCARD_CONFIRM
                else HisnSheetDismissAction.ALLOW_DISMISS
            }

            HisnSheetDismissPolicy.ACTIVE_FLOW -> when (trigger) {
                HisnSheetDismissTrigger.OUTSIDE_TAP,
                HisnSheetDismissTrigger.SWIPE_HIDDEN -> HisnSheetDismissAction.IGNORE
                HisnSheetDismissTrigger.BACK_PRESS,
                HisnSheetDismissTrigger.SYSTEM_CANCEL -> {
                    if (isDirty) HisnSheetDismissAction.SHOW_DISCARD_CONFIRM
                    else HisnSheetDismissAction.ALLOW_DISMISS
                }
            }
        }
    }
}
