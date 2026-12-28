package com.drmohammed.antiporn.hiddenbrowser.ui

import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import java.util.Locale

/**
 * Renders the compact protected-apps preview tile with stacked overlapping app icons
 * in [HiddenBrowserShieldSettingsActivity].
 */
internal class HiddenBrowserTargetAppsPreviewBinder(
    private val iconsContainer: LinearLayout,
    private val titleView: TextView,
    private val summaryView: TextView
) {
    private val context get() = iconsContainer.context
    private val resources get() = iconsContainer.resources
    private var lastRenderedSignature: String = ""
    private val renderedIconViews = mutableListOf<ImageView>()

    fun render(
        appRules: Map<String, HiddenBrowserBlockMode>,
        displayInfo: Map<String, String>,
        isRemote: Boolean
    ) {
        val count = appRules.size
        val previews = if (count == 0) {
            emptyList()
        } else {
            appRules.keys.map { pkg ->
                pkg to (displayInfo[pkg]?.takeIf { it.isNotBlank() } ?: pkg.substringAfterLast('.'))
            }.sortedBy { it.second.lowercase(Locale.ROOT) }
        }

        titleView.text = if (count == 0) {
            context.getString(R.string.hidden_browser_target_apps_empty_title)
        } else {
            resources.getQuantityString(R.plurals.hidden_browser_target_apps_count, count, count)
        }

        val separator = context.getString(R.string.list_separator)
        summaryView.text = when {
            count == 0 -> context.getString(R.string.hidden_browser_target_apps_empty_desc)
            count <= 2 -> previews.joinToString(separator) { it.second }
            else -> {
                val head2 = previews.take(2).joinToString(separator) { it.second }
                val remaining = count - 2
                resources.getQuantityString(
                    R.plurals.hidden_browser_target_apps_summary_more,
                    remaining,
                    head2,
                    remaining
                )
            }
        }

        val signature = buildString {
            append(isRemote)
            append('|')
            append(count)
            append('|')
            previews.take(MAX_PREVIEW_ICONS).forEach { (pkg, name) ->
                append(pkg)
                append(':')
                append(name)
                append(',')
            }
        }

        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature

        cancelIconLoads()
        iconsContainer.removeAllViews()

        if (count == 0) {
            val circleSize = dpToPx(40f).toInt()
            val iconSize = dpToPx(22f).toInt()
            val container = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(circleSize, circleSize)
                setBackgroundResource(R.drawable.bg_shield_icon_circle)
            }
            val iconView = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                setImageResource(R.drawable.ic_apps)
                imageTintList = ColorStateList.valueOf(
                    MaterialColors.getColor(iconsContainer, androidx.appcompat.R.attr.colorPrimary)
                )
                contentDescription = null
            }
            container.addView(iconView)
            iconsContainer.addView(container)
            return
        }

        val tileSize = dpToPx(32f).toInt()
        val overlapMargin = -dpToPx(8f).toInt()
        val ringColor = MaterialColors.getColor(
            iconsContainer,
            com.google.android.material.R.attr.colorSurfaceContainer
        )
        val tileBgColor = MaterialColors.getColor(
            iconsContainer,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )

        val visibleItems = previews.take(MAX_PREVIEW_ICONS)
        visibleItems.forEachIndexed { index, (pkg, name) ->
            val lp = LinearLayout.LayoutParams(tileSize, tileSize).apply {
                if (index > 0) marginStart = overlapMargin
            }
            val tile = MaterialCardView(context).apply {
                layoutParams = lp
                radius = dpToPx(10f)
                cardElevation = 0f
                setCardBackgroundColor(tileBgColor)
                strokeColor = ringColor
                strokeWidth = dpToPx(1.5f).toInt()
            }
            val iv = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = name
            }
            tile.addView(iv)
            renderedIconViews.add(iv)
            iconsContainer.addView(tile)
            AppIconResolver.loadIcon(
                imageView = iv,
                packageName = pkg,
                appName = name,
                isLocalMode = !isRemote
            )
        }

        val overflow = count - MAX_PREVIEW_ICONS
        if (overflow > 0) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                tileSize
            ).apply {
                marginStart = overlapMargin
            }
            val badge = TextView(context).apply {
                layoutParams = lp
                minWidth = tileSize
                setPadding(dpToPx(6f).toInt(), 0, dpToPx(6f).toInt(), 0)
                setBackgroundResource(R.drawable.bg_waqfa_app_icon_ring)
                gravity = Gravity.CENTER
                text = context.getString(R.string.hidden_browser_target_apps_overflow_badge, overflow)
                setTextAppearance(R.style.TextAppearance_Hisn_LabelSmall)
                setTextColor(
                    MaterialColors.getColor(
                        iconsContainer,
                        com.google.android.material.R.attr.colorOnSurfaceVariant
                    )
                )
                maxLines = 1
            }
            iconsContainer.addView(badge)
        }
    }

    fun cancelIconLoads() {
        renderedIconViews.forEach { AppIconResolver.cancelLoad(it) }
        renderedIconViews.clear()
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    private companion object {
        const val MAX_PREVIEW_ICONS = 4
    }
}
