package com.drmohammed.antiporn.wordshield.ui

import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.databinding.ItemWordShieldScopeIconBinding
import com.drmohammed.antiporn.databinding.ViewWordShieldScopeOverflowBinding
import com.drmohammed.antiporn.databinding.ViewWordShieldScopePlaceholderBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode

/**
 * ViewBinder for Word Shield's Monitoring Scope card and stacked app icon preview tile
 * using XML + ViewBinding (mirroring Waqfa's stacked icon pattern).
 */
internal class WordShieldScopeViewBinder(
    private val binding: ActivityWordShieldSettingsBinding,
    private val isBindingUi: () -> Boolean,
    private val onScopeModeChanged: (WordShieldScopeMode) -> Unit,
    private val onOpenAppPicker: () -> Unit
) {
    private val context get() = binding.root.context
    private val resources get() = binding.root.resources
    private val inflater get() = LayoutInflater.from(context)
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
        binding.layoutScopeAppIcons.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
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
                if (previews.isEmpty()) {
                    context.getString(
                        R.string.word_shield_scope_all_apps_excluded_loading,
                        config.excludedPackages.size
                    )
                } else {
                    val excludedSummary = formatAppsSummary(previews, "")
                    context.getString(
                        R.string.word_shield_scope_all_apps_desc_with_excluded,
                        excludedSummary,
                        config.excludedPackages.size
                    )
                }
            } else {
                baseDesc
            }
            renderStackedIcons(modeKey = "ALL", isRemote = state.isRemote, previews = previews)
            return
        }

        val count = previews.size
        binding.tvScopeAppsTitle.text = if (count == 0) {
            context.getString(R.string.word_shield_scope_no_apps_selected)
        } else {
            context.getString(R.string.word_shield_scope_summary_count, count)
        }
        binding.tvScopeAppsSummary.text = formatAppsSummary(
            previews,
            context.getString(R.string.word_shield_scope_smart_auto_desc)
        )
        renderStackedIcons(modeKey = "SMART", isRemote = state.isRemote, previews = previews)
    }

    private fun formatAppsSummary(previews: List<WordShieldAppPreview>, emptyFallback: String): String {
        val count = previews.size
        if (count == 0) return emptyFallback
        val separator = context.getString(R.string.word_shield_list_separator)
        return if (count <= 2) {
            previews.joinToString(separator) { it.appName }
        } else {
            val head = previews.take(2).joinToString(separator) { it.appName }
            val remaining = count - 2
            resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
        }
    }

    private fun renderStackedIcons(
        modeKey: String,
        isRemote: Boolean,
        previews: List<WordShieldAppPreview>
    ) {
        val count = previews.size
        val signature = buildString {
            append(modeKey)
            append('|')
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

        val overlapMargin = -dpToPx(8f).toInt()
        previews.take(MAX_PREVIEW_ICONS).forEachIndexed { index, item ->
            val iconBinding = ItemWordShieldScopeIconBinding.inflate(
                inflater,
                binding.layoutScopeAppIcons,
                false
            )
            if (index > 0) {
                (iconBinding.root.layoutParams as? LinearLayout.LayoutParams)?.marginStart = overlapMargin
            }
            iconBinding.ivScopeAppIcon.contentDescription = null
            renderedIconViews.add(iconBinding.ivScopeAppIcon)
            binding.layoutScopeAppIcons.addView(iconBinding.root)
            AppIconResolver.loadIcon(
                imageView = iconBinding.ivScopeAppIcon,
                packageName = item.packageName,
                appName = item.appName,
                isLocalMode = !isRemote
            )
        }

        val overflow = count - MAX_PREVIEW_ICONS
        if (overflow > 0) {
            val overflowBinding = ViewWordShieldScopeOverflowBinding.inflate(
                inflater,
                binding.layoutScopeAppIcons,
                false
            )
            (overflowBinding.root.layoutParams as? LinearLayout.LayoutParams)?.marginStart = overlapMargin
            overflowBinding.tvScopeOverflowBadge.text =
                context.getString(R.string.waqfa_target_apps_overflow_badge, overflow)
            binding.layoutScopeAppIcons.addView(overflowBinding.root)
        }
    }

    private fun addPlaceholderBadge() {
        val placeholder = ViewWordShieldScopePlaceholderBinding.inflate(
            inflater,
            binding.layoutScopeAppIcons,
            false
        )
        binding.layoutScopeAppIcons.addView(placeholder.root)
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
