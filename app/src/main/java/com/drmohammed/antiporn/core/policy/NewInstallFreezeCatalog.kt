package com.drmohammed.antiporn.core.policy

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R

data class FreezeCategorySpec(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val packages: Set<String>
)

data class CatalogAppEntry(
    val packageName: String,
    val displayName: String,
    val categoryId: String? = null
)

enum class BlockedAppSource {
    CATEGORY,
    CUSTOM
}

data class UnifiedBlockedAppItem(
    val packageName: String,
    val displayName: String,
    val source: BlockedAppSource,
    val categoryIds: Set<String> = emptySet()
)

data class UnifiedFreezeResolution(
    val freezeVpnApps: Boolean,
    val freezeUnmanagedBrowsers: Boolean,
    val apps: List<UnifiedBlockedAppItem>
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
            .map { it.pattern.lowercase() }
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
        "com.terabox.drive"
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

    val SEARCHABLE_CATALOG: List<CatalogAppEntry> by lazy {
        val seen = LinkedHashMap<String, CatalogAppEntry>()
        for (rule in AppPolicyRegistry.RULES) {
            if (!rule.isWildcard && rule.highRiskCategory != null) {
                val pkg = rule.pattern.lowercase()
                seen[pkg] = CatalogAppEntry(pkg, rule.description, mapRegistryCategoryToId(rule.highRiskCategory))
            }
        }
        for (entry in POPULAR_EXTRA_APPS) {
            seen.putIfAbsent(entry.packageName.lowercase(), entry)
        }
        seen.values.sortedBy { it.displayName.lowercase() }
    }

    fun matchesCategory(packageName: String, categoryId: String): Boolean {
        val normalizedPkg = packageName.trim().lowercase()
        val normalizedCat = categoryId.trim().lowercase()
        if (CATEGORY_BY_ID[normalizedCat]?.packages?.contains(normalizedPkg) == true) {
            return true
        }
        return AppPolicyRegistry.RULES.any { rule ->
            rule.isWildcard &&
                rule.highRiskCategory != null &&
                mapRegistryCategoryToId(rule.highRiskCategory) == normalizedCat &&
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
        return if (PACKAGE_NAME_REGEX.matches(candidate)) candidate.lowercase() else null
    }

    /**
     * Strictly extracts a valid Android package name from a Google Play Store URL
     * embedded in shared text (e.g., Android ACTION_SEND Share Sheet text).
     * Returns null if no valid play.google.com/store/apps/details?id=... URL is present.
     */
    fun parsePlayStoreUrl(sharedText: String): String? {
        val match = PLAY_STORE_URL_ID_REGEX.find(sharedText) ?: return null
        val candidate = match.groupValues.getOrNull(1)?.trim().orEmpty()
        return if (PACKAGE_NAME_REGEX.matches(candidate)) candidate.lowercase() else null
    }

    fun getCategoryPreviewApps(categoryId: String): List<CatalogAppEntry> {
        val spec = CATEGORY_BY_ID[categoryId.trim().lowercase()] ?: return emptyList()
        val nameByPkg = SEARCHABLE_CATALOG.associate { it.packageName.lowercase() to it.displayName }
        return spec.packages
            .map { pkg ->
                val norm = pkg.lowercase()
                CatalogAppEntry(
                    packageName = norm,
                    displayName = nameByPkg[norm] ?: norm,
                    categoryId = spec.id
                )
            }
            .sortedBy { it.displayName.lowercase() }
    }

    fun resolveUnifiedBlockedApps(
        frozenCategories: Set<String>,
        customPackages: Set<String>,
        freezeVpnApps: Boolean,
        freezeUnmanagedBrowsers: Boolean,
        displayNameOverrides: Map<String, String> = emptyMap()
    ): UnifiedFreezeResolution {
        val normalizedCategories = frozenCategories.map { it.trim().lowercase() }.toSet()
        val normalizedOverrides = displayNameOverrides.entries.associate { (pkg, name) ->
            pkg.trim().lowercase() to name
        }
        val nameByPkg = SEARCHABLE_CATALOG.associate { it.packageName.lowercase() to it.displayName }
        val resolved = LinkedHashMap<String, UnifiedBlockedAppItem>()

        for (spec in CATEGORIES) {
            if (spec.id !in normalizedCategories) continue
            for (entry in getCategoryPreviewApps(spec.id)) {
                val pkg = entry.packageName.lowercase()
                val overrideName = normalizedOverrides[pkg]?.takeIf { it.isNotBlank() }
                val existing = resolved[pkg]
                if (existing != null) {
                    resolved[pkg] = existing.copy(
                        displayName = overrideName ?: existing.displayName,
                        categoryIds = existing.categoryIds + spec.id
                    )
                } else {
                    resolved[pkg] = UnifiedBlockedAppItem(
                        packageName = pkg,
                        displayName = overrideName ?: entry.displayName,
                        source = BlockedAppSource.CATEGORY,
                        categoryIds = setOf(spec.id)
                    )
                }
            }
        }

        val sortedCustom = customPackages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

        for (pkg in sortedCustom) {
            val overrideName = normalizedOverrides[pkg]?.takeIf { it.isNotBlank() }
            val existing = resolved[pkg]
            if (existing != null) {
                resolved[pkg] = existing.copy(
                    displayName = overrideName ?: existing.displayName
                )
            } else {
                resolved[pkg] = UnifiedBlockedAppItem(
                    packageName = pkg,
                    displayName = overrideName ?: nameByPkg[pkg] ?: pkg,
                    source = BlockedAppSource.CUSTOM,
                    categoryIds = emptySet()
                )
            }
        }

        val sortedApps = resolved.values.sortedWith(
            compareBy<UnifiedBlockedAppItem> { if (it.source == BlockedAppSource.CUSTOM) 0 else 1 }
                .thenBy { it.displayName.lowercase() }
        )

        return UnifiedFreezeResolution(
            freezeVpnApps = freezeVpnApps,
            freezeUnmanagedBrowsers = freezeUnmanagedBrowsers,
            apps = sortedApps
        )
    }

    fun searchCatalog(query: String, limit: Int = 12): List<CatalogAppEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return SEARCHABLE_CATALOG.take(limit)
        return SEARCHABLE_CATALOG
            .filter { it.displayName.lowercase().contains(q) || it.packageName.contains(q) }
            .take(limit)
    }

    private fun mapRegistryCategoryToId(registryCategory: String): String? = when (registryCategory) {
        AppPolicyRegistry.CATEGORY_PROXY_BROWSER -> CAT_PROXY_BROWSERS
        AppPolicyRegistry.CATEGORY_TELEGRAM -> CAT_TELEGRAM
        AppPolicyRegistry.CATEGORY_TIKTOK -> CAT_TIKTOK
        AppPolicyRegistry.CATEGORY_OPEN_SOCIAL -> CAT_OPEN_SOCIAL
        AppPolicyRegistry.CATEGORY_RANDOM_CHAT -> CAT_RANDOM_CHAT
        AppPolicyRegistry.CATEGORY_LOCAL_ADB -> CAT_LOCAL_ADB
        else -> null
    }
}
