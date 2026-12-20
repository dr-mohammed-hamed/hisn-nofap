package com.drmohammed.antiporn.waqfa.ui.settings

import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import java.util.Locale

/**
 * ViewBinder rendering the selected target apps summary card and stacked app icon previews
 * in [WaqfaSettingsActivity].
 */
internal class WaqfaTargetAppsPreviewViewBinder(
    private val binding: ActivityWaqfaSettingsBinding
) {
    private val context get() = binding.root.context
    private val resources get() = binding.root.resources
    private var lastRenderedAppsSignature: String = ""
    private val renderedIconViews = mutableListOf<ImageView>()

    fun render(state: WaqfaSettingsUiState) {
        val count = state.config.targetPackages.size
        val previewByPkg = state.selectedAppPreviews.associateBy { it.packageName }
        val previews = if (count == 0) {
            emptyList()
        } else {
            state.config.targetPackages.map { pkg ->
                previewByPkg[pkg] ?: WaqfaSelectedAppPreview(
                    packageName = pkg,
                    appName = pkg.substringAfterLast('.')
                )
            }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        }

        binding.tvTargetAppsTitle.text = if (count == 0) {
            context.getString(R.string.waqfa_target_apps_empty_title)
        } else {
            resources.getQuantityString(R.plurals.waqfa_target_apps_count, count, count)
        }

        val locales = resources.configuration.locales
        val activeLang = if (!locales.isEmpty) locales[0].language else Locale.getDefault().language
        val separator = if (activeLang == "ar") "، " else ", "
        binding.tvTargetAppsSummary.text = when {
            count == 0 -> context.getString(R.string.waqfa_target_apps_empty_desc)
            count <= 2 -> previews.joinToString(separator) { it.appName }
            else -> {
                val head = previews.take(2).joinToString(separator) { it.appName }
                val remaining = count - 2
                resources.getQuantityString(
                    R.plurals.waqfa_target_apps_summary_more,
                    remaining,
                    head,
                    remaining
                )
            }
        }

        val signature = buildString {
            append(state.isRemote)
            append('|')
            append(count)
            append('|')
            previews.take(MAX_PREVIEW_ICONS).forEach {
                append(it.packageName)
                append(':')
                append(it.appName)
                append(',')
            }
        }

        if (signature == lastRenderedAppsSignature) return
        lastRenderedAppsSignature = signature

        cancelIconLoads()
        binding.layoutTargetAppIcons.removeAllViews()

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
                    MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
                )
                contentDescription = null
            }
            container.addView(iconView)
            binding.layoutTargetAppIcons.addView(container)
            return
        }

        val tileSize = dpToPx(32f).toInt()
        val overlapMargin = -dpToPx(8f).toInt()
        val ringColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainer
        )
        val tileBgColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )

        val visibleItems = previews.take(MAX_PREVIEW_ICONS)
        visibleItems.forEachIndexed { index, item ->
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
                contentDescription = item.appName
            }
            tile.addView(iv)
            renderedIconViews.add(iv)
            binding.layoutTargetAppIcons.addView(tile)
            AppIconResolver.loadIcon(
                imageView = iv,
                packageName = item.packageName,
                appName = item.appName,
                isLocalMode = !state.isRemote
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
                text = context.getString(R.string.waqfa_target_apps_overflow_badge, overflow)
                setTextAppearance(R.style.TextAppearance_Hisn_LabelSmall)
                setTextColor(
                    MaterialColors.getColor(
                        binding.root,
                        com.google.android.material.R.attr.colorOnSurfaceVariant
                    )
                )
                maxLines = 1
            }
            binding.layoutTargetAppIcons.addView(badge)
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
