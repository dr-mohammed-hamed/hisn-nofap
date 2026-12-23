package com.drmohammed.antiporn.fortress.ui

import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setMargins
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import java.util.Locale
import timber.log.Timber

/**
 * Reusable helper rendering overlapping rounded app icon previews with an optional
 * emerald internet-access dot indicator for VPN-bypass packages.
 */
internal object FortressAppIconsStripHelper {

    private const val TAG = "FortressAppIconsStrip"
    private val labelCache = LruCache<String, String>(200)

    fun cancelLoads(trackedViews: MutableList<ImageView>) {
        trackedViews.forEach { AppIconResolver.cancelLoad(it) }
        trackedViews.clear()
    }

    fun renderStack(
        container: LinearLayout,
        packages: Set<String>,
        vpnBypassPackages: Set<String>,
        isLocalMode: Boolean,
        maxVisible: Int = 5,
        trackedViews: MutableList<ImageView>
    ) {
        cancelLoads(trackedViews)
        container.removeAllViews()

        val sorted = packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sortedBy { it.lowercase(Locale.ROOT) }
            .toList()

        if (sorted.isEmpty()) {
            container.visibility = View.GONE
            return
        }

        container.visibility = View.VISIBLE
        val ctx = container.context
        val density = ctx.resources.displayMetrics.density
        val tileSize = (30f * density).toInt()
        val overlapMargin = (-6f * density).toInt()
        val strokeColor = MaterialColors.getColor(
            container,
            com.google.android.material.R.attr.colorSurfaceContainer
        )
        val successColor = MaterialColors.getColor(container, R.attr.colorSuccess)
        val surfaceColor = MaterialColors.getColor(
            container,
            com.google.android.material.R.attr.colorSurface
        )
        val badgeContainerColor = MaterialColors.getColor(
            container,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )
        val onSurfaceVariant = MaterialColors.getColor(
            container,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )

        val visiblePackages = sorted.take(maxVisible)
        visiblePackages.forEachIndexed { index, pkg ->
            val wrapper = FrameLayout(ctx).apply {
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                if (index > 0) {
                    lp.marginStart = overlapMargin
                }
                layoutParams = lp
            }

            val card = MaterialCardView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(tileSize, tileSize)
                radius = 9f * density
                cardElevation = 0f
                strokeWidth = (1.5f * density).toInt().coerceAtLeast(1)
                setStrokeColor(strokeColor)
                setCardBackgroundColor(badgeContainerColor)
            }

            val iconView = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = null
            }
            card.addView(iconView)
            wrapper.addView(card)

            val label = resolveAppLabel(ctx, pkg, isLocalMode)
            trackedViews.add(iconView)
            AppIconResolver.loadIcon(
                imageView = iconView,
                packageName = pkg,
                appName = label,
                isLocalMode = isLocalMode
            )

            if (vpnBypassPackages.contains(pkg)) {
                val dotSize = (12f * density).toInt()
                val dotCard = MaterialCardView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        dotSize,
                        dotSize,
                        Gravity.BOTTOM or Gravity.END
                    )
                    radius = dotSize / 2f
                    cardElevation = 0f
                    strokeWidth = (1f * density).toInt().coerceAtLeast(1)
                    setStrokeColor(surfaceColor)
                    setCardBackgroundColor(successColor)
                }
                val globeIcon = ImageView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    ).apply {
                        setMargins((1.5f * density).toInt())
                    }
                    setImageResource(R.drawable.ic_globe)
                    imageTintList = ColorStateList.valueOf(surfaceColor)
                    contentDescription = null
                }
                dotCard.addView(globeIcon)
                wrapper.addView(dotCard)
            }

            container.addView(wrapper)
        }

        val overflow = sorted.size - visiblePackages.size
        if (overflow > 0) {
            val pill = MaterialCardView(ctx).apply {
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    tileSize
                )
                lp.marginStart = overlapMargin
                layoutParams = lp
                radius = 9f * density
                cardElevation = 0f
                strokeWidth = (1.5f * density).toInt().coerceAtLeast(1)
                setStrokeColor(strokeColor)
                setCardBackgroundColor(badgeContainerColor)
            }
            val tv = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
                val padH = (6f * density).toInt()
                setPadding(padH, 0, padH, 0)
                text = ctx.getString(R.string.fortress_icons_overflow_format, overflow)
                setTextAppearance(R.style.TextAppearance_Hisn_LabelSmall)
                setTextColor(onSurfaceVariant)
            }
            pill.addView(tv)
            container.addView(pill)
        }
    }

    private fun resolveAppLabel(
        context: android.content.Context,
        packageName: String,
        isLocalMode: Boolean
    ): String {
        if (!isLocalMode) return packageName.substringAfterLast('.')
        labelCache.get(packageName)?.let { return it }
        val resolved = try {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info).toString().trim()
                .ifEmpty { packageName.substringAfterLast('.') }
        } catch (_: PackageManager.NameNotFoundException) {
            packageName.substringAfterLast('.')
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Unexpected error resolving app label for %s", packageName)
            packageName.substringAfterLast('.')
        }
        labelCache.put(packageName, resolved)
        return resolved
    }
}
