package com.drmohammed.antiporn.fortress.ui

import android.widget.ImageView
import android.widget.LinearLayout
import com.drmohammed.antiporn.ui.common.AppIconStackItem
import com.drmohammed.antiporn.ui.common.AppIconsEmptyBehavior
import com.drmohammed.antiporn.ui.common.AppIconsStackConfig
import com.drmohammed.antiporn.ui.common.HisnAppIconsStackRenderer
import java.util.Locale

/**
 * Facade delegating Fortress app-icon strips (with optional emerald internet-access dot)
 * to [HisnAppIconsStackRenderer].
 *
 * Sorts by normalized package name and reads cached/fallback labels only so RecyclerView binding
 * never triggers synchronous [android.content.pm.PackageManager] IPC on the main thread.
 */
internal object FortressAppIconsStripHelper {

    fun cancelLoads(trackedViews: MutableList<ImageView>) {
        HisnAppIconsStackRenderer.cancelLoads(trackedViews)
    }

    fun renderStack(
        container: LinearLayout,
        packages: Set<String>,
        vpnBypassPackages: Set<String>,
        isLocalMode: Boolean,
        maxVisible: Int = 5,
        trackedViews: MutableList<ImageView>
    ) {
        val items = HisnAppIconsStackRenderer.normalizePackages(packages)
            .sortedBy { it.lowercase(Locale.ROOT) }
            .map { pkg ->
                AppIconStackItem(
                    packageName = pkg,
                    appName = HisnAppIconsStackRenderer.getCachedOrFallbackLabel(
                        context = container.context,
                        packageName = pkg,
                        isLocalMode = isLocalMode
                    )
                )
            }
        HisnAppIconsStackRenderer.render(
            container = container,
            items = items,
            isLocalMode = isLocalMode,
            trackedViews = trackedViews,
            config = AppIconsStackConfig(
                maxVisible = maxVisible,
                tileSizeDp = 30f,
                overlapDp = 6f,
                cornerRadiusDp = 9f,
                emptyBehavior = AppIconsEmptyBehavior.HIDE_CONTAINER
            ),
            internetBadgePackages = vpnBypassPackages
        )
    }
}
