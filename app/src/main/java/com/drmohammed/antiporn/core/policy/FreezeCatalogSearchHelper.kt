package com.drmohammed.antiporn.core.policy

import java.util.Locale

/**
 * Merges static fallback catalog entries with the active signed [FreezeCatalogStore] catalog
 * and performs Arabic/English alias-aware search.
 */
internal object FreezeCatalogSearchHelper {

    private data class CatalogSnapshot(
        val activeCatalog: CompiledFreezeCatalog?,
        val popularExtraCount: Int,
        val merged: List<CatalogAppEntry>
    )

    private val ARABIC_DIACRITICS_REGEX = Regex("[\\u064B-\\u065F\\u0670]")

    @Volatile
    private var cachedSnapshot: CatalogSnapshot? = null

    fun effectiveSearchableCatalog(popularExtraApps: List<CatalogAppEntry>): List<CatalogAppEntry> {
        val active = FreezeCatalogStore.activeCatalog()
        val cached = cachedSnapshot
        if (cached != null && cached.activeCatalog === active && cached.popularExtraCount == popularExtraApps.size) {
            return cached.merged
        }
        val seen = LinkedHashMap<String, CatalogAppEntry>()
        for (rule in AppPolicyRegistry.RULES) {
            if (!rule.isWildcard && rule.highRiskCategory != null) {
                val pkg = rule.pattern.lowercase(Locale.ROOT)
                seen[pkg] = CatalogAppEntry(
                    packageName = pkg,
                    displayName = rule.description,
                    categoryId = mapRegistryCategoryToId(rule.highRiskCategory)
                )
            }
        }
        for (entry in popularExtraApps) {
            seen.putIfAbsent(entry.packageName.lowercase(Locale.ROOT), entry)
        }
        val activeEntries = active?.entries.orEmpty()
        for (remote in activeEntries) {
            val pkg = remote.packageName.lowercase(Locale.ROOT)
            val existing = seen[pkg]
            seen[pkg] = CatalogAppEntry(
                packageName = pkg,
                displayName = remote.displayName.ifBlank { existing?.displayName ?: pkg },
                categoryId = remote.categoryId ?: existing?.categoryId,
                nameAr = remote.nameAr ?: existing?.nameAr,
                aliases = if (remote.aliases.isNotEmpty()) remote.aliases else existing?.aliases.orEmpty(),
                reasonShort = remote.reasonShort ?: existing?.reasonShort,
                reasonShortEn = remote.reasonShortEn ?: existing?.reasonShortEn
            )
        }
        val merged = seen.values.sortedBy { it.displayName.lowercase(Locale.ROOT) }
        cachedSnapshot = CatalogSnapshot(active, popularExtraApps.size, merged)
        return merged
    }

    fun search(entries: List<CatalogAppEntry>, query: String, limit: Int): List<CatalogAppEntry> {
        val q = normalizeSearchText(query)
        if (q.isEmpty()) return entries.take(limit)
        return entries
            .filter { entry ->
                normalizeSearchText(entry.displayName).contains(q) ||
                    entry.packageName.lowercase(Locale.ROOT).contains(q) ||
                    (entry.nameAr != null && normalizeSearchText(entry.nameAr).contains(q)) ||
                    entry.aliases.any { alias -> normalizeSearchText(alias).contains(q) }
            }
            .take(limit)
    }

    fun normalizeSearchText(raw: String): String {
        val stripped = raw.trim().lowercase(Locale.ROOT).replace(ARABIC_DIACRITICS_REGEX, "")
        return stripped
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace(" ", "")
    }

    fun mapRegistryCategoryToId(registryCategory: String): String? = when (registryCategory) {
        AppPolicyRegistry.CATEGORY_PROXY_BROWSER -> NewInstallFreezeCatalog.CAT_PROXY_BROWSERS
        AppPolicyRegistry.CATEGORY_TELEGRAM -> NewInstallFreezeCatalog.CAT_TELEGRAM
        AppPolicyRegistry.CATEGORY_TIKTOK -> NewInstallFreezeCatalog.CAT_TIKTOK
        AppPolicyRegistry.CATEGORY_OPEN_SOCIAL -> NewInstallFreezeCatalog.CAT_OPEN_SOCIAL
        AppPolicyRegistry.CATEGORY_RANDOM_CHAT -> NewInstallFreezeCatalog.CAT_RANDOM_CHAT
        AppPolicyRegistry.CATEGORY_LOCAL_ADB -> NewInstallFreezeCatalog.CAT_LOCAL_ADB
        else -> null
    }
}
