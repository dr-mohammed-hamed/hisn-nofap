package com.drmohammed.antiporn.plus.ui.backdrop

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.domain.SubActivityBackdropPolicy
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.google.android.material.color.MaterialColors

/**
 * Stateless helper that attaches, updates, and releases [HisnThemeBackdropView] inside
 * eligible sub-activities without retaining static references to Activity or View instances.
 */
object SubActivityBackdropHost {

    fun sync(
        activity: Activity,
        themeId: PlusThemeId,
        styleId: PlusBackdropStyleId,
        isTranslucent: Boolean
    ) {
        if (!SubActivityBackdropPolicy.shouldAttachBackdrop(activity.javaClass.name, isTranslucent)) {
            return
        }
        val contentFrame = activity.findViewById<ViewGroup>(android.R.id.content) as? FrameLayout ?: return
        if (contentFrame.childCount == 0) return

        val existingBackdrop = findBackdropView(contentFrame)
        val rootChild = findRootChild(contentFrame)

        if (styleId == PlusBackdropStyleId.OFF) {
            if (existingBackdrop != null) {
                existingBackdrop.visibility = View.GONE
                existingBackdrop.releaseTransientResources()
            }
            restoreRootBackground(rootChild)
            return
        }

        clearOpaqueSurfaceRootBackground(activity, rootChild)

        val backdropView = existingBackdrop ?: HisnThemeBackdropView(activity).apply {
            id = R.id.hisn_auto_theme_backdrop
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            contentFrame.addView(this, 0)
        }

        backdropView.visibility = View.VISIBLE
        backdropView.configure(
            themeId = themeId,
            styleId = styleId,
            isWaqfaMode = false,
            contextForTokens = activity
        )
        backdropView.setVeilMultiplier(1.0f, animate = false)
    }

    fun release(activity: Activity) {
        val contentFrame = activity.findViewById<ViewGroup>(android.R.id.content) as? FrameLayout ?: return
        findBackdropView(contentFrame)?.releaseTransientResources()
    }

    private fun findBackdropView(contentFrame: FrameLayout): HisnThemeBackdropView? {
        for (i in 0 until contentFrame.childCount) {
            val child = contentFrame.getChildAt(i)
            if (child.id == R.id.hisn_auto_theme_backdrop && child is HisnThemeBackdropView) {
                return child
            }
        }
        return null
    }

    private fun findRootChild(contentFrame: FrameLayout): View? {
        for (i in 0 until contentFrame.childCount) {
            val child = contentFrame.getChildAt(i)
            if (child.id != R.id.hisn_auto_theme_backdrop) {
                return child
            }
        }
        return null
    }

    private fun clearOpaqueSurfaceRootBackground(activity: Activity, rootChild: View?) {
        if (rootChild == null || rootChild.getTag(R.id.tag_hisn_original_root_bg) != null) return
        val surfaceColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorSurface,
            Color.TRANSPARENT
        )
        if (Color.alpha(surfaceColor) != 255) return

        val originalBg = rootChild.background ?: return
        if (originalBg !is ColorDrawable) return

        val bgColor = originalBg.color
        val matchesSurface = Color.alpha(bgColor) == 255 &&
            ColorUtils.setAlphaComponent(bgColor, 255) == ColorUtils.setAlphaComponent(surfaceColor, 255)
        if (matchesSurface) {
            rootChild.setTag(R.id.tag_hisn_original_root_bg, originalBg)
            rootChild.background = null
        }
    }

    private fun restoreRootBackground(rootChild: View?) {
        if (rootChild == null) return
        val taggedBg = rootChild.getTag(R.id.tag_hisn_original_root_bg) ?: return
        if (rootChild.background == null) {
            rootChild.background = taggedBg as? Drawable
        }
        rootChild.setTag(R.id.tag_hisn_original_root_bg, null)
    }
}
