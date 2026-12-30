package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.policy.BlockedAppSource
import com.drmohammed.antiporn.core.policy.CatalogAppEntry
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog
import java.util.Locale

internal data class FreezePreviewBuildOutput(
    val rows: List<FreezePreviewRow>,
    val title: String,
    val subtitle: String,
    val smartLabels: List<String>
)

internal object FreezeAppsPreviewRowBuilder {

    fun build(
        context: Context,
        isUnifiedMode: Boolean,
        isRemoteMode: Boolean,
        categoryId: String,
        baseConfig: NewInstallFreezeConfig,
        customPackages: Set<String>,
        excludedPackages: Set<String>,
        installedSet: Set<String>,
        displayNameOverrides: Map<String, String>
    ): FreezePreviewBuildOutput {
        val isArabic = context.resources.configuration.locales.get(0)?.language?.startsWith("ar", ignoreCase = true) ?: true
        val installedBadge = context.getString(R.string.freeze_badge_installed)
        val excludedBadge = context.getString(R.string.freeze_badge_excluded)
        val customBadge = context.getString(R.string.freeze_badge_custom)
        val catalogByPkg = NewInstallFreezeCatalog.effectiveSearchableCatalog()
            .associateBy { it.packageName.lowercase(Locale.ROOT) }

        if (isUnifiedMode) {
            val resolution = NewInstallFreezeCatalog.resolveUnifiedBlockedApps(
                frozenCategories = baseConfig.frozenCategories,
                customPackages = customPackages,
                freezeVpnApps = baseConfig.freezeVpnApps,
                freezeUnmanagedBrowsers = baseConfig.freezeUnmanagedBrowsers,
                displayNameOverrides = displayNameOverrides,
                excludedPackages = excludedPackages
            )
            val smartLabels = buildList {
                if (resolution.freezeVpnApps) add(context.getString(R.string.freeze_smart_vpn_apps))
                if (resolution.freezeUnmanagedBrowsers) add(context.getString(R.string.freeze_smart_unmanaged_browsers))
            }
            val categoryTitleById = NewInstallFreezeCatalog.CATEGORIES.associate { spec ->
                spec.id to context.getString(spec.titleRes)
            }
            val activeRows = resolution.apps.map { item ->
                val isInstalled = item.packageName in installedSet
                val entry = catalogByPkg[item.packageName]
                val displayName = resolveEntryLabel(item.displayName, entry, item.packageName, isArabic)
                val subtitle = resolveSubtitle(item.packageName, item.reasonShort, item.reasonShortEn, isArabic)
                val badge = when {
                    isInstalled -> installedBadge
                    item.source == BlockedAppSource.CUSTOM -> customBadge
                    else -> item.categoryIds.firstOrNull()?.let { categoryTitleById[it] }
                }
                FreezePreviewRow(
                    packageName = item.packageName,
                    displayName = displayName,
                    subtitleText = subtitle,
                    badgeText = badge,
                    isInstalled = isInstalled,
                    isCustom = item.source == BlockedAppSource.CUSTOM,
                    isAlsoCustom = item.isAlsoCustom,
                    isExcluded = false,
                    isRemoteMode = isRemoteMode,
                    searchTerms = buildSearchTerms(item.packageName, displayName, entry, subtitle, badge)
                )
            }
            val excludedRows = resolution.excludedApps.map { item ->
                val isInstalled = item.packageName in installedSet
                val entry = catalogByPkg[item.packageName]
                val displayName = resolveEntryLabel(item.displayName, entry, item.packageName, isArabic)
                val subtitle = resolveSubtitle(item.packageName, item.reasonShort, item.reasonShortEn, isArabic)
                FreezePreviewRow(
                    packageName = item.packageName,
                    displayName = displayName,
                    subtitleText = subtitle,
                    badgeText = excludedBadge,
                    isInstalled = isInstalled,
                    isCustom = false,
                    isAlsoCustom = false,
                    isExcluded = true,
                    isRemoteMode = isRemoteMode,
                    searchTerms = buildSearchTerms(item.packageName, displayName, entry, subtitle, excludedBadge)
                )
            }
            return FreezePreviewBuildOutput(
                rows = activeRows + excludedRows,
                title = context.getString(R.string.freeze_active_list_title),
                subtitle = context.getString(R.string.freeze_active_list_subtitle),
                smartLabels = smartLabels
            )
        }

        val spec = NewInstallFreezeCatalog.CATEGORIES.firstOrNull { it.id == categoryId }
        val categoryTitle = spec?.let { context.getString(it.titleRes) } ?: categoryId
        val rows = NewInstallFreezeCatalog.getCategoryPreviewApps(categoryId).map { entry ->
            val pkg = entry.packageName.lowercase(Locale.ROOT)
            val isInstalled = pkg in installedSet
            val isAlsoCustom = pkg in customPackages
            val isExcluded = !isAlsoCustom && pkg in excludedPackages
            val displayName = resolveEntryLabel(entry.displayName, entry, pkg, isArabic)
            val subtitle = resolveSubtitle(pkg, entry.reasonShort, entry.reasonShortEn, isArabic)
            val badge = when {
                isExcluded -> excludedBadge
                isInstalled -> installedBadge
                isAlsoCustom -> customBadge
                else -> null
            }
            FreezePreviewRow(
                packageName = pkg,
                displayName = displayName,
                subtitleText = subtitle,
                badgeText = badge,
                isInstalled = isInstalled,
                isCustom = false,
                isAlsoCustom = isAlsoCustom,
                isExcluded = isExcluded,
                isRemoteMode = isRemoteMode,
                searchTerms = buildSearchTerms(pkg, displayName, entry, subtitle, badge)
            )
        }
        return FreezePreviewBuildOutput(
            rows = rows,
            title = context.getString(R.string.freeze_category_preview_title, categoryTitle),
            subtitle = spec?.let { context.getString(it.subtitleRes) }.orEmpty(),
            smartLabels = emptyList()
        )
    }

    private fun resolveSubtitle(
        pkg: String,
        reasonShort: String?,
        reasonShortEn: String?,
        isArabic: Boolean
    ): String {
        val localized = if (isArabic) reasonShort else reasonShortEn
        return localized?.takeIf { it.isNotBlank() } ?: pkg
    }

    private fun resolveEntryLabel(
        fallbackName: String,
        entry: CatalogAppEntry?,
        pkg: String,
        isArabic: Boolean
    ): String {
        val localized = if (isArabic) entry?.nameAr?.takeIf { it.isNotBlank() } else null
        return localized ?: fallbackName.ifBlank { pkg }
    }

    private fun buildSearchTerms(
        pkg: String,
        displayName: String,
        entry: CatalogAppEntry?,
        subtitle: String,
        badge: String?
    ): String = buildString {
        append(displayName).append(' ').append(pkg).append(' ').append(subtitle)
        if (!badge.isNullOrBlank()) append(' ').append(badge)
        if (entry != null) {
            if (!entry.nameAr.isNullOrBlank()) append(' ').append(entry.nameAr)
            for (alias in entry.aliases) {
                append(' ').append(alias)
            }
        }
    }
}
