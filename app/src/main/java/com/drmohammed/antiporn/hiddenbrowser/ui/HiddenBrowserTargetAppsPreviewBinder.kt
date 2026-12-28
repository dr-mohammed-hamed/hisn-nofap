package com.drmohammed.antiporn.hiddenbrowser.ui

import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.ui.common.AppIconStackItem
import com.drmohammed.antiporn.ui.common.AppIconsEmptyBehavior
import com.drmohammed.antiporn.ui.common.AppIconsRenderKey
import com.drmohammed.antiporn.ui.common.AppIconsStackConfig
import com.drmohammed.antiporn.ui.common.HisnAppIconsStackRenderer
import java.util.Locale

internal class HiddenBrowserTargetAppsPreviewBinder(
    private val iconsContainer: LinearLayout,
    private val titleView: TextView,
    private val summaryView: TextView
) {
    private val context get() = iconsContainer.context
    private val resources get() = iconsContainer.resources
    private var lastRenderedKey: AppIconsRenderKey? = null
    private val renderedIconViews = mutableListOf<ImageView>()

    fun render(
        appRules: Map<String, HiddenBrowserBlockMode>,
        displayInfo: Map<String, String>,
        isRemote: Boolean
    ) {
        val count = appRules.size
        val stackItems = if (count == 0) {
            emptyList()
        } else {
            appRules.keys.map { pkg ->
                AppIconStackItem(
                    packageName = pkg,
                    appName = displayInfo[pkg]?.takeIf { it.isNotBlank() }
                        ?: HisnAppIconsStackRenderer.fallbackAppLabel(pkg)
                )
            }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        }

        titleView.text = if (count == 0) {
            context.getString(R.string.hidden_browser_target_apps_empty_title)
        } else {
            resources.getQuantityString(R.plurals.hidden_browser_target_apps_count, count, count)
        }

        summaryView.text = HisnAppIconsStackRenderer.formatNamesSummary(
            names = stackItems.map { it.appName },
            separator = context.getString(R.string.list_separator),
            emptyFallback = context.getString(R.string.hidden_browser_target_apps_empty_desc)
        ) { head, remaining ->
            resources.getQuantityString(
                R.plurals.hidden_browser_target_apps_summary_more,
                remaining,
                head,
                remaining
            )
        }

        val config = AppIconsStackConfig(
            maxVisible = MAX_PREVIEW_ICONS,
            emptyBehavior = AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE
        )
        val renderKey = HisnAppIconsStackRenderer.buildRenderKey(
            items = stackItems,
            isLocalMode = !isRemote,
            config = config
        )
        if (renderKey == lastRenderedKey) return

        HisnAppIconsStackRenderer.render(
            container = iconsContainer,
            items = stackItems,
            isLocalMode = !isRemote,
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
