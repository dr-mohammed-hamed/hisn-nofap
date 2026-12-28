package com.drmohammed.antiporn.ui.common

import android.content.Context
import android.content.pm.PackageManager
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemHisnAppIconTileBinding
import com.drmohammed.antiporn.databinding.ItemHisnAppIconWithDotBinding
import com.drmohammed.antiporn.databinding.ViewHisnAppIconOverflowBinding
import com.drmohammed.antiporn.databinding.ViewHisnAppIconPlaceholderBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.google.android.material.color.MaterialColors
import timber.log.Timber
import java.util.Locale

data class AppIconStackItem(
    val packageName: String,
    val appName: String
)

enum class AppIconsEmptyBehavior {
    /** Inflates [R.layout.view_hisn_app_icon_placeholder] (40dp semantic circle with [R.drawable.ic_apps]). */
    PLACEHOLDER_CIRCLE,
    /** Sets the container visibility to [View.GONE]. */
    HIDE_CONTAINER
}

data class AppIconsStackConfig(
    val maxVisible: Int = 4,
    val tileSizeDp: Float = 32f,
    val overlapDp: Float = 8f,
    val cornerRadiusDp: Float = 10f,
    @AttrRes val ringColorAttr: Int = com.google.android.material.R.attr.colorSurfaceContainer,
    val emptyBehavior: AppIconsEmptyBehavior = AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE,
    val showItemContentDescription: Boolean = false
)

data class VisibleAppIconKey(
    val packageName: String,
    val appName: String,
    val hasInternetBadge: Boolean
)

data class AppIconsRenderKey(
    val isLocalMode: Boolean,
    val scopeTag: String,
    val totalCount: Int,
    val visibleItems: List<VisibleAppIconKey>,
    val config: AppIconsStackConfig
)

/**
 * Shared Design System v2.0 renderer inflating XML + ViewBinding templates for overlapping
 * rounded app icon stacks with optional "+N" overflow pill and internet-access dot indicators.
 */
internal object HisnAppIconsStackRenderer {

    private const val TAG = "HisnAppIconsStack"
    private val labelCache = LruCache<String, String>(250)

    fun cancelLoads(trackedViews: MutableList<ImageView>) {
        trackedViews.forEach { AppIconResolver.cancelLoad(it) }
        trackedViews.clear()
    }

    /**
     * Pure helper normalizing package sets by trimming whitespace and dropping blank entries.
     */
    fun normalizePackages(packages: Set<String>): Set<String> = packages.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

    /**
     * Pure helper deriving a non-empty fallback label from a raw package name.
     */
    fun fallbackAppLabel(packageName: String): String {
        val trimmed = packageName.trim()
        return trimmed.substringAfterLast('.').ifBlank { trimmed }
    }

    /**
     * Pure, collision-free structural key used by ViewBinders to skip redundant view rebuilds.
     */
    fun buildRenderKey(
        items: List<AppIconStackItem>,
        isLocalMode: Boolean,
        config: AppIconsStackConfig = AppIconsStackConfig(),
        internetBadgePackages: Set<String> = emptySet(),
        scopeTag: String = ""
    ): AppIconsRenderKey {
        val safeMaxVisible = config.maxVisible.coerceAtLeast(0)
        val normalizedBadges = normalizePackages(internetBadgePackages)
        val visible = items.take(safeMaxVisible).map { item ->
            VisibleAppIconKey(
                packageName = item.packageName,
                appName = item.appName,
                hasInternetBadge = normalizedBadges.contains(item.packageName)
            )
        }
        return AppIconsRenderKey(
            isLocalMode = isLocalMode,
            scopeTag = scopeTag,
            totalCount = items.size,
            visibleItems = visible,
            config = config.copy(maxVisible = safeMaxVisible)
        )
    }

    /**
     * Resolves display labels for raw package names (with locale-aware LRU caching in local mode)
     * and returns items sorted alphabetically by display label.
     *
     * Pass [allowPackageManagerLookup] = `false` on the main thread to avoid blocking Binder IPC;
     * call with `true` from `Dispatchers.IO` to populate [labelCache].
     */
    fun resolveSortedItems(
        context: Context,
        packages: Set<String>,
        isLocalMode: Boolean,
        knownLabels: Map<String, String> = emptyMap(),
        allowPackageManagerLookup: Boolean = true
    ): List<AppIconStackItem> = normalizePackages(packages).asSequence()
        .map { pkg ->
            val label = knownLabels[pkg]?.takeIf { it.isNotBlank() }
                ?: if (allowPackageManagerLookup) {
                    resolveAppLabel(context, pkg, isLocalMode)
                } else {
                    getCachedOrFallbackLabel(context, pkg, isLocalMode)
                }
            AppIconStackItem(packageName = pkg, appName = label)
        }
        .sortedBy { it.appName.lowercase(Locale.ROOT) }
        .toList()

    /**
     * Non-blocking lookup that reads only the in-memory [labelCache] or returns [fallbackAppLabel].
     */
    fun getCachedOrFallbackLabel(
        context: Context,
        packageName: String,
        isLocalMode: Boolean
    ): String {
        val fallback = fallbackAppLabel(packageName)
        if (!isLocalMode || packageName.isBlank()) return fallback
        val cacheKey = buildLabelCacheKey(context, packageName.trim())
        return labelCache.get(cacheKey) ?: fallback
    }

    /**
     * Resolves the app label via [PackageManager] (intended for background threads).
     * Caches only successful non-blank resolutions keyed by locale + package name.
     */
    fun resolveAppLabel(
        context: Context,
        packageName: String,
        isLocalMode: Boolean
    ): String {
        val trimmedPkg = packageName.trim()
        val fallback = fallbackAppLabel(trimmedPkg)
        if (!isLocalMode || trimmedPkg.isEmpty()) return fallback
        val cacheKey = buildLabelCacheKey(context, trimmedPkg)
        labelCache.get(cacheKey)?.let { return it }
        val resolved = try {
            val info = context.packageManager.getApplicationInfo(trimmedPkg, 0)
            context.packageManager.getApplicationLabel(info)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return fallback
        } catch (_: PackageManager.NameNotFoundException) {
            return fallback
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Unexpected error resolving app label for %s", trimmedPkg)
            return fallback
        }
        labelCache.put(cacheKey, resolved)
        return resolved
    }

    /**
     * Pure helper formatting a concise app-names summary ("App A, App B + 2 others").
     */
    fun formatNamesSummary(
        names: List<String>,
        separator: String,
        emptyFallback: String,
        formatMore: (head: String, remaining: Int) -> String
    ): String = when {
        names.isEmpty() -> emptyFallback
        names.size <= 2 -> names.joinToString(separator)
        else -> {
            val head = names.take(2).joinToString(separator)
            formatMore(head, names.size - 2)
        }
    }

    /**
     * Renders overlapping app icons into [container] using XML + ViewBinding templates,
     * cancelling any prior icon loads tracked in [trackedViews].
     */
    fun render(
        container: LinearLayout,
        items: List<AppIconStackItem>,
        isLocalMode: Boolean,
        trackedViews: MutableList<ImageView>,
        config: AppIconsStackConfig = AppIconsStackConfig(),
        internetBadgePackages: Set<String> = emptySet()
    ) {
        cancelLoads(trackedViews)
        container.removeAllViews()

        val ctx = container.context
        val inflater = LayoutInflater.from(ctx)

        if (items.isEmpty()) {
            when (config.emptyBehavior) {
                AppIconsEmptyBehavior.HIDE_CONTAINER -> {
                    container.visibility = View.GONE
                }
                AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE -> {
                    container.visibility = View.VISIBLE
                    val placeholderBinding = ViewHisnAppIconPlaceholderBinding.inflate(
                        inflater,
                        container,
                        false
                    )
                    container.addView(placeholderBinding.root)
                }
            }
            return
        }

        container.visibility = View.VISIBLE
        val density = ctx.resources.displayMetrics.density
        val safeMaxVisible = config.maxVisible.coerceAtLeast(0)
        val tileSize = (config.tileSizeDp.coerceAtLeast(1f) * density).toInt().coerceAtLeast(1)
        val overlapMargin = -(config.overlapDp.coerceAtLeast(0f) * density).toInt()
        val cornerRadiusPx = config.cornerRadiusDp.coerceAtLeast(0f) * density
        val ringColor = MaterialColors.getColor(container, config.ringColorAttr)
        val normalizedBadges = normalizePackages(internetBadgePackages)

        val visibleItems = items.take(safeMaxVisible)
        visibleItems.forEachIndexed { index, item ->
            val showDot = normalizedBadges.contains(item.packageName)
            val targetImageView: ImageView
            if (showDot) {
                val binding = ItemHisnAppIconWithDotBinding.inflate(inflater, container, false)
                if (index > 0) {
                    (binding.root.layoutParams as? LinearLayout.LayoutParams)?.marginStart = overlapMargin
                }
                binding.tileIcon.root.apply {
                    layoutParams = layoutParams.apply {
                        width = tileSize
                        height = tileSize
                    }
                    radius = cornerRadiusPx
                    setStrokeColor(ringColor)
                }
                targetImageView = binding.tileIcon.ivAppIconTile
                container.addView(binding.root)
            } else {
                val binding = ItemHisnAppIconTileBinding.inflate(inflater, container, false)
                binding.root.apply {
                    layoutParams = LinearLayout.LayoutParams(tileSize, tileSize).apply {
                        if (index > 0) marginStart = overlapMargin
                    }
                    radius = cornerRadiusPx
                    setStrokeColor(ringColor)
                }
                targetImageView = binding.ivAppIconTile
                container.addView(binding.root)
            }

            targetImageView.contentDescription = if (config.showItemContentDescription) item.appName else null
            trackedViews.add(targetImageView)
            AppIconResolver.loadIcon(
                imageView = targetImageView,
                packageName = item.packageName,
                appName = item.appName,
                isLocalMode = isLocalMode
            )
        }

        val overflow = items.size - visibleItems.size
        if (overflow > 0) {
            val overflowBinding = ViewHisnAppIconOverflowBinding.inflate(inflater, container, false)
            overflowBinding.root.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    tileSize
                ).apply {
                    if (visibleItems.isNotEmpty()) marginStart = overlapMargin
                }
                minimumWidth = tileSize
                radius = cornerRadiusPx
                setStrokeColor(ringColor)
            }
            overflowBinding.tvOverflowBadge.text =
                ctx.getString(R.string.hisn_app_icons_overflow_badge, overflow)
            container.addView(overflowBinding.root)
        }
    }

    private fun buildLabelCacheKey(context: Context, packageName: String): String {
        val localeTag = context.resources.configuration.locales.toLanguageTags()
        return "$localeTag|$packageName"
    }
}
