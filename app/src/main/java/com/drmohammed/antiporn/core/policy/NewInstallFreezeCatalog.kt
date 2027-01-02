package com.drmohammed.antiporn.core.policy

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import java.util.Locale

data class FreezeCategorySpec(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val packages: Set<String>
)

data class CatalogAppEntry(
    val packageName: String,
    val displayName: String,
    val categoryId: String? = null,
    val nameAr: String? = null,
    val aliases: List<String> = emptyList(),
    val reasonShort: String? = null,
    val reasonShortEn: String? = null
)

enum class BlockedAppSource {
    CATEGORY,
    CUSTOM
}

data class UnifiedBlockedAppItem(
    val packageName: String,
    val displayName: String,
    val source: BlockedAppSource,
    val categoryIds: Set<String> = emptySet(),
    val isExcluded: Boolean = false,
    val reasonShort: String? = null,
    val reasonShortEn: String? = null,
    val isAlsoCustom: Boolean = false
)

data class UnifiedFreezeResolution(
    val freezeVpnApps: Boolean,
    val freezeUnmanagedBrowsers: Boolean,
    val apps: List<UnifiedBlockedAppItem>,
    val excludedApps: List<UnifiedBlockedAppItem> = emptyList()
)

object NewInstallFreezeCatalog {

    const val CAT_PROXY_BROWSERS = "proxy_browsers"
    const val CAT_ADULT_DATING = "adult_dating"
    const val CAT_VPN = "vpn"
    const val CAT_TELEGRAM = "telegram"
    const val CAT_TIKTOK = "tiktok"
    const val CAT_OPEN_SOCIAL = "open_social"
    const val CAT_RANDOM_CHAT = "random_chat"
    const val CAT_LOCAL_ADB = "local_adb"
    const val CAT_HIGH_RISK_PLATFORMS = "high_risk_platforms"

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val PLAY_STORE_ID_REGEX = Regex("[?&]id=([a-zA-Z0-9_.]+)")
    private val PLAY_STORE_URL_ID_REGEX = Regex(
        """(?:^|\s)https?://play\.google\.com/store/apps/details\?(?:[^\s#]*&)?id=([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+)(?=[&#\s]|$)""",
        RegexOption.IGNORE_CASE
    )

    private fun registryPackages(category: String): Set<String> =
        AppPolicyRegistry.RULES
            .asSequence()
            .filter { !it.isWildcard && it.highRiskCategory == category }
            .map { it.pattern.lowercase(Locale.ROOT) }
            .toSet()

    val DATING_AND_18_PLUS_PACKAGES: Set<String> = setOf(
        "com.tinder", "com.bumble.app", "co.hinge.app", "com.badoo.mobile",
        "com.grindrapp.android", "com.okcupid.okcupid", "com.p1.mobile.putong",
        "com.litatom.app", "com.myyearbook.m", "com.skout.android",
        "com.pof.android", "com.ftw_and_co.happn"
    )

    val KNOWN_VPN_PACKAGES: Set<String> = setOf(
        "ch.protonvpn.android", "com.nordvpn.android", "com.expressvpn.vpn",
        "com.surfshark.vpnclient.android", "com.cloudflare.onedotonedotonedotone",
        "com.psiphon3", "com.psiphon3.subscription", "com.jrzheng.supervpnfree",
        "com.fast.free.unblock.thunder.vpn", "free.vpn.unblock.proxy.turbovpn",
        "org.torproject.android", "com.windscribe.vpn",
        "com.fast.free.unblock.secure.vpn", "com.security.xvpn.z35kb"
    )

    /**
     * Standalone high-risk / frequently abused content-sharing platforms.
     * Add newly reported package IDs here as single lines.
     */
    val HIGH_RISK_PLATFORM_PACKAGES: Set<String> = setOf(
        "com.dubox.drive",
        "com.terabox.android",
        "com.terabox.drive",
        "com.linkbox.plus.android",
        "com.linkbox.app",
        "iplayer.and.new.com",
        "iplayer.link.mdisk.terabox.com",
        "com.lite.tera.iplayerbox",
        "com.vibecast.vistata"
    )

    val CATEGORIES: List<FreezeCategorySpec> by lazy {
        listOf(
            FreezeCategorySpec(CAT_ADULT_DATING, R.string.freeze_cat_adult_dating_title, R.string.freeze_cat_adult_dating_desc, DATING_AND_18_PLUS_PACKAGES),
            FreezeCategorySpec(CAT_PROXY_BROWSERS, R.string.freeze_cat_proxy_browsers_title, R.string.freeze_cat_proxy_browsers_desc, registryPackages(AppPolicyRegistry.CATEGORY_PROXY_BROWSER)),
            FreezeCategorySpec(CAT_VPN, R.string.freeze_cat_vpn_title, R.string.freeze_cat_vpn_desc, KNOWN_VPN_PACKAGES),
            FreezeCategorySpec(CAT_TELEGRAM, R.string.freeze_cat_telegram_title, R.string.freeze_cat_telegram_desc, registryPackages(AppPolicyRegistry.CATEGORY_TELEGRAM)),
            FreezeCategorySpec(CAT_TIKTOK, R.string.freeze_cat_tiktok_title, R.string.freeze_cat_tiktok_desc, registryPackages(AppPolicyRegistry.CATEGORY_TIKTOK)),
            FreezeCategorySpec(CAT_OPEN_SOCIAL, R.string.freeze_cat_open_social_title, R.string.freeze_cat_open_social_desc, registryPackages(AppPolicyRegistry.CATEGORY_OPEN_SOCIAL)),
            FreezeCategorySpec(CAT_RANDOM_CHAT, R.string.freeze_cat_random_chat_title, R.string.freeze_cat_random_chat_desc, registryPackages(AppPolicyRegistry.CATEGORY_RANDOM_CHAT)),
            FreezeCategorySpec(CAT_LOCAL_ADB, R.string.freeze_cat_local_adb_title, R.string.freeze_cat_local_adb_desc, registryPackages(AppPolicyRegistry.CATEGORY_LOCAL_ADB)),
            FreezeCategorySpec(CAT_HIGH_RISK_PLATFORMS, R.string.freeze_cat_high_risk_platforms_title, R.string.freeze_cat_high_risk_platforms_desc, HIGH_RISK_PLATFORM_PACKAGES)
        )
    }

    private val CATEGORY_BY_ID: Map<String, FreezeCategorySpec> by lazy {
        CATEGORIES.associateBy { it.id }
    }

    val POPULAR_EXTRA_APPS: List<CatalogAppEntry> = listOf(
        CatalogAppEntry("com.instagram.android", "Instagram"),
        CatalogAppEntry("com.snapchat.android", "Snapchat"),
        CatalogAppEntry("com.facebook.katana", "Facebook"),
        CatalogAppEntry("com.facebook.lite", "Facebook Lite"),
        CatalogAppEntry("com.discord", "Discord"),
        CatalogAppEntry("tv.twitch.android.app", "Twitch"),
        CatalogAppEntry("com.pinterest", "Pinterest"),
        CatalogAppEntry("com.google.android.youtube", "YouTube"),
        CatalogAppEntry("com.tinder", "Tinder", CAT_ADULT_DATING),
        CatalogAppEntry("com.bumble.app", "Bumble", CAT_ADULT_DATING),
        CatalogAppEntry("co.hinge.app", "Hinge", CAT_ADULT_DATING),
        CatalogAppEntry("com.badoo.mobile", "Badoo", CAT_ADULT_DATING),
        CatalogAppEntry("com.grindrapp.android", "Grindr", CAT_ADULT_DATING),
        CatalogAppEntry("com.okcupid.okcupid", "OkCupid", CAT_ADULT_DATING),
        CatalogAppEntry("com.p1.mobile.putong", "Tantan", CAT_ADULT_DATING),
        CatalogAppEntry("com.litatom.app", "Litmatch", CAT_ADULT_DATING),
        CatalogAppEntry("com.myyearbook.m", "MeetMe", CAT_ADULT_DATING),
        CatalogAppEntry("com.skout.android", "Skout", CAT_ADULT_DATING),
        CatalogAppEntry("com.pof.android", "Plenty of Fish (POF)", CAT_ADULT_DATING),
        CatalogAppEntry("com.ftw_and_co.happn", "Happn", CAT_ADULT_DATING),
        CatalogAppEntry("ch.protonvpn.android", "Proton VPN", CAT_VPN),
        CatalogAppEntry("com.nordvpn.android", "NordVPN", CAT_VPN),
        CatalogAppEntry("com.expressvpn.vpn", "ExpressVPN", CAT_VPN),
        CatalogAppEntry("com.surfshark.vpnclient.android", "Surfshark VPN", CAT_VPN),
        CatalogAppEntry("com.cloudflare.onedotonedotonedotone", "1.1.1.1 + WARP", CAT_VPN),
        CatalogAppEntry("com.psiphon3", "Psiphon", CAT_VPN),
        CatalogAppEntry("com.psiphon3.subscription", "Psiphon Pro", CAT_VPN),
        CatalogAppEntry("com.jrzheng.supervpnfree", "SuperVPN", CAT_VPN),
        CatalogAppEntry("com.fast.free.unblock.thunder.vpn", "Thunder VPN", CAT_VPN),
        CatalogAppEntry("free.vpn.unblock.proxy.turbovpn", "Turbo VPN", CAT_VPN),
        CatalogAppEntry("org.torproject.android", "Orbot", CAT_VPN),
        CatalogAppEntry("com.windscribe.vpn", "Windscribe VPN", CAT_VPN),
        CatalogAppEntry("com.fast.free.unblock.secure.vpn", "Secure VPN", CAT_VPN),
        CatalogAppEntry("com.security.xvpn.z35kb", "X-VPN", CAT_VPN),
        // Social & Messaging
        CatalogAppEntry("com.twitter.android", "X (Twitter)"),
        CatalogAppEntry("com.reddit.frontpage", "Reddit"),
        CatalogAppEntry("com.tumblr", "Tumblr"),
        CatalogAppEntry("com.whatsapp", "WhatsApp"),
        CatalogAppEntry("com.whatsapp.w4b", "WhatsApp Business"),
        CatalogAppEntry("org.telegram.messenger", "Telegram", CAT_TELEGRAM),
        CatalogAppEntry("org.telegram.messenger.web", "Telegram Direct", CAT_TELEGRAM),
        CatalogAppEntry("com.zhiliaoapp.musically", "TikTok", CAT_TIKTOK),
        CatalogAppEntry("com.ss.android.ugc.trill", "TikTok Asia", CAT_TIKTOK),
        CatalogAppEntry("com.instagram.barcelona", "Threads"),
        CatalogAppEntry("com.vkontakte.android", "VK"),
        CatalogAppEntry("com.kik.android", "Kik", CAT_RANDOM_CHAT),
        CatalogAppEntry("com.viber.voip", "Viber"),
        CatalogAppEntry("com.imo.android.imoim", "imo"),
        CatalogAppEntry("com.bigo.live", "Bigo Live"),
        CatalogAppEntry("com.kwai.video", "Kwai"),
        CatalogAppEntry("com.dubox.drive", "TeraBox", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.terabox.android", "TeraBox", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.terabox.drive", "TeraBox Drive", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.linkbox.plus.android", "TeleDisk (LinkBox / TeleBox)", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.linkbox.app", "LinkBox (Legacy)", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("iplayer.and.new.com", "lPlayer - Offline Video Player", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("iplayer.link.mdisk.terabox.com", "iPlayer (MDisk / TeraBox)", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.lite.tera.iplayerbox", "iPlayer Lite", CAT_HIGH_RISK_PLATFORMS),
        CatalogAppEntry("com.vibecast.vistata", "Lplayer-VistaWave", CAT_HIGH_RISK_PLATFORMS),
        // Browsers
        CatalogAppEntry("com.opera.browser", "Opera", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.opera.mini.native", "Opera Mini", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.opera.gx", "Opera GX", CAT_PROXY_BROWSERS),
        CatalogAppEntry("org.mozilla.firefox", "Firefox", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.brave.browser", "Brave"),
        CatalogAppEntry("com.duckduckgo.mobile.android", "DuckDuckGo", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.UCMobile.intl", "UC Browser", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.yandex.browser", "Yandex Browser", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.kiwibrowser.browser", "Kiwi Browser", CAT_PROXY_BROWSERS),
        CatalogAppEntry("com.microsoft.emmx", "Microsoft Edge"),
        CatalogAppEntry("com.sec.android.app.sbrowser", "Samsung Internet"),
        CatalogAppEntry("org.torproject.torbrowser", "Tor Browser", CAT_PROXY_BROWSERS),
        // Streaming & Gaming
        CatalogAppEntry("com.netflix.mediaclient", "Netflix"),
        CatalogAppEntry("com.amazon.avod.thirdpartyclient", "Prime Video"),
        CatalogAppEntry("com.disney.disneyplus", "Disney+"),
        CatalogAppEntry("com.roblox.client", "Roblox"),
        CatalogAppEntry("com.tencent.ig", "PUBG Mobile"),
        CatalogAppEntry("com.dts.freefireth", "Free Fire"),
        CatalogAppEntry("com.supercell.clashroyale", "Clash Royale"),
        CatalogAppEntry("com.supercell.clashofclans", "Clash of Clans"),
        CatalogAppEntry("com.mobile.legends", "Mobile Legends")
    )

    val SEARCHABLE_CATALOG: List<CatalogAppEntry>
        get() = effectiveSearchableCatalog()

    fun effectiveSearchableCatalog(): List<CatalogAppEntry> =
        FreezeCatalogSearchHelper.effectiveSearchableCatalog(POPULAR_EXTRA_APPS)

    fun effectiveCategoryPackages(categoryId: String): Set<String> {
        val normalizedCat = categoryId.trim().lowercase(Locale.ROOT)
        val staticSet = CATEGORY_BY_ID[normalizedCat]?.packages.orEmpty()
        val remoteSet = FreezeCatalogStore.activeCatalog()?.packagesByCategory?.get(normalizedCat).orEmpty()
        return if (remoteSet.isEmpty()) staticSet else staticSet + remoteSet
    }

    fun matchesCategory(packageName: String, categoryId: String): Boolean {
        val normalizedPkg = packageName.trim().lowercase(Locale.ROOT)
        val normalizedCat = categoryId.trim().lowercase(Locale.ROOT)
        if (effectiveCategoryPackages(normalizedCat).contains(normalizedPkg)) {
            return true
        }
        return AppPolicyRegistry.RULES.any { rule ->
            rule.isWildcard &&
                rule.highRiskCategory != null &&
                FreezeCatalogSearchHelper.mapRegistryCategoryToId(rule.highRiskCategory) == normalizedCat &&
                rule.matches(normalizedPkg)
        }
    }

    fun matchesAnyCategory(packageName: String, categoryIds: Set<String>): Boolean {
        if (categoryIds.isEmpty()) return false
        return categoryIds.any { id -> matchesCategory(packageName, id) }
    }

    /**
     * Parses either a raw Android package name (e.g., "com.instagram.android")
     * or a Google Play Store URL (e.g., "https://play.google.com/store/apps/details?id=com.instagram.android&hl=en").
     * Returns normalized lowercase package name, or null if invalid.
     */
    fun parsePackageInput(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val extracted = PLAY_STORE_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1) ?: trimmed
        val candidate = extracted.trim()
        return if (PACKAGE_NAME_REGEX.matches(candidate)) candidate.lowercase(Locale.ROOT) else null
    }

    /**
     * Strictly extracts a valid Android package name from a Google Play Store URL
     * embedded in shared text (e.g., Android ACTION_SEND Share Sheet text).
     * Returns null if no valid play.google.com/store/apps/details?id=... URL is present.
     */
    fun parsePlayStoreUrl(sharedText: String): String? {
        val match = PLAY_STORE_URL_ID_REGEX.find(sharedText) ?: return null
        val candidate = match.groupValues.getOrNull(1)?.trim().orEmpty()
        return if (PACKAGE_NAME_REGEX.matches(candidate)) candidate.lowercase(Locale.ROOT) else null
    }

    fun getCategoryPreviewApps(categoryId: String): List<CatalogAppEntry> {
        val entryByPkg = effectiveSearchableCatalog().associateBy { it.packageName.lowercase(Locale.ROOT) }
        return getCategoryPreviewAppsInternal(categoryId, entryByPkg)
    }

    private fun getCategoryPreviewAppsInternal(
        categoryId: String,
        entryByPkg: Map<String, CatalogAppEntry>
    ): List<CatalogAppEntry> {
        val spec = CATEGORY_BY_ID[categoryId.trim().lowercase(Locale.ROOT)] ?: return emptyList()
        return effectiveCategoryPackages(spec.id)
            .map { pkg ->
                val norm = pkg.lowercase(Locale.ROOT)
                val catalogEntry = entryByPkg[norm]
                CatalogAppEntry(
                    packageName = norm,
                    displayName = catalogEntry?.displayName ?: norm,
                    categoryId = spec.id,
                    nameAr = catalogEntry?.nameAr,
                    aliases = catalogEntry?.aliases.orEmpty(),
                    reasonShort = catalogEntry?.reasonShort,
                    reasonShortEn = catalogEntry?.reasonShortEn
                )
            }
            .sortedBy { it.displayName.lowercase(Locale.ROOT) }
    }

    fun resolveUnifiedBlockedApps(
        frozenCategories: Set<String>,
        customPackages: Set<String>,
        freezeVpnApps: Boolean,
        freezeUnmanagedBrowsers: Boolean,
        displayNameOverrides: Map<String, String> = emptyMap(),
        excludedPackages: Set<String> = emptySet()
    ): UnifiedFreezeResolution {
        val normalizedCategories = frozenCategories.map { it.trim().lowercase(Locale.ROOT) }.toSet()
        val normalizedExcluded = excludedPackages
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
        val normalizedOverrides = displayNameOverrides.entries.associate { (pkg, name) ->
            pkg.trim().lowercase(Locale.ROOT) to name
        }
        val entryByPkg = effectiveSearchableCatalog().associateBy { it.packageName.lowercase(Locale.ROOT) }
        val resolved = LinkedHashMap<String, UnifiedBlockedAppItem>()

        for (spec in CATEGORIES) {
            if (spec.id !in normalizedCategories) continue
            for (entry in getCategoryPreviewAppsInternal(spec.id, entryByPkg)) {
                val pkg = entry.packageName.lowercase(Locale.ROOT)
                val overrideName = normalizedOverrides[pkg]?.takeIf { it.isNotBlank() }
                val existing = resolved[pkg]
                if (existing != null) {
                    resolved[pkg] = existing.copy(
                        displayName = overrideName ?: existing.displayName,
                        categoryIds = existing.categoryIds + spec.id,
                        reasonShort = existing.reasonShort ?: entry.reasonShort,
                        reasonShortEn = existing.reasonShortEn ?: entry.reasonShortEn
                    )
                } else {
                    resolved[pkg] = UnifiedBlockedAppItem(
                        packageName = pkg,
                        displayName = overrideName ?: entry.displayName,
                        source = BlockedAppSource.CATEGORY,
                        categoryIds = setOf(spec.id),
                        isExcluded = pkg in normalizedExcluded,
                        reasonShort = entry.reasonShort,
                        reasonShortEn = entry.reasonShortEn
                    )
                }
            }
        }

        val sortedCustom = customPackages
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

        for (pkg in sortedCustom) {
            val overrideName = normalizedOverrides[pkg]?.takeIf { it.isNotBlank() }
            val catalogEntry = entryByPkg[pkg]
            val existing = resolved[pkg]
            if (existing != null) {
                resolved[pkg] = existing.copy(
                    displayName = overrideName ?: existing.displayName,
                    isExcluded = false,
                    isAlsoCustom = true,
                    reasonShort = existing.reasonShort ?: catalogEntry?.reasonShort,
                    reasonShortEn = existing.reasonShortEn ?: catalogEntry?.reasonShortEn
                )
            } else {
                resolved[pkg] = UnifiedBlockedAppItem(
                    packageName = pkg,
                    displayName = overrideName ?: catalogEntry?.displayName ?: pkg,
                    source = BlockedAppSource.CUSTOM,
                    categoryIds = emptySet(),
                    isExcluded = false,
                    isAlsoCustom = true,
                    reasonShort = catalogEntry?.reasonShort,
                    reasonShortEn = catalogEntry?.reasonShortEn
                )
            }
        }

        val customSet = sortedCustom.toSet()
        for (pkg in normalizedExcluded.sorted()) {
            if (pkg in resolved || pkg in customSet) continue
            val overrideName = normalizedOverrides[pkg]?.takeIf { it.isNotBlank() }
            val catalogEntry = entryByPkg[pkg]
            resolved[pkg] = UnifiedBlockedAppItem(
                packageName = pkg,
                displayName = overrideName ?: catalogEntry?.displayName ?: pkg,
                source = BlockedAppSource.CATEGORY,
                categoryIds = emptySet(),
                isExcluded = true,
                reasonShort = catalogEntry?.reasonShort,
                reasonShortEn = catalogEntry?.reasonShortEn
            )
        }

        val activeApps = resolved.values
            .filter { !it.isExcluded }
            .sortedWith(
                compareBy<UnifiedBlockedAppItem> { if (it.source == BlockedAppSource.CUSTOM) 0 else 1 }
                    .thenBy { it.displayName.lowercase(Locale.ROOT) }
            )
        val excludedApps = resolved.values
            .filter { it.isExcluded }
            .sortedBy { it.displayName.lowercase(Locale.ROOT) }

        return UnifiedFreezeResolution(
            freezeVpnApps = freezeVpnApps,
            freezeUnmanagedBrowsers = freezeUnmanagedBrowsers,
            apps = activeApps,
            excludedApps = excludedApps
        )
    }

    fun searchCatalog(query: String, limit: Int = 12): List<CatalogAppEntry> =
        FreezeCatalogSearchHelper.search(effectiveSearchableCatalog(), query, limit)
}
