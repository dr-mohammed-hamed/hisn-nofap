package com.drmohammed.antiporn.wordshield.ui

import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import java.util.Locale

/**
 * ViewBinder for Word Shield's Monitoring Scope card and stacked app icon preview tile
 * (mirroring [com.drmohammed.antiporn.waqfa.ui.settings.WaqfaTargetAppsPreviewViewBinder]).
 */
internal class WordShieldScopeViewBinder(
    private val binding: ActivityWordShieldSettingsBinding,
    private val isBindingUi: () -> Boolean,
    private val onScopeModeChanged: (WordShieldScopeMode) -> Unit,
    private val onOpenAppPicker: () -> Unit
) {
    private val context get() = binding.root.context
    private val resources get() = binding.root.resources
    private var lastRenderedSignature: String = ""
    private val renderedIconViews = mutableListOf<ImageView>()

    fun setup() {
        binding.rgScopeMode.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi()) return@setOnCheckedChangeListener
            val mode = if (checkedId == R.id.rbScopeAll) {
                WordShieldScopeMode.ALL_APPS
            } else {
                WordShieldScopeMode.SMART_AUTO
            }
            onScopeModeChanged(mode)
        }
        binding.cardScopeAppsPreview.setOnClickListener { onOpenAppPicker() }
    }

    fun render(state: WordShieldSettingsUiState) {
        val config = state.config
        val targetRadioId = if (config.scopeMode == WordShieldScopeMode.ALL_APPS) {
            R.id.rbScopeAll
        } else {
            R.id.rbScopeSmart
        }
        if (binding.rgScopeMode.checkedRadioButtonId != targetRadioId) {
            binding.rgScopeMode.check(targetRadioId)
        }

        val isAllApps = config.scopeMode == WordShieldScopeMode.ALL_APPS
        val previews = state.selectedAppPreviews
        if (isAllApps) {
            binding.tvScopeAppsTitle.text = context.getString(R.string.word_shield_scope_all_apps)
            val baseDesc = context.getString(R.string.word_shield_scope_all_apps_desc)
            binding.tvScopeAppsSummary.text = if (config.excludedPackages.isNotEmpty()) {
                "$baseDesc (${config.excludedPackages.size})"
            } else {
                baseDesc
            }
            renderAllAppsBadge(state.isRemote, config.excludedPackages.size)
            return
        }

        val count = previews.size
        binding.tvScopeAppsTitle.text = if (count == 0) {
            context.getString(R.string.word_shield_scope_no_apps_selected)
        } else {
            context.getString(R.string.word_shield_scope_summary_count, count)
        }
        binding.tvScopeAppsSummary.text = formatSmartSummary(previews)
        renderStackedIcons(state.isRemote, previews)
    }

    private fun formatSmartSummary(previews: List<WordShieldAppPreview>): String {
        val count = previews.size
        if (count == 0) return context.getString(R.string.word_shield_scope_smart_auto_desc)
        val locales = resources.configuration.locales
        val activeLang = if (!locales.isEmpty) locales[0].language else Locale.getDefault().language
        val separator = if (activeLang == "ar") "، " else ", "
        return if (count <= 2) {
            previews.joinToString(separator) { it.appName }
        } else {
            val head = previews.take(2).joinToString(separator) { it.appName }
            val remaining = count - 2
            resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
        }
    }

    private fun renderAllAppsBadge(isRemote: Boolean, excludedCount: Int) {
        val signature = "ALL|$isRemote|$excludedCount"
        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature

        cancelIconLoads()
        binding.layoutScopeAppIcons.removeAllViews()
        addPlaceholderBadge()
    }

    private fun renderStackedIcons(isRemote: Boolean, previews: List<WordShieldAppPreview>) {
        val count = previews.size
        val signature = buildString {
            append("SMART|")
            append(isRemote)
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
        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature

        cancelIconLoads()
        binding.layoutScopeAppIcons.removeAllViews()

        if (count == 0) {
            addPlaceholderBadge()
            return
        }

        val tileSize = dpToPx(30f).toInt()
        val overlapMargin = -dpToPx(8f).toInt()
        val ringColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerLow
        )
        val tileBgColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )

        previews.take(MAX_PREVIEW_ICONS).forEachIndexed { index, item ->
            val lp = LinearLayout.LayoutParams(tileSize, tileSize).apply {
                if (index > 0) marginStart = overlapMargin
            }
            val tile = MaterialCardView(context).apply {
                layoutParams = lp
                radius = dpToPx(9f)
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
            binding.layoutScopeAppIcons.addView(tile)
            AppIconResolver.loadIcon(
                imageView = iv,
                packageName = item.packageName,
                appName = item.appName,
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
            binding.layoutScopeAppIcons.addView(badge)
        }
    }

    private fun addPlaceholderBadge() {
        val circleSize = dpToPx(38f).toInt()
        val iconSize = dpToPx(20f).toInt()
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
        binding.layoutScopeAppIcons.addView(container)
    }

    fun cancelIconLoads() {
        renderedIconViews.forEach { AppIconResolver.cancelLoad(it) }
        renderedIconViews.clear()
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    private companion object {
        const val MAX_PREVIEW_ICONS = 5
    }
}
