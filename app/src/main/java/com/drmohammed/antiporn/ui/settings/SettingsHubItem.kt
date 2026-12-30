package com.drmohammed.antiporn.ui.settings

import androidx.annotation.DrawableRes

enum class SettingsRowAction {
    DEVICE_OWNER,
    AI_SHIELD,
    BANKING_APPS,
    LANGUAGE,
    THEME,
    NOTIFICATIONS,
    PLUS_THEMES,
    PLUS_ICONS,
    PLUS_APP_LOCK,
    PLUS_FONTS,
    PLUS_HOME_LOCK,
    PLUS_WAQFA_THEMES,
    OTA_UPDATES,
    DIAGNOSTICS,
    COMMUNITY_REPORT
}

enum class SettingsBadgeTone {
    NONE,
    SUCCESS,
    WARNING,
    PRIMARY,
    PLUS_GOLD
}

data class SettingsRowInlineAction(
    val label: String,
    val enabled: Boolean = true,
    val emphasized: Boolean = false
)

data class SettingsRowModel(
    val action: SettingsRowAction,
    @DrawableRes val iconRes: Int,
    val title: String,
    val subtitle: String,
    val badgeText: String? = null,
    val badgeTone: SettingsBadgeTone = SettingsBadgeTone.NONE,
    val inlineAction: SettingsRowInlineAction? = null,
    val searchKeywords: String = ""
)

sealed class SettingsHubItem(val stableId: String) {
    data class IdentityCard(
        val displayName: String,
        val accountSubtitle: String,
        val isGoogleLinked: Boolean,
        val searchKeywords: String
    ) : SettingsHubItem("identity_card")

    data class GroupCard(
        val groupId: String,
        val sectionTitle: String,
        val rows: List<SettingsRowModel>
    ) : SettingsHubItem("group_$groupId")

    data class SupportBanner(
        val title: String,
        val subtitle: String,
        val searchKeywords: String,
        val isPlusActive: Boolean = false,
        val isPartner: Boolean = false,
        val badgeText: String? = null,
        val ctaText: String? = null
    ) : SettingsHubItem("support_banner")

    data class Footer(
        val versionLabel: String,
        val copyPayload: String
    ) : SettingsHubItem("footer")

    data object EmptySearch : SettingsHubItem("empty_search")
}
