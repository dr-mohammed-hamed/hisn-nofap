package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.FreezeCategorySpec
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import com.drmohammed.antiporn.databinding.ItemFreezeAppRowBinding
import com.drmohammed.antiporn.databinding.ItemFreezeCategoryRowBinding
import java.util.Locale

internal object NewInstallFreezeRulesRenderer {

    private val SOCIAL_CATEGORY_IDS = listOf(
        NewInstallFreezeCatalog.CAT_TELEGRAM,
        NewInstallFreezeCatalog.CAT_TIKTOK,
        NewInstallFreezeCatalog.CAT_OPEN_SOCIAL
    )
    private val ADVANCED_CATEGORY_IDS = listOf(NewInstallFreezeCatalog.CAT_LOCAL_ADB)

    fun renderGroupedCategories(
        inflater: LayoutInflater,
        essentialContainer: LinearLayout,
        socialContainer: LinearLayout,
        advancedContainer: LinearLayout,
        smartVpnEnabled: Boolean,
        selectedCategories: MutableSet<String>,
        excludedPackages: Set<String>,
        onPreviewClick: (categoryId: String) -> Unit,
        onSelectionChanged: () -> Unit
    ) {
        val byId = NewInstallFreezeCatalog.CATEGORIES.associateBy { it.id }
        val essentialIds = buildList {
            add(NewInstallFreezeCatalog.CAT_ADULT_DATING)
            add(NewInstallFreezeCatalog.CAT_RANDOM_CHAT)
            add(NewInstallFreezeCatalog.CAT_HIGH_RISK_PLATFORMS)
            add(NewInstallFreezeCatalog.CAT_PROXY_BROWSERS)
            if (!smartVpnEnabled) add(NewInstallFreezeCatalog.CAT_VPN)
        }
        renderCategories(inflater, essentialContainer, essentialIds.mapNotNull { byId[it] }, selectedCategories, excludedPackages, onPreviewClick, onSelectionChanged)
        renderCategories(inflater, socialContainer, SOCIAL_CATEGORY_IDS.mapNotNull { byId[it] }, selectedCategories, excludedPackages, onPreviewClick, onSelectionChanged)
        renderCategories(inflater, advancedContainer, ADVANCED_CATEGORY_IDS.mapNotNull { byId[it] }, selectedCategories, excludedPackages, onPreviewClick, onSelectionChanged)
    }

    fun isRecommendedPackFullyApplied(
        vpnSmartEnabled: Boolean,
        browsersSmartEnabled: Boolean,
        selectedCategories: Set<String>
    ): Boolean = vpnSmartEnabled &&
        browsersSmartEnabled &&
        com.drmohammed.antiporn.core.model.DevicePolicyBundle.DEFAULT_AUTO_FREEZE_CATEGORIES.all { it in selectedCategories }

    fun countActiveBlockedApps(
        selectedCategories: Set<String>,
        customPackages: Set<String>,
        vpnSmartEnabled: Boolean,
        browsersSmartEnabled: Boolean,
        excludedPackages: Set<String>
    ): Int = NewInstallFreezeCatalog.resolveUnifiedBlockedApps(
        frozenCategories = selectedCategories,
        customPackages = customPackages,
        freezeVpnApps = vpnSmartEnabled,
        freezeUnmanagedBrowsers = browsersSmartEnabled,
        excludedPackages = excludedPackages
    ).apps.size

    fun renderCategories(
        inflater: LayoutInflater,
        container: LinearLayout,
        specs: List<FreezeCategorySpec>,
        selectedCategories: MutableSet<String>,
        excludedPackages: Set<String>,
        onPreviewClick: (categoryId: String) -> Unit,
        onSelectionChanged: () -> Unit
    ) {
        container.removeAllViews()
        val ctx = container.context
        val normExcluded = excludedPackages.map { it.trim().lowercase(Locale.ROOT) }.toSet()
        for ((index, spec) in specs.withIndex()) {
            val rowBinding = ItemFreezeCategoryRowBinding.inflate(inflater, container, false)
            val previewApps = NewInstallFreezeCatalog.getCategoryPreviewApps(spec.id)
            val previewCount = previewApps.size
            val excludedInCategory = previewApps.count { it.packageName.lowercase(Locale.ROOT) in normExcluded }
            val title = ctx.getString(spec.titleRes)
            val subtitle = ctx.getString(spec.subtitleRes)
            rowBinding.tvCategoryTitle.text = title
            rowBinding.tvCategorySubtitle.text = subtitle
            rowBinding.btnCategoryPreview.text = if (excludedInCategory > 0) {
                ctx.getString(R.string.freeze_cat_preview_with_excluded, previewCount, excludedInCategory)
            } else {
                ctx.getString(R.string.freeze_category_preview_btn, previewCount)
            }
            rowBinding.btnCategoryPreview.setOnClickListener { onPreviewClick(spec.id) }
            rowBinding.switchCategory.isChecked = spec.id in selectedCategories
            rowBinding.switchCategory.contentDescription = "$title. $subtitle"
            rowBinding.switchCategory.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedCategories.add(spec.id) else selectedCategories.remove(spec.id)
                onSelectionChanged()
            }
            rowBinding.dividerCategory.isVisible = index < specs.lastIndex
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
        val isArabic = ctx.resources.configuration.locales.get(0)?.language?.startsWith("ar", ignoreCase = true) ?: true
        val installedBadge = ctx.getString(R.string.freeze_badge_installed)
        val entryByPkg = NewInstallFreezeCatalog.effectiveSearchableCatalog()
            .associateBy { it.packageName.lowercase(Locale.ROOT) }
        for (pkg in customPackages.sorted()) {
            val rowBinding = ItemFreezeAppRowBinding.inflate(inflater, container, false)
            val displayName = resolveDisplayName(pkg)
            val isInstalled = pkg in installedPackageSet
            val entry = entryByPkg[pkg.lowercase(Locale.ROOT)]
            val reason = (if (isArabic) entry?.reasonShort else entry?.reasonShortEn)?.takeIf { it.isNotBlank() }
            rowBinding.tvAppName.text = displayName
            rowBinding.tvAppPackage.text = reason ?: pkg
            rowBinding.tvAppPackage.textDirection = if (reason != null) {
                View.TEXT_DIRECTION_FIRST_STRONG
            } else {
                View.TEXT_DIRECTION_LTR
            }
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
        customPackagesCount: Int,
        excludedPackages: Set<String> = emptySet()
    ): String = when (mode) {
        NewInstallFreezeMode.OFF -> context.getString(R.string.freeze_live_summary_off)
        NewInstallFreezeMode.ALL -> context.getString(R.string.freeze_live_summary_all)
        NewInstallFreezeMode.CUSTOM -> {
            val normExcluded = excludedPackages.map { it.trim().lowercase(Locale.ROOT) }.toSet()
            val effectiveCategories = if (vpnSmartEnabled) {
                selectedCategories.filterNot { it == NewInstallFreezeCatalog.CAT_VPN }
            } else {
                selectedCategories
            }
            val parts = buildList {
                if (effectiveCategories.isNotEmpty()) {
                    val uniqueCount = effectiveCategories
                        .flatMap { NewInstallFreezeCatalog.getCategoryPreviewApps(it) }
                        .map { it.packageName.lowercase(Locale.ROOT) }
                        .filterNot { it in normExcluded }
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
                parts.joinToString(" • ")
            }
        }
    }
}
