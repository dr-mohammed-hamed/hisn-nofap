package com.drmohammed.antiporn.ui.common

import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * Returns true when the viewport is too short (landscape, small phone, Display Zoom, or large font)
 * to keep bottom action buttons pinned while the software keyboard (IME) is open.
 */
fun BottomSheetDialogFragment.isCompactViewportForIme(): Boolean {
    val config = resources.configuration
    return config.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        config.screenHeightDp < 640 ||
        config.fontScale >= 1.3f
}

/**
 * Configures a [BottomSheetDialogFragment] to expand immediately in landscape/compact windows,
 * skip the half-collapsed state, respect status-bar clearance, and resize for the IME.
 */
fun BottomSheetDialogFragment.configureLandscapeFriendlySheet(enableImeResize: Boolean = true) {
    val bottomSheetDialog = dialog as? BottomSheetDialog ?: return
    if (enableImeResize && Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        @Suppress("DEPRECATION")
        bottomSheetDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    val applyExpanded: (BottomSheetDialog) -> Unit = { dlg ->
        dlg.behavior.apply {
            isFitToContents = true
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
        dlg.window?.decorView?.let { decor ->
            val statusTop = ViewCompat.getRootWindowInsets(decor)
                ?.getInsets(WindowInsetsCompat.Type.statusBars())
                ?.top ?: 0
            if (statusTop > 0) {
                dlg.behavior.expandedOffset = statusTop
            }
        }
    }
    applyExpanded(bottomSheetDialog)
    bottomSheetDialog.setOnShowListener { shownDialog ->
        (shownDialog as? BottomSheetDialog)?.let(applyExpanded)
    }
}

/**
 * Applies navigation bar, display cutout, and (on API 35+ Edge-to-Edge) IME insets to [rootView]
 * while preserving its initial XML padding values.
 *
 * Pre-API 35, when [includeIme] is true, the host [BottomSheetDialog] window is resized above the
 * software keyboard via `SOFT_INPUT_ADJUST_RESIZE`, so bottom bar padding is zeroed while the IME
 * is visible to avoid double-counting. On API 35+ Edge-to-Edge, `SOFT_INPUT_ADJUST_RESIZE` does
 * not resize the window, so `maxOf(bars.bottom, ime.bottom)` is applied.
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
        val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
        val bottomInset = when {
            !includeIme -> bars.bottom
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> maxOf(bars.bottom, ime.bottom)
            imeVisible -> 0
            else -> bars.bottom
        }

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
