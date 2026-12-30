package com.drmohammed.antiporn.ui.settings

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ota.model.OtaUpdateState
import java.util.Locale

data class SettingsHubStrings(
    val deviceNameNotSet: String,
    val googleLinkedFormat: (String) -> String,
    val googleUnlinkedSubtitle: String,
    val sectionProtection: String,
    val sectionGeneral: String,
    val sectionSystem: String,
    val deviceOwnerTitle: String,
    val deviceOwnerActiveSubtitle: String,
    val deviceOwnerInactiveSubtitle: String,
    val deviceOwnerActiveBadge: String,
    val deviceOwnerInactiveBadge: String,
    val aiTitle: String,
    val aiRunningFormat: (Float) -> String,
    val aiStandbyReadySubtitle: String = "",
    val aiStoppedSubtitle: String,
    val bankingTitle: String,
    val bankingSubtitle: String,
    val languageTitle: String,
    val themeTitle: String,
    val notificationsTitle: String,
    val notificationsSubtitle: String,
    val otaTitle: String,
    val otaUpdateBadge: String,
    val otaStatusUpToDate: String,
    val otaStatusChecking: String,
    val otaStatusAvailableFormat: (String) -> String,
    val otaStatusDownloadingFormat: (Int) -> String,
    val otaStatusVerifying: String,
    val otaStatusInstalling: String,
    val otaStatusReadyToInstall: String = "",
    val otaStatusActionRequired: String,
    val otaStatusError: String,
    val otaInlineCheck: String = "",
    val otaInlineChecking: String = "",
    val otaInlineUpdate: String = "",
    val otaInlineDownloadingFormat: (Int) -> String = { pct -> "$pct%" },
    val otaInlineVerifying: String = "",
    val otaInlineInstall: String = "",
    val otaInlineInstalling: String = "",
    val otaInlineComplete: String = "",
    val otaInlineRetry: String = "",
    val diagnosticsTitle: String,
    val diagnosticsSubtitle: String,
    val communityReportTitle: String = "",
    val communityReportSubtitle: String = "",
    val supportTitle: String,
    val supportSubtitle: String,
    val footerFormat: (String, Long) -> String,
    val sectionPlus: String = "",
    val plusBadgeShort: String = "PLUS",
    val plusBannerActiveTitle: String = "",
    val plusBannerActiveSubtitleFormat: (Int) -> String = { "" },
    val plusBannerInactiveSubtitle: String = "",
    val plusBannerPriceBadge: String = "",
    val plusBannerCta: String = "",
    val plusPartnerActiveBadge: String = "",
    val plusThemesTitle: String = "",
    val plusThemesSubtitle: String = "",
    val plusIconsTitle: String = "",
    val plusIconsSubtitle: String = "",
    val plusAppLockTitle: String = "",
    val plusAppLockSubtitle: String = "",
    val plusFontsTitle: String = "",
    val plusFontsSubtitle: String = "",
    val plusHomeLockTitle: String = "",
    val plusHomeLockSubtitle: String = "",
    val plusWaqfaThemesTitle: String = "",
    val plusWaqfaThemesSubtitle: String = ""
) {
    companion object {
        fun fromContext(context: Context): SettingsHubStrings = SettingsHubStrings(
            deviceNameNotSet = context.getString(R.string.device_name_not_set),
            googleLinkedFormat = { email -> context.getString(R.string.settings_google_linked, email) },
            googleUnlinkedSubtitle = context.getString(R.string.settings_identity_local_mode),
            sectionProtection = context.getString(R.string.settings_section_protection),
            sectionGeneral = context.getString(R.string.settings_section_general),
            sectionSystem = context.getString(R.string.settings_section_system),
            deviceOwnerTitle = context.getString(R.string.card_device_owner_title),
            deviceOwnerActiveSubtitle = context.getString(R.string.card_device_owner_active),
            deviceOwnerInactiveSubtitle = context.getString(R.string.card_device_owner_inactive),
            deviceOwnerActiveBadge = context.getString(R.string.settings_do_badge_active),
            deviceOwnerInactiveBadge = context.getString(R.string.settings_do_badge_inactive),
            aiTitle = context.getString(R.string.settings_ai_title),
            aiRunningFormat = { fps -> context.getString(R.string.settings_ai_summary_running, fps) },
            aiStandbyReadySubtitle = context.getString(R.string.settings_ai_summary_standby),
            aiStoppedSubtitle = context.getString(R.string.settings_ai_summary_stopped),
            bankingTitle = context.getString(R.string.card_banking_list_title),
            bankingSubtitle = context.getString(R.string.card_banking_list_desc),
            languageTitle = context.getString(R.string.settings_language_title),
            themeTitle = context.getString(R.string.settings_theme_title),
            notificationsTitle = context.getString(R.string.settings_notifications_title),
            notificationsSubtitle = context.getString(R.string.settings_notifications_subtitle),
            otaTitle = context.getString(R.string.card_ota_title),
            otaUpdateBadge = context.getString(R.string.settings_ota_badge_update),
            otaStatusUpToDate = context.getString(R.string.ota_status_up_to_date_short),
            otaStatusChecking = context.getString(R.string.ota_status_checking_short),
            otaStatusAvailableFormat = { ver -> context.getString(R.string.ota_status_available_short, ver) },
            otaStatusDownloadingFormat = { pct -> context.getString(R.string.ota_status_downloading_short, pct) },
            otaStatusVerifying = context.getString(R.string.btn_verifying_update),
            otaStatusInstalling = context.getString(R.string.ota_status_installing_short),
            otaStatusReadyToInstall = context.getString(R.string.ota_status_ready_to_install_short),
            otaStatusActionRequired = context.getString(R.string.ota_status_action_required_short),
            otaStatusError = context.getString(R.string.ota_status_error_short),
            otaInlineCheck = context.getString(R.string.ota_inline_btn_check),
            otaInlineChecking = context.getString(R.string.ota_inline_btn_checking),
            otaInlineUpdate = context.getString(R.string.ota_inline_btn_update),
            otaInlineDownloadingFormat = { pct -> context.getString(R.string.ota_inline_btn_downloading, pct.coerceAtLeast(0)) },
            otaInlineVerifying = context.getString(R.string.ota_inline_btn_verifying),
            otaInlineInstall = context.getString(R.string.ota_inline_btn_install),
            otaInlineInstalling = context.getString(R.string.ota_inline_btn_installing),
            otaInlineComplete = context.getString(R.string.ota_inline_btn_complete),
            otaInlineRetry = context.getString(R.string.ota_inline_btn_retry),
            diagnosticsTitle = context.getString(R.string.settings_diagnostics_title),
            diagnosticsSubtitle = context.getString(R.string.settings_diagnostics_subtitle),
            communityReportTitle = context.getString(R.string.settings_community_report_title),
            communityReportSubtitle = context.getString(R.string.settings_community_report_subtitle),
            supportTitle = context.getString(R.string.plus_settings_card_title),
            supportSubtitle = context.getString(R.string.plus_settings_card_subtitle),
            footerFormat = { ver, code -> context.getString(R.string.settings_footer_version_format, ver, code) },
            sectionPlus = context.getString(R.string.settings_section_plus),
            plusBadgeShort = context.getString(R.string.plus_badge_short),
            plusBannerActiveTitle = context.getString(R.string.settings_plus_banner_active_title),
            plusBannerActiveSubtitleFormat = { days -> context.getString(R.string.settings_plus_banner_active_subtitle, days) },
            plusBannerInactiveSubtitle = context.getString(R.string.settings_plus_banner_inactive_subtitle),
            plusBannerPriceBadge = context.getString(R.string.settings_plus_banner_price_badge),
            plusBannerCta = context.getString(R.string.settings_plus_banner_cta),
            plusPartnerActiveBadge = context.getString(R.string.plus_partner_active_badge),
            plusThemesTitle = context.getString(R.string.settings_plus_themes_title),
            plusThemesSubtitle = context.getString(R.string.settings_plus_themes_subtitle),
            plusIconsTitle = context.getString(R.string.settings_plus_icons_title),
            plusIconsSubtitle = context.getString(R.string.settings_plus_icons_subtitle),
            plusAppLockTitle = context.getString(R.string.plus_app_lock_settings_row_title),
            plusAppLockSubtitle = context.getString(R.string.plus_app_lock_settings_row_subtitle),
            plusFontsTitle = context.getString(R.string.settings_plus_fonts_title),
            plusFontsSubtitle = context.getString(R.string.settings_plus_fonts_subtitle),
            plusHomeLockTitle = context.getString(R.string.settings_plus_home_lock_title),
            plusHomeLockSubtitle = context.getString(R.string.settings_plus_home_lock_subtitle),
            plusWaqfaThemesTitle = context.getString(R.string.settings_plus_waqfa_themes_title),
            plusWaqfaThemesSubtitle = context.getString(R.string.settings_plus_waqfa_themes_subtitle)
        )
    }
}

/**
 * Pure-Kotlin list builder & bilingual search filter for the Central Settings Hub.
 */
object SettingsHubListBuilder {

    private val ARABIC_DIACRITICS_REGEX = Regex("[\u064B-\u065F\u0670]")

    fun build(
        state: SettingsUiState,
        strings: SettingsHubStrings,
        currentLanguageLabel: String,
        currentThemeLabel: String,
        searchQuery: String,
        isPlusActive: Boolean = false,
        plusDaysRemaining: Int = 0,
        isPartner: Boolean = false
    ): List<SettingsHubItem> {
        val displayName = state.myDisplayName.ifBlank { strings.deviceNameNotSet }
        val isLinked = state.isGoogleLinked && !state.googleAccountEmail.isNullOrBlank()
        val accountSubtitle = if (isLinked) {
            strings.googleLinkedFormat(state.googleAccountEmail.orEmpty())
        } else {
            strings.googleUnlinkedSubtitle
        }

        val identityCard = SettingsHubItem.IdentityCard(
            displayName = displayName,
            accountSubtitle = accountSubtitle,
            isGoogleLinked = isLinked,
            searchKeywords = "google account name device identity حساب جوجل اسم الجهاز"
        )

        val protectionGroup = SettingsHubItem.GroupCard(
            groupId = "protection",
            sectionTitle = strings.sectionProtection,
            rows = listOf(
                SettingsRowModel(
                    action = SettingsRowAction.DEVICE_OWNER,
                    iconRes = R.drawable.ic_shield_device_owner,
                    title = strings.deviceOwnerTitle,
                    subtitle = if (state.isDeviceOwner) strings.deviceOwnerActiveSubtitle else strings.deviceOwnerInactiveSubtitle,
                    badgeText = if (state.isDeviceOwner) strings.deviceOwnerActiveBadge else strings.deviceOwnerInactiveBadge,
                    badgeTone = if (state.isDeviceOwner) SettingsBadgeTone.SUCCESS else SettingsBadgeTone.WARNING,
                    searchKeywords = "device owner protection admin مالك الجهاز الحماية"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.AI_SHIELD,
                    iconRes = R.drawable.ic_ai_shield,
                    title = strings.aiTitle,
                    subtitle = when {
                        state.isAiEngineActiveNow || (state.isAiRunning && !state.isAiStandbyReady) ->
                            strings.aiRunningFormat(state.aiFps)
                        state.isAiStandbyReady ->
                            strings.aiStandbyReadySubtitle
                        else ->
                            strings.aiStoppedSubtitle
                    },
                    searchKeywords = "ai vision screen inspection standby sensitivity ذكاء اصطناعي فحص الشاشة استعداد ذكي حساسية"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.BANKING_APPS,
                    iconRes = R.drawable.ic_bank,
                    title = strings.bankingTitle,
                    subtitle = strings.bankingSubtitle,
                    searchKeywords = "banking instapay wallet بنوك انستاباي محفظة"
                )
            )
        )

        val generalGroup = SettingsHubItem.GroupCard(
            groupId = "general",
            sectionTitle = strings.sectionGeneral,
            rows = listOf(
                SettingsRowModel(
                    action = SettingsRowAction.LANGUAGE,
                    iconRes = R.drawable.ic_globe,
                    title = strings.languageTitle,
                    subtitle = currentLanguageLabel,
                    searchKeywords = "language arabic english لغة عربي انجليزي"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.THEME,
                    iconRes = R.drawable.ic_theme_mode,
                    title = strings.themeTitle,
                    subtitle = currentThemeLabel,
                    searchKeywords = "theme dark light system appearance مظهر داكن فاتح ليلي"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.NOTIFICATIONS,
                    iconRes = R.drawable.ic_notification_bell,
                    title = strings.notificationsTitle,
                    subtitle = strings.notificationsSubtitle,
                    searchKeywords = "notifications alerts اشعارات تنبيهات"
                )
            )
        )

        val otaSubtitle = "v${state.appVersionName} · ${resolveOtaStatusText(state.otaState, strings)}"
        val hasPendingUpdate = state.otaState is OtaUpdateState.UpdateAvailable ||
            state.otaState is OtaUpdateState.ReadyToInstall ||
            state.otaState is OtaUpdateState.PendingUserAction
        val otaInlineAction = resolveOtaInlineAction(state.otaState, strings)

        val systemGroup = SettingsHubItem.GroupCard(
            groupId = "system",
            sectionTitle = strings.sectionSystem,
            rows = listOf(
                SettingsRowModel(
                    action = SettingsRowAction.OTA_UPDATES,
                    iconRes = R.drawable.ic_system_update,
                    title = strings.otaTitle,
                    subtitle = otaSubtitle,
                    badgeText = if (hasPendingUpdate && otaInlineAction == null) strings.otaUpdateBadge else null,
                    badgeTone = if (hasPendingUpdate && otaInlineAction == null) SettingsBadgeTone.PRIMARY else SettingsBadgeTone.NONE,
                    inlineAction = otaInlineAction,
                    searchKeywords = "ota update beta version تحديثات اصدار بيتا"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.COMMUNITY_REPORT,
                    iconRes = R.drawable.ic_assistant_shield_gap,
                    title = strings.communityReportTitle,
                    subtitle = strings.communityReportSubtitle,
                    searchKeywords = "community telegram bug loophole report مجتمع تيليجرام ثغرة ثغرات بلاغ ابلاغ اقتراح"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.DIAGNOSTICS,
                    iconRes = R.drawable.ic_diagnostics,
                    title = strings.diagnosticsTitle,
                    subtitle = strings.diagnosticsSubtitle,
                    searchKeywords = "diagnostics logs telemetry report سجل تشخيص تقرير"
                )
            )
        )

        val plusBadgeText = if (isPlusActive) null else strings.plusBadgeShort
        val plusBadgeTone = if (isPlusActive) SettingsBadgeTone.NONE else SettingsBadgeTone.PLUS_GOLD
        val plusGroup = SettingsHubItem.GroupCard(
            groupId = "plus_customization",
            sectionTitle = strings.sectionPlus,
            rows = listOf(
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_ICONS,
                    iconRes = R.drawable.ic_shield_incognito,
                    title = strings.plusIconsTitle,
                    subtitle = strings.plusIconsSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus icon cloak stealth privacy name ايقونة تمويه خصوصية اسم بلس"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_APP_LOCK,
                    iconRes = R.drawable.ic_lock_key,
                    title = strings.plusAppLockTitle,
                    subtitle = strings.plusAppLockSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus fingerprint biometric lock app privacy بصمة قفل التطبيق خصوصية بلس"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_THEMES,
                    iconRes = R.drawable.ic_theme_mode,
                    title = strings.plusThemesTitle,
                    subtitle = strings.plusThemesSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus amoled ثيمات الوان بلس"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_FONTS,
                    iconRes = R.drawable.ic_edit,
                    title = strings.plusFontsTitle,
                    subtitle = strings.plusFontsSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus font arabic خط خطوط عربية بلس"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_HOME_LOCK,
                    iconRes = R.drawable.ic_lock,
                    title = strings.plusHomeLockTitle,
                    subtitle = strings.plusHomeLockSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus home lock text نص قفل رئيسية بلس"
                ),
                SettingsRowModel(
                    action = SettingsRowAction.PLUS_WAQFA_THEMES,
                    iconRes = R.drawable.ic_plus_star,
                    title = strings.plusWaqfaThemesTitle,
                    subtitle = strings.plusWaqfaThemesSubtitle,
                    badgeText = plusBadgeText,
                    badgeTone = plusBadgeTone,
                    searchKeywords = "plus waqfa theme تصاميم وقفة بلس"
                )
            )
        )

        val supportBanner = SettingsHubItem.SupportBanner(
            title = if (isPlusActive && strings.plusBannerActiveTitle.isNotBlank()) {
                strings.plusBannerActiveTitle
            } else {
                strings.supportTitle
            },
            subtitle = if (isPlusActive && strings.plusBannerActiveTitle.isNotBlank()) {
                strings.plusBannerActiveSubtitleFormat(plusDaysRemaining)
            } else {
                strings.plusBannerInactiveSubtitle.ifBlank { strings.supportSubtitle }
            },
            searchKeywords = "plus subscription gift partner support developer حصن بلس شريك اشتراك هدية دعم المطور",
            isPlusActive = isPlusActive,
            isPartner = isPartner,
            badgeText = when {
                isPlusActive && isPartner -> strings.plusPartnerActiveBadge.ifBlank { null }
                !isPlusActive -> strings.plusBannerPriceBadge.ifBlank { null }
                else -> null
            },
            ctaText = if (!isPlusActive) strings.plusBannerCta.ifBlank { null } else null
        )

        val footerLabel = strings.footerFormat(state.appVersionName, state.appVersionCode)
        val footer = SettingsHubItem.Footer(
            versionLabel = footerLabel,
            copyPayload = "Hisn v${state.appVersionName} (${state.appVersionCode})"
        )

        val normalizedQuery = normalizeText(searchQuery)
        if (normalizedQuery.isEmpty()) {
            return listOf(identityCard, supportBanner, protectionGroup, generalGroup, plusGroup, systemGroup, footer)
        }

        val filtered = mutableListOf<SettingsHubItem>()
        if (matches(normalizedQuery, identityCard.displayName, identityCard.accountSubtitle, identityCard.searchKeywords)) {
            filtered.add(identityCard)
        }

        listOf(protectionGroup, generalGroup, plusGroup, systemGroup).forEach { group ->
            val matchingRows = group.rows.filter { row ->
                matches(normalizedQuery, row.title, row.subtitle, row.searchKeywords)
            }
            if (matchingRows.isNotEmpty()) {
                filtered.add(group.copy(rows = matchingRows))
            }
        }

        if (matches(normalizedQuery, supportBanner.title, supportBanner.subtitle, supportBanner.searchKeywords)) {
            filtered.add(supportBanner)
        }

        return filtered.ifEmpty { listOf(SettingsHubItem.EmptySearch) }
    }

    private fun resolveOtaStatusText(otaState: OtaUpdateState, strings: SettingsHubStrings): String {
        return when (otaState) {
            is OtaUpdateState.Idle, is OtaUpdateState.NoUpdateAvailable -> strings.otaStatusUpToDate
            is OtaUpdateState.Checking -> strings.otaStatusChecking
            is OtaUpdateState.UpdateAvailable -> strings.otaStatusAvailableFormat(otaState.info.versionName)
            is OtaUpdateState.Downloading -> strings.otaStatusDownloadingFormat(otaState.progressPercent)
            is OtaUpdateState.Verifying -> strings.otaStatusVerifying
            is OtaUpdateState.ReadyToInstall -> strings.otaStatusReadyToInstall.ifBlank { strings.otaStatusInstalling }
            is OtaUpdateState.Installing -> strings.otaStatusInstalling
            is OtaUpdateState.PendingUserAction -> strings.otaStatusActionRequired
            is OtaUpdateState.Error -> strings.otaStatusError
        }
    }

    private fun resolveOtaInlineAction(
        otaState: OtaUpdateState,
        strings: SettingsHubStrings
    ): SettingsRowInlineAction? {
        return when (otaState) {
            is OtaUpdateState.Idle, is OtaUpdateState.NoUpdateAvailable ->
                strings.otaInlineCheck.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = true, emphasized = false)
                }
            is OtaUpdateState.Checking ->
                strings.otaInlineChecking.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = false, emphasized = false)
                }
            is OtaUpdateState.UpdateAvailable ->
                strings.otaInlineUpdate.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = true, emphasized = true)
                }
            is OtaUpdateState.Downloading ->
                SettingsRowInlineAction(
                    label = if (otaState.progressPercent >= 0) {
                        strings.otaInlineDownloadingFormat(otaState.progressPercent)
                    } else {
                        strings.otaInlineChecking.ifBlank { "..." }
                    },
                    enabled = false,
                    emphasized = false
                )
            is OtaUpdateState.Verifying ->
                strings.otaInlineVerifying.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = false, emphasized = false)
                }
            is OtaUpdateState.ReadyToInstall ->
                strings.otaInlineInstall.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = true, emphasized = true)
                }
            is OtaUpdateState.Installing ->
                strings.otaInlineInstalling.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = false, emphasized = false)
                }
            is OtaUpdateState.PendingUserAction ->
                strings.otaInlineComplete.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = true, emphasized = true)
                }
            is OtaUpdateState.Error ->
                strings.otaInlineRetry.takeIf { it.isNotBlank() }?.let {
                    SettingsRowInlineAction(label = it, enabled = true, emphasized = false)
                }
        }
    }

    private fun matches(normalizedQuery: String, vararg fields: String): Boolean {
        return fields.any { normalizeText(it).contains(normalizedQuery) }
    }

    internal fun normalizeText(input: String): String {
        return ARABIC_DIACRITICS_REGEX.replace(input.trim().lowercase(Locale.ROOT), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
    }
}
