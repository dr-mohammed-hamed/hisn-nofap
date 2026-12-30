package com.drmohammed.antiporn.wordshield.ui

import android.view.View
import android.widget.ImageView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.AppIconStackItem
import com.drmohammed.antiporn.ui.common.AppIconsEmptyBehavior
import com.drmohammed.antiporn.ui.common.AppIconsRenderKey
import com.drmohammed.antiporn.ui.common.AppIconsStackConfig
import com.drmohammed.antiporn.ui.common.HisnAppIconsStackRenderer
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode

/**
 * ViewBinder for Word Shield's Monitoring Scope card and stacked app icon preview tile
 * delegating XML + ViewBinding template inflation to [HisnAppIconsStackRenderer].
 */
internal class WordShieldScopeViewBinder(
    private val binding: ActivityWordShieldSettingsBinding,
    private val isBindingUi: () -> Boolean,
    private val onScopeModeChanged: (WordShieldScopeMode) -> Unit,
    private val onOpenAppPicker: () -> Unit
) {
    private val context get() = binding.root.context
    private val resources get() = binding.root.resources
    private var lastRenderedKey: AppIconsRenderKey? = null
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
        binding.cardScopeAllAppsBankingHint.visibility = if (isAllApps) View.VISIBLE else View.GONE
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

    private fun formatAppsSummary(previews: List<WordShieldAppPreview>, emptyFallback: String): String =
        HisnAppIconsStackRenderer.formatNamesSummary(
            names = previews.map { it.appName },
            separator = context.getString(R.string.word_shield_list_separator),
            emptyFallback = emptyFallback
        ) { head, remaining ->
            resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
        }

    private fun renderStackedIcons(
        modeKey: String,
        isRemote: Boolean,
        previews: List<WordShieldAppPreview>
    ) {
        val stackItems = previews.map { AppIconStackItem(it.packageName, it.appName) }
        val stackConfig = AppIconsStackConfig(
            maxVisible = MAX_PREVIEW_ICONS,
            tileSizeDp = 30f,
            cornerRadiusDp = 9f,
            ringColorAttr = com.google.android.material.R.attr.colorSurfaceContainerLow,
            emptyBehavior = AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE
        )
        val renderKey = HisnAppIconsStackRenderer.buildRenderKey(
            items = stackItems,
            isLocalMode = !isRemote,
            config = stackConfig,
            scopeTag = modeKey
        )
        if (renderKey == lastRenderedKey) return

        HisnAppIconsStackRenderer.render(
            container = binding.layoutScopeAppIcons,
            items = stackItems,
            isLocalMode = !isRemote,
            trackedViews = renderedIconViews,
            config = stackConfig
        )
        lastRenderedKey = renderKey
    }

    fun cancelIconLoads() {
        lastRenderedKey = null
        HisnAppIconsStackRenderer.cancelLoads(renderedIconViews)
    }

    private companion object {
        const val MAX_PREVIEW_ICONS = 5
    }
}
