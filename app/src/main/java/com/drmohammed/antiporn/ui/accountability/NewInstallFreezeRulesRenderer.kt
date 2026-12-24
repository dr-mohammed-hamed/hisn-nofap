package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.ItemFreezeAppRowBinding
import com.drmohammed.antiporn.databinding.ItemFreezeCategoryRowBinding
import com.google.android.material.card.MaterialCardView

internal object NewInstallFreezeRulesRenderer {

    fun applyModeCardStyle(
        context: Context,
        card: MaterialCardView,
        checkView: ImageView,
        selected: Boolean
    ) {
        val strokeAttr = if (selected) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOutlineVariant
        }
        val bgAttr = if (selected) {
            com.google.android.material.R.attr.colorPrimaryContainer
        } else {
            com.google.android.material.R.attr.colorSurfaceContainerLow
        }
        card.strokeColor = resolveThemeColor(context, strokeAttr)
        card.strokeWidth = dpToPx(context, if (selected) 2 else 1)
        card.setCardBackgroundColor(resolveThemeColor(context, bgAttr))
        checkView.visibility = if (selected) View.VISIBLE else View.INVISIBLE
    }

    fun renderCategories(
        inflater: LayoutInflater,
        container: LinearLayout,
        smartVpnEnabled: Boolean,
        selectedCategories: MutableSet<String>,
        onPreviewClick: (categoryId: String) -> Unit,
        onSelectionChanged: () -> Unit
    ) {
        container.removeAllViews()
        val ctx = container.context
        val visibleSpecs = NewInstallFreezeCatalog.CATEGORIES.filterNot {
            smartVpnEnabled && it.id == NewInstallFreezeCatalog.CAT_VPN
        }
        for ((index, spec) in visibleSpecs.withIndex()) {
            val rowBinding = ItemFreezeCategoryRowBinding.inflate(inflater, container, false)
            val previewCount = NewInstallFreezeCatalog.getCategoryPreviewApps(spec.id).size
            val title = ctx.getString(spec.titleRes)
            val subtitle = ctx.getString(spec.subtitleRes)
            rowBinding.tvCategoryTitle.text = title
            rowBinding.tvCategorySubtitle.text = subtitle
            rowBinding.btnCategoryPreview.text = ctx.getString(R.string.freeze_category_preview_btn, previewCount)
            rowBinding.btnCategoryPreview.setOnClickListener { onPreviewClick(spec.id) }
            rowBinding.switchCategory.isChecked = spec.id in selectedCategories
            rowBinding.switchCategory.contentDescription = "$title. $subtitle"
            rowBinding.switchCategory.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedCategories.add(spec.id) else selectedCategories.remove(spec.id)
                onSelectionChanged()
            }
            rowBinding.dividerCategory.isVisible = index < visibleSpecs.lastIndex
            container.addView(rowBinding.root)
        }
    }

    fun renderCustomPackages(
        inflater: LayoutInflater,
        container: LinearLayout,
        customPackages: Set<String>,
        installedPackageSet: Set<String>,
        isRemoteMode: Boolean,
        resolveDisplayName: (String) -> String,
        onRequestMetadata: (String) -> Unit,
        onRemoveClick: (String) -> Unit
    ) {
        container.removeAllViews()
        val ctx = container.context
        val installedBadge = ctx.getString(R.string.freeze_badge_installed)
        for (pkg in customPackages.sorted()) {
            val rowBinding = ItemFreezeAppRowBinding.inflate(inflater, container, false)
            val displayName = resolveDisplayName(pkg)
            val isInstalled = pkg in installedPackageSet
            rowBinding.tvAppName.text = displayName
            rowBinding.tvAppPackage.text = pkg
            rowBinding.tvAppBadge.isVisible = isInstalled
            rowBinding.tvAppBadge.text = installedBadge
            AppIconResolver.loadIcon(rowBinding.ivAppIcon, pkg, displayName, isLocalMode = !isRemoteMode && isInstalled)
            rowBinding.btnRemoveApp.isVisible = true
            rowBinding.btnRemoveApp.setOnClickListener { onRemoveClick(pkg) }
            if (!isInstalled && displayName.equals(pkg, ignoreCase = true)) {
                onRequestMetadata(pkg)
            }
            container.addView(rowBinding.root)
        }
    }

    fun buildLiveSummaryText(
        context: Context,
        mode: NewInstallFreezeMode,
        selectedCategories: Set<String>,
        vpnSmartEnabled: Boolean,
        browsersSmartEnabled: Boolean,
        customPackagesCount: Int
    ): String = when (mode) {
        NewInstallFreezeMode.OFF -> context.getString(R.string.freeze_live_summary_off)
        NewInstallFreezeMode.ALL -> context.getString(R.string.freeze_live_summary_all)
        NewInstallFreezeMode.CUSTOM -> {
            val effectiveCategories = if (vpnSmartEnabled) {
                selectedCategories.filterNot { it == NewInstallFreezeCatalog.CAT_VPN }
            } else {
                selectedCategories
            }
            val parts = buildList {
                if (effectiveCategories.isNotEmpty()) {
                    val uniqueCount = effectiveCategories
                        .flatMap { NewInstallFreezeCatalog.getCategoryPreviewApps(it) }
                        .map { it.packageName }
                        .toSet()
                        .size
                    add(context.getString(R.string.freeze_summary_part_categories, effectiveCategories.size, uniqueCount))
                }
                if (vpnSmartEnabled) add(context.getString(R.string.freeze_summary_part_smart_vpn))
                if (browsersSmartEnabled) add(context.getString(R.string.freeze_summary_part_smart_browsers))
                if (customPackagesCount > 0) add(context.getString(R.string.freeze_summary_part_custom_apps, customPackagesCount))
            }
            if (parts.isEmpty()) {
                context.getString(R.string.freeze_live_summary_custom_empty)
            } else {
                context.getString(R.string.freeze_live_summary_custom_prefix, parts.joinToString(" • "))
            }
        }
    }

    private fun resolveThemeColor(context: Context, @AttrRes attrRes: Int): Int =
        TypedValue().also { context.theme.resolveAttribute(attrRes, it, true) }.data

    private fun dpToPx(context: Context, dp: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), context.resources.displayMetrics).toInt()
}
