package com.drmohammed.antiporn.ui.settings

import com.drmohammed.antiporn.ota.model.OtaUpdateState
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsHubListBuilderTest {

    private val testStrings = SettingsHubStrings(
        deviceNameNotSet = "Not set",
        googleLinkedFormat = { email -> "Linked ($email)" },
        googleUnlinkedSubtitle = "Local-only mode",
        sectionProtection = "Protection & Privacy",
        sectionGeneral = "General & Appearance",
        sectionSystem = "System & Diagnostics",
        deviceOwnerTitle = "Device Owner",
        deviceOwnerActiveSubtitle = "Active and protecting",
        deviceOwnerInactiveSubtitle = "Inactive",
        deviceOwnerActiveBadge = "Active",
        deviceOwnerInactiveBadge = "Inactive",
        aiTitle = "AI Screen Inspection",
        aiRunningFormat = { fps -> "Active · ${"%.1f".format(fps)} FPS" },
        aiStandbyReadySubtitle = "Ready (Smart Standby)",
        aiStoppedSubtitle = "Stopped",
        bankingTitle = "Safe Banking Entry",
        bankingSubtitle = "Open banking apps safely",
        languageTitle = "App Language",
        themeTitle = "App Theme",
        notificationsTitle = "Notification Settings",
        notificationsSubtitle = "Manage app alerts",
        otaTitle = "App Updates",
        otaUpdateBadge = "Update",
        otaStatusUpToDate = "Up to date",
        otaStatusChecking = "Checking...",
        otaStatusAvailableFormat = { ver -> "Update $ver available" },
        otaStatusDownloadingFormat = { pct -> "Downloading $pct%" },
        otaStatusVerifying = "Verifying...",
        otaStatusInstalling = "Installing...",
        otaStatusActionRequired = "Action required",
        otaStatusError = "Update error",
        diagnosticsTitle = "Diagnostics & Logs",
        diagnosticsSubtitle = "View logs or share report",
        communityReportTitle = "Hisn Community & Loophole Reports",
        communityReportSubtitle = "Report loopholes or suggestions on Telegram",
        supportTitle = "Support Developer",
        supportSubtitle = "Help sustain Hisn",
        footerFormat = { ver, code -> "Hisn v$ver ($code) · GPL-3.0" }
    )

    private fun buildWith(
        state: SettingsUiState = SettingsUiState(appVersionName = "1.99.7", appVersionCode = 66L),
        query: String = ""
    ): List<SettingsHubItem> {
        return SettingsHubListBuilder.build(
            state = state,
            strings = testStrings,
            currentLanguageLabel = "English",
            currentThemeLabel = "Automatic (System)",
            searchQuery = query
        )
    }

    @Test
    fun build_blankQuery_returnsIdentitySupportFourGroupsAndFooterInExactOrder() {
        val items = buildWith()
        assertEquals(7, items.size)
        assertTrue(items[0] is SettingsHubItem.IdentityCard)
        assertTrue(items[1] is SettingsHubItem.SupportBanner)
        assertEquals("group_protection", items[2].stableId)
        assertEquals("group_general", items[3].stableId)
        assertEquals("group_plus_customization", items[4].stableId)
        assertEquals("group_system", items[5].stableId)
        assertTrue(items[6] is SettingsHubItem.Footer)
    }

    @Test
    fun build_plusGroup_placesStealthIconsFirst() {
        val plusGroup = buildWith()[4] as SettingsHubItem.GroupCard
        assertEquals(
            listOf(
                SettingsRowAction.PLUS_ICONS,
                SettingsRowAction.PLUS_APP_LOCK,
                SettingsRowAction.PLUS_THEMES,
                SettingsRowAction.PLUS_FONTS,
                SettingsRowAction.PLUS_HOME_LOCK,
                SettingsRowAction.PLUS_WAQFA_THEMES
            ),
            plusGroup.rows.map { it.action }
        )
    }

    @Test
    fun build_deviceOwnerActive_showsSuccessBadgeAndInactiveShowsWarningBadge() {
        val activeItems = buildWith(state = SettingsUiState(isDeviceOwner = true))
        val activeProtection = activeItems[2] as SettingsHubItem.GroupCard
        val activeDoRow = activeProtection.rows.first { it.action == SettingsRowAction.DEVICE_OWNER }
        assertEquals("Active", activeDoRow.badgeText)
        assertEquals(SettingsBadgeTone.SUCCESS, activeDoRow.badgeTone)

        val inactiveItems = buildWith(state = SettingsUiState(isDeviceOwner = false))
        val inactiveProtection = inactiveItems[2] as SettingsHubItem.GroupCard
        val inactiveDoRow = inactiveProtection.rows.first { it.action == SettingsRowAction.DEVICE_OWNER }
        assertEquals("Inactive", inactiveDoRow.badgeText)
        assertEquals(SettingsBadgeTone.WARNING, inactiveDoRow.badgeTone)
    }

    @Test
    fun build_otaUpdateAvailable_showsPrimaryUpdateBadge() {
        val idleItems = buildWith(state = SettingsUiState(otaState = OtaUpdateState.Idle))
        val idleSystem = idleItems[5] as SettingsHubItem.GroupCard
        val idleOtaRow = idleSystem.rows.first { it.action == SettingsRowAction.OTA_UPDATES }
        assertNull(idleOtaRow.badgeText)
        assertEquals(SettingsBadgeTone.NONE, idleOtaRow.badgeTone)

        val updateInfo = OtaVersionInfo(
            versionCode = 67L,
            versionName = "2.0.0",
            minSupportedVersion = 1L,
            apkFileName = "hisn-release.apk",
            downloadUrl = "https://example.com/hisn.apk",
            fileSizeBytes = 1024L,
            releaseNotes = "Notes"
        )
        val availableItems = buildWith(state = SettingsUiState(otaState = OtaUpdateState.UpdateAvailable(updateInfo)))
        val availableSystem = availableItems[5] as SettingsHubItem.GroupCard
        val availableOtaRow = availableSystem.rows.first { it.action == SettingsRowAction.OTA_UPDATES }
        assertEquals("Update", availableOtaRow.badgeText)
        assertEquals(SettingsBadgeTone.PRIMARY, availableOtaRow.badgeTone)
    }

    @Test
    fun build_searchArabicThemeKeyword_returnsOnlyGeneralGroupWithThemeRow() {
        val items = buildWith(query = "مظهر")
        assertEquals(1, items.size)
        val group = items[0] as SettingsHubItem.GroupCard
        assertEquals("general", group.groupId)
        assertEquals(1, group.rows.size)
        assertEquals(SettingsRowAction.THEME, group.rows[0].action)
    }

    @Test
    fun build_searchEnglishDiagnosticsKeyword_returnsOnlySystemGroupWithDiagnosticsRow() {
        val items = buildWith(query = "diagnostics")
        assertEquals(1, items.size)
        val group = items[0] as SettingsHubItem.GroupCard
        assertEquals("system", group.groupId)
        assertEquals(1, group.rows.size)
        assertEquals(SettingsRowAction.DIAGNOSTICS, group.rows[0].action)
    }

    @Test
    fun build_searchNotificationsKeyword_returnsNotificationsRow() {
        val items = buildWith(query = "اشعارات")
        assertEquals(1, items.size)
        val group = items[0] as SettingsHubItem.GroupCard
        assertEquals("general", group.groupId)
        assertEquals(1, group.rows.size)
        assertEquals(SettingsRowAction.NOTIFICATIONS, group.rows[0].action)
    }

    @Test
    fun build_searchUnmatchedQuery_returnsEmptySearchItemOnly() {
        val items = buildWith(query = "zzzz_nonexistent_setting_xyz")
        assertEquals(1, items.size)
        assertTrue(items[0] is SettingsHubItem.EmptySearch)
    }

    @Test
    fun build_searchArabicNormalization_matchesTaaMarbutaHamzaAndDiacritics() {
        val items = buildWith(query = "إِشْعَارَات")
        assertEquals(1, items.size)
        val group = items[0] as SettingsHubItem.GroupCard
        assertEquals(SettingsRowAction.NOTIFICATIONS, group.rows[0].action)

        val taaMarbutaItems = buildWith(query = "حمايه")
        assertTrue(taaMarbutaItems.any { it is SettingsHubItem.GroupCard })
    }

    @Test
    fun build_otaStateBranches_renderExpectedSubtitlesAndBadges() {
        val checkingRow = (buildWith(state = SettingsUiState(otaState = OtaUpdateState.Checking))[5] as SettingsHubItem.GroupCard)
            .rows.first { it.action == SettingsRowAction.OTA_UPDATES }
        assertTrue(checkingRow.subtitle.contains("Checking..."))
        assertNull(checkingRow.badgeText)

        val downloadingRow = (buildWith(state = SettingsUiState(otaState = OtaUpdateState.Downloading(42, downloadedBytes = 420L, totalBytes = 1000L)))[5] as SettingsHubItem.GroupCard)
            .rows.first { it.action == SettingsRowAction.OTA_UPDATES }
        assertTrue(downloadingRow.subtitle.contains("Downloading 42%"))
        assertNull(downloadingRow.badgeText)

        val errorRow = (buildWith(state = SettingsUiState(otaState = OtaUpdateState.Error("network")))[5] as SettingsHubItem.GroupCard)
            .rows.first { it.action == SettingsRowAction.OTA_UPDATES }
        assertTrue(errorRow.subtitle.contains("Update error"))
        assertNull(errorRow.badgeText)
    }

    @Test
    fun build_visionAiRow_rendersActiveStandbyAndStoppedStatesAccurately() {
        val activeItems = buildWith(
            state = SettingsUiState(
                isAiRunning = true,
                isAiEngineActiveNow = true,
                isAiStandbyReady = false,
                aiFps = 12.5f
            )
        )
        val activeRow = (activeItems[2] as SettingsHubItem.GroupCard).rows.first { it.action == SettingsRowAction.AI_SHIELD }
        assertEquals("Active · 12.5 FPS", activeRow.subtitle)

        val standbyItems = buildWith(
            state = SettingsUiState(
                isAiRunning = true,
                isAiEngineActiveNow = false,
                isAiStandbyReady = true
            )
        )
        val standbyRow = (standbyItems[2] as SettingsHubItem.GroupCard).rows.first { it.action == SettingsRowAction.AI_SHIELD }
        assertEquals("Ready (Smart Standby)", standbyRow.subtitle)

        val stoppedItems = buildWith(
            state = SettingsUiState(
                isAiRunning = false,
                isAiEngineActiveNow = false,
                isAiStandbyReady = false
            )
        )
        val stoppedRow = (stoppedItems[2] as SettingsHubItem.GroupCard).rows.first { it.action == SettingsRowAction.AI_SHIELD }
        assertEquals("Stopped", stoppedRow.subtitle)
    }

    @Test
    fun build_searchCommunityOrLoopholeKeyword_returnsCommunityReportRow() {
        val arItems = buildWith(query = "ثغرة")
        assertEquals(1, arItems.size)
        val arGroup = arItems[0] as SettingsHubItem.GroupCard
        assertEquals("system", arGroup.groupId)
        assertEquals(SettingsRowAction.COMMUNITY_REPORT, arGroup.rows[0].action)

        val enItems = buildWith(query = "community")
        assertEquals(1, enItems.size)
        val enGroup = enItems[0] as SettingsHubItem.GroupCard
        assertEquals("system", enGroup.groupId)
        assertEquals(SettingsRowAction.COMMUNITY_REPORT, enGroup.rows[0].action)
    }

    @Test
    fun build_systemGroup_placesCommunityBeforeDiagnostics() {
        val systemGroup = buildWith()[5] as SettingsHubItem.GroupCard
        val actions = systemGroup.rows.map { it.action }
        assertEquals(
            listOf(
                SettingsRowAction.OTA_UPDATES,
                SettingsRowAction.COMMUNITY_REPORT,
                SettingsRowAction.DIAGNOSTICS
            ),
            actions
        )
    }

    @Test
    fun build_withInlineStrings_rendersDynamicInlineActionsForOtaStates() {
        val inlineStrings = testStrings.copy(
            otaStatusReadyToInstall = "Ready to install",
            otaInlineCheck = "Check",
            otaInlineChecking = "Checking...",
            otaInlineUpdate = "Update",
            otaInlineDownloadingFormat = { pct -> "$pct%" },
            otaInlineVerifying = "Verify...",
            otaInlineInstall = "Install",
            otaInlineInstalling = "Installing...",
            otaInlineComplete = "Complete",
            otaInlineRetry = "Retry"
        )
        val info = OtaVersionInfo(68L, "1.99.7-beta.8", 1L, "hisn.apk", "https://example.com/h.apk", 100L)

        fun inlineFor(otaState: OtaUpdateState): SettingsRowInlineAction? {
            val items = SettingsHubListBuilder.build(
                state = SettingsUiState(otaState = otaState, appVersionName = "1.99.7-beta.7", appVersionCode = 67L),
                strings = inlineStrings,
                currentLanguageLabel = "English",
                currentThemeLabel = "System",
                searchQuery = ""
            )
            val group = items[5] as SettingsHubItem.GroupCard
            return group.rows.first { it.action == SettingsRowAction.OTA_UPDATES }.inlineAction
        }

        assertEquals(SettingsRowInlineAction("Check", enabled = true, emphasized = false), inlineFor(OtaUpdateState.Idle))
        assertEquals(SettingsRowInlineAction("Checking...", enabled = false, emphasized = false), inlineFor(OtaUpdateState.Checking))
        assertEquals(SettingsRowInlineAction("Update", enabled = true, emphasized = true), inlineFor(OtaUpdateState.UpdateAvailable(info)))
        assertEquals(SettingsRowInlineAction("42%", enabled = false, emphasized = false), inlineFor(OtaUpdateState.Downloading(42, 42, 100)))
        assertEquals(SettingsRowInlineAction("Verify...", enabled = false, emphasized = false), inlineFor(OtaUpdateState.Verifying))
        assertEquals(SettingsRowInlineAction("Install", enabled = true, emphasized = true), inlineFor(OtaUpdateState.ReadyToInstall(java.io.File("h.apk"), info)))
        assertEquals(SettingsRowInlineAction("Installing...", enabled = false, emphasized = false), inlineFor(OtaUpdateState.Installing))
        assertEquals(SettingsRowInlineAction("Retry", enabled = true, emphasized = false), inlineFor(OtaUpdateState.Error("fail")))
    }
}
