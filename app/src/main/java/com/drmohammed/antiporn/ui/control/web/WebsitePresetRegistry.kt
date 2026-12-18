package com.drmohammed.antiporn.ui.control.web

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.network.dns.DnsPolicyEvaluator
import com.drmohammed.antiporn.core.network.dns.UnprotectedSearchEnginesRegistry

/**
 * Single source of truth for built-in quick-block website service bundles.
 *
 * - [domains]: Canonical sanitized domains added when the user enables this preset.
 * - [legacyDomains]: Historical domains (e.g., "m.facebook.com") recognized as belonging to
 *   this bundle when grouping or toggling off an existing user's saved list, without adding
 *   them redundantly on new toggles.
 */
object WebsitePresetRegistry {

    const val GROUP_ID_UNPROTECTED_SEARCH = "preset_unprotected_search"
    const val GROUP_ID_TELEGRAM = "preset_telegram"
    const val GROUP_ID_X_TWITTER = "preset_x_twitter"
    const val GROUP_ID_FACEBOOK = "preset_facebook"
    const val GROUP_ID_INSTAGRAM = "preset_instagram"
    const val GROUP_ID_REDDIT = "preset_reddit"
    const val GROUP_ID_TIKTOK = "preset_tiktok"

    data class WebsitePreset(
        val id: String,
        @StringRes val titleRes: Int,
        val domains: Set<String>,
        val legacyDomains: Set<String> = emptySet()
    ) {
        val allRecognizedDomains: Set<String> = domains + legacyDomains

        fun isActiveIn(blockedUrls: Set<String>): Boolean =
            domains.isNotEmpty() && domains.all { blockedUrls.contains(it) }
    }

    val UNPROTECTED_SEARCH_ENGINES = WebsitePreset(
        id = GROUP_ID_UNPROTECTED_SEARCH,
        titleRes = R.string.website_preset_unprotected_search,
        domains = UnprotectedSearchEnginesRegistry.DOMAINS
    )

    val TELEGRAM_WEB = WebsitePreset(
        id = GROUP_ID_TELEGRAM,
        titleRes = R.string.website_preset_telegram,
        domains = DnsPolicyEvaluator.TELEGRAM_WEB_DOMAINS
    )

    val X_TWITTER = WebsitePreset(
        id = GROUP_ID_X_TWITTER,
        titleRes = R.string.website_preset_x_twitter,
        domains = setOf("x.com", "twitter.com")
    )

    val FACEBOOK = WebsitePreset(
        id = GROUP_ID_FACEBOOK,
        titleRes = R.string.website_preset_facebook,
        domains = setOf("facebook.com"),
        legacyDomains = setOf("m.facebook.com")
    )

    val INSTAGRAM = WebsitePreset(
        id = GROUP_ID_INSTAGRAM,
        titleRes = R.string.website_preset_instagram,
        domains = setOf("instagram.com")
    )

    val REDDIT = WebsitePreset(
        id = GROUP_ID_REDDIT,
        titleRes = R.string.website_preset_reddit,
        domains = setOf("reddit.com")
    )

    val TIKTOK = WebsitePreset(
        id = GROUP_ID_TIKTOK,
        titleRes = R.string.website_preset_tiktok,
        domains = setOf("tiktok.com")
    )

    val ALL_PRESETS: List<WebsitePreset> = listOf(
        UNPROTECTED_SEARCH_ENGINES,
        TELEGRAM_WEB,
        X_TWITTER,
        FACEBOOK,
        INSTAGRAM,
        REDDIT,
        TIKTOK
    )

    fun findById(id: String): WebsitePreset? = ALL_PRESETS.firstOrNull { it.id == id }
}
