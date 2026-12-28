package com.drmohammed.antiporn.waqfa.ui.settings

import android.widget.ImageView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.common.AppIconStackItem
import com.drmohammed.antiporn.ui.common.AppIconsEmptyBehavior
import com.drmohammed.antiporn.ui.common.AppIconsRenderKey
import com.drmohammed.antiporn.ui.common.AppIconsStackConfig
import com.drmohammed.antiporn.ui.common.HisnAppIconsStackRenderer
import java.util.Locale

internal class WaqfaTargetAppsPreviewViewBinder(
    private val binding: ActivityWaqfaSettingsBinding
) {
    private val context get() = binding.root.context
    private val resources get() = binding.root.resources
    private var lastRenderedKey: AppIconsRenderKey? = null
    private val renderedIconViews = mutableListOf<ImageView>()

    fun render(state: WaqfaSettingsUiState) {
        val count = state.config.targetPackages.size
        val previewByPkg = state.selectedAppPreviews.associateBy { it.packageName }
        val stackItems = if (count == 0) {
            emptyList()
        } else {
            state.config.targetPackages.map { pkg ->
                AppIconStackItem(
                    packageName = pkg,
                    appName = previewByPkg[pkg]?.appName?.takeIf { it.isNotBlank() }
                        ?: HisnAppIconsStackRenderer.fallbackAppLabel(pkg)
                )
            }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        }

        binding.tvTargetAppsTitle.text = if (count == 0) {
            context.getString(R.string.waqfa_target_apps_empty_title)
        } else {
            resources.getQuantityString(R.plurals.waqfa_target_apps_count, count, count)
        }

        val separator = context.getString(R.string.list_separator)
        binding.tvTargetAppsSummary.text = HisnAppIconsStackRenderer.formatNamesSummary(
            names = stackItems.map { it.appName },
            separator = separator,
            emptyFallback = context.getString(R.string.waqfa_target_apps_empty_desc)
        ) { head, remaining ->
            resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
        }

        val config = AppIconsStackConfig(
            maxVisible = MAX_PREVIEW_ICONS,
            emptyBehavior = AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE
        )
        val renderKey = HisnAppIconsStackRenderer.buildRenderKey(
            items = stackItems,
            isLocalMode = !state.isRemote,
            config = config
        )
        if (renderKey == lastRenderedKey) return

        HisnAppIconsStackRenderer.render(
            container = binding.layoutTargetAppIcons,
            items = stackItems,
            isLocalMode = !state.isRemote,
            trackedViews = renderedIconViews,
            config = config
        )
        lastRenderedKey = renderKey
    }

    fun cancelIconLoads() {
        lastRenderedKey = null
        HisnAppIconsStackRenderer.cancelLoads(renderedIconViews)
    }

    private companion object {
        const val MAX_PREVIEW_ICONS = 4
    }
}
