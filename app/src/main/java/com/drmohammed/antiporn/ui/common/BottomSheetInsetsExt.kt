package com.drmohammed.antiporn.ui.common

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * Configures a [BottomSheetDialogFragment] to expand immediately in landscape/compact windows,
 * skip the half-collapsed state, and optionally resize when the software keyboard (IME) opens.
 */
fun BottomSheetDialogFragment.configureLandscapeFriendlySheet(enableImeResize: Boolean = true) {
    val bottomSheetDialog = dialog as? BottomSheetDialog ?: return
    if (enableImeResize) {
        @Suppress("DEPRECATION")
        bottomSheetDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    bottomSheetDialog.behavior.apply {
        state = BottomSheetBehavior.STATE_EXPANDED
        skipCollapsed = true
    }
    bottomSheetDialog.setOnShowListener { shownDialog ->
        (shownDialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }
}

/**
 * Applies navigation bar and display cutout insets to [rootView] while preserving its initial XML
 * padding values.
 *
 * When [includeIme] is true, the host [BottomSheetDialog] window is already resized above the
 * software keyboard via [WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE]. Therefore, we must
 * NOT add [WindowInsetsCompat.Type.ime] to [rootView]'s bottom padding (which would double-count
 * the keyboard height on API 30+), and we zero out the navigation bar bottom inset while the IME
 * is visible since the window already sits above both the navigation bar and the keyboard.
 */
fun applyBottomSheetInsets(
    rootView: View,
    includeIme: Boolean = false,
    onImeVisibilityChanged: ((Boolean) -> Unit)? = null
) {
    if (rootView is ViewGroup) {
        rootView.clipToPadding = false
    }
    val baseLeft = rootView.paddingLeft
    val baseTop = rootView.paddingTop
    val baseRight = rootView.paddingRight
    val baseBottom = rootView.paddingBottom

    val barMask = WindowInsetsCompat.Type.navigationBars() or
        WindowInsetsCompat.Type.displayCutout()

    ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
        val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
        onImeVisibilityChanged?.invoke(imeVisible)

        val bars = windowInsets.getInsets(barMask)
        val bottomInset = if (includeIme && imeVisible) 0 else bars.bottom

        view.setPadding(
            baseLeft + bars.left,
            baseTop,
            baseRight + bars.right,
            baseBottom + bottomInset
        )
        windowInsets
    }
    ViewCompat.requestApplyInsets(rootView)
}
