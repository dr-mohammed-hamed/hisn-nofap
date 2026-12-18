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
    val otaStatusActionRequired: String,
    val otaStatusError: String,
    val diagnosticsTitle: String,
    val diagnosticsSubtitle: String,
    val supportTitle: String,
    val supportSubtitle: String,
    val footerFormat: (String, Long) -> String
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
            otaStatusActionRequired = context.getString(R.string.ota_status_action_required_short),
            otaStatusError = context.getString(R.string.ota_status_error_short),
            diagnosticsTitle = context.getString(R.string.settings_diagnostics_title),
            diagnosticsSubtitle = context.getString(R.string.settings_diagnostics_subtitle),
            supportTitle = context.getString(R.string.waqf_settings_card_title),
            supportSubtitle = context.getString(R.string.waqf_settings_card_subtitle),
            footerFormat = { ver, code -> context.getString(R.string.settings_footer_version_format, ver, code) }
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
        searchQuery: String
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
            state.otaState is OtaUpdateState.PendingUserAction

        val systemGroup = SettingsHubItem.GroupCard(
            groupId = "system",
            sectionTitle = strings.sectionSystem,
            rows = listOf(
                SettingsRowModel(
                    action = SettingsRowAction.OTA_UPDATES,
                    iconRes = R.drawable.ic_system_update,
                    title = strings.otaTitle,
                    subtitle = otaSubtitle,
                    badgeText = if (hasPendingUpdate) strings.otaUpdateBadge else null,
                    badgeTone = if (hasPendingUpdate) SettingsBadgeTone.PRIMARY else SettingsBadgeTone.NONE,
                    searchKeywords = "ota update beta version تحديثات اصدار بيتا"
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

        val supportBanner = SettingsHubItem.SupportBanner(
            title = strings.supportTitle,
            subtitle = strings.supportSubtitle,
            searchKeywords = "waqf support developer donate دعم المطور وقف"
        )

        val footerLabel = strings.footerFormat(state.appVersionName, state.appVersionCode)
        val footer = SettingsHubItem.Footer(
            versionLabel = footerLabel,
            copyPayload = "Hisn v${state.appVersionName} (${state.appVersionCode})"
        )

        val normalizedQuery = normalizeText(searchQuery)
        if (normalizedQuery.isEmpty()) {
            return listOf(identityCard, protectionGroup, generalGroup, systemGroup, supportBanner, footer)
        }

        val filtered = mutableListOf<SettingsHubItem>()
        if (matches(normalizedQuery, identityCard.displayName, identityCard.accountSubtitle, identityCard.searchKeywords)) {
            filtered.add(identityCard)
        }

        listOf(protectionGroup, generalGroup, systemGroup).forEach { group ->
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
            is OtaUpdateState.ReadyToInstall, is OtaUpdateState.Installing -> strings.otaStatusInstalling
            is OtaUpdateState.PendingUserAction -> strings.otaStatusActionRequired
            is OtaUpdateState.Error -> strings.otaStatusError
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
