package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAppManagerViewModelTest {

    private val aggregator = ManagedAppStateAggregator()

    @Test
    fun `applyDiffOntoLatest in local mode performs three-way merge on dailyLimitsMinutes`() {
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialAppTimersMinutes = mapOf("com.keep" to 30, "com.remove" to 20),
            appTimersMinutes = mapOf("com.keep" to 15, "com.add.self" to 45)
        )
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.keep" to 30, "com.remove" to 20, "com.peer.added" to 60),
                guardianFloorLimitsMinutes = mapOf("com.keep" to 30)
            )
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)

        assertEquals(
            mapOf("com.keep" to 15, "com.add.self" to 45, "com.peer.added" to 60),
            merged.appTimerConfig.dailyLimitsMinutes
        )
        assertEquals(mapOf("com.keep" to 30), merged.appTimerConfig.guardianFloorLimitsMinutes)
    }

    @Test
    fun `applyDiffOntoLatest in remote guardian mode updates floor limits and removes ward-tightened floor when cleared`() {
        val state = RemoteAppManagerUiState(
            isLocalMode = false,
            initialAppTimersMinutes = mapOf("com.youtube" to 20, "com.tiktok" to 30),
            appTimersMinutes = mapOf("com.tiktok" to 15, "com.reddit" to 25)
        )
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(
                dailyLimitsMinutes = mapOf("com.youtube" to 20, "com.tiktok" to 30, "com.ward.self" to 40),
                guardianFloorLimitsMinutes = mapOf("com.youtube" to 45, "com.tiktok" to 30)
            )
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)

        assertEquals(
            mapOf("com.tiktok" to 15, "com.reddit" to 25, "com.ward.self" to 40),
            merged.appTimerConfig.dailyLimitsMinutes
        )
        assertEquals(
            mapOf("com.tiktok" to 15, "com.reddit" to 25),
            merged.appTimerConfig.guardianFloorLimitsMinutes
        )
    }

    @Test
    fun `updateDailyLimit enforces guardian floor and selfControlAppsAllowed lock in local supervised mode`() {
        val lockedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = false,
            appTimerConfig = AppTimerConfig(dailyLimitsMinutes = mapOf("com.yt" to 30))
        )
        val lockedState = RemoteAppManagerUiState(
            isLocalMode = true,
            isLoading = false,
            currentPolicy = lockedPolicy,
            allApps = listOf(InstalledAppDto("com.yt", "YouTube")),
            appTimersMinutes = mapOf("com.yt" to 30),
            initialAppTimersMinutes = mapOf("com.yt" to 30)
        )
        val lockedOutcome = RemoteAppManagerStateReducer.updateDailyLimit(lockedState, "com.yt", 10, aggregator)
        assertTrue(lockedOutcome is DailyLimitUpdateOutcome.LockedByGuardian)

        val floorPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appTimerConfig = AppTimerConfig(
                dailyLimitsMinutes = mapOf("com.yt" to 30),
                guardianFloorLimitsMinutes = mapOf("com.yt" to 30)
            )
        )
        val baseState = RemoteAppManagerStateReducer.applyPolicyBaselines(
            RemoteAppManagerUiState(
                isLocalMode = true,
                isLoading = false,
                allApps = listOf(InstalledAppDto("com.yt", "YouTube"))
            ),
            floorPolicy,
            aggregator
        )

        val weakenOutcome = RemoteAppManagerStateReducer.updateDailyLimit(baseState, "com.yt", 45, aggregator)
        assertTrue(weakenOutcome is DailyLimitUpdateOutcome.FloorViolated)
        assertEquals(30, (weakenOutcome as DailyLimitUpdateOutcome.FloorViolated).floorMinutes)

        val removeOutcome = RemoteAppManagerStateReducer.updateDailyLimit(baseState, "com.yt", null, aggregator)
        assertTrue(removeOutcome is DailyLimitUpdateOutcome.FloorViolated)

        val tightenOutcome = RemoteAppManagerStateReducer.updateDailyLimit(baseState, "com.yt", 15, aggregator)
        assertTrue(tightenOutcome is DailyLimitUpdateOutcome.Applied)
        val newState = (tightenOutcome as DailyLimitUpdateOutcome.Applied).newState
        assertEquals(15, newState.appTimersMinutes["com.yt"])
        assertTrue(newState.hasUnsavedChanges)
    }

    @Test
    fun `state reducer recomputes filters, search, and mutually exclusive curfew toggles`() {
        val initial = RemoteAppManagerUiState(
            isLocalMode = false,
            isLoading = false,
            allApps = listOf(
                InstalledAppDto("com.one", "One App"),
                InstalledAppDto("com.two", "Two App", activeFreezeOwners = listOf(FreezeLeaseStore.SHIELD_WAQFA), isSuspended = true)
            ),
            initialCurfewWhitelist = setOf("com.one"),
            customCurfewWhitelist = setOf("com.one"),
            initialCurfewVpnBypass = setOf("com.one"),
            curfewVpnBypass = setOf("com.one")
        )

        val frozenFiltered = RemoteAppManagerStateReducer.recomputeDerived(
            initial.copy(selectedFilter = ManagedAppFilter.FROZEN_NOW),
            aggregator
        )
        assertEquals(1, frozenFiltered.displayedOverviews.size)
        assertEquals("com.two", frozenFiltered.displayedOverviews.single().packageName)

        val searched = RemoteAppManagerStateReducer.recomputeDerived(
            initial.copy(selectedFilter = ManagedAppFilter.ALL, searchQuery = "one"),
            aggregator
        )
        assertEquals(1, searched.displayedOverviews.size)
        assertEquals("com.one", searched.displayedOverviews.single().packageName)

        val frozenState = RemoteAppManagerStateReducer.toggleFreeze247(initial, "com.one", isFrozen = true, aggregator)
        assertTrue("com.one" in frozenState.customBlacklist)
        assertFalse("com.one" in frozenState.customCurfewWhitelist)
        assertFalse("com.one" in frozenState.curfewVpnBypass)

        val unfrozenState = RemoteAppManagerStateReducer.toggleFreeze247(frozenState, "com.one", isFrozen = false, aggregator)
        assertFalse("com.one" in unfrozenState.customBlacklist)
        assertTrue("com.one" in unfrozenState.customCurfewWhitelist)
        assertTrue("com.one" in unfrozenState.curfewVpnBypass)
    }

    @Test
    fun `mergeSubScreenPolicyResult updates waqfa and pageShield without wiping unsaved drafts`() {
        val baseState = RemoteAppManagerUiState(
            isLocalMode = false,
            isLoading = false,
            allApps = listOf(InstalledAppDto("com.yt", "YouTube")),
            customBlacklist = setOf("com.draft.frozen"),
            initialBlacklist = emptySet(),
            appTimersMinutes = mapOf("com.yt" to 25),
            initialAppTimersMinutes = emptyMap()
        )
        val subScreenPolicy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.yt")),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    "com.yt" to AppPageShieldPolicy("com.yt", enabledPageIds = setOf("shorts", "explore"))
                )
            )
        )

        val merged = RemoteAppManagerStateReducer.mergeSubScreenPolicyResult(baseState, subScreenPolicy, aggregator)

        assertTrue(merged.hasUnsavedChanges)
        assertEquals(setOf("com.draft.frozen"), merged.customBlacklist)
        assertEquals(mapOf("com.yt" to 25), merged.appTimersMinutes)
        val yt = merged.allOverviews.single { it.packageName == "com.yt" }
        assertTrue(yt.isWaqfaTargeted)
        assertTrue(yt.hasPageShieldRules)
        assertEquals(2, yt.pageShieldEnabledCount)
    }

    @Test
    fun `applyPolicyBaselines clears unsaved dirty state after partial approval failure`() {
        val updatedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            customBlacklistPackages = emptySet()
        )
        val dirtyState = RemoteAppManagerUiState(
            isLocalMode = true,
            isSaving = true,
            allApps = listOf(InstalledAppDto("com.app", "App", isSuspended = true)),
            initialBlacklist = setOf("com.app"),
            customBlacklist = emptySet()
        )
        assertTrue(dirtyState.hasUnsavedChanges)

        val synced = RemoteAppManagerStateReducer.applyPolicyBaselines(
            dirtyState.copy(isSaving = false),
            updatedPolicy,
            aggregator
        )

        assertFalse(synced.isSaving)
        assertFalse(synced.hasUnsavedChanges)
        assertEquals(emptySet<String>(), synced.initialBlacklist)
    }

    @Test
    fun `clearing pending and rejected sets updates derived approval state and counts`() {
        val stateWithPending = RemoteAppManagerStateReducer.recomputeDerived(
            RemoteAppManagerUiState(
                isLocalMode = true,
                isLoading = false,
                allApps = listOf(InstalledAppDto("com.new.app", "NewApp", isSuspended = true)),
                localPendingApprovalPkgs = setOf("com.new.app")
            ),
            aggregator
        )
        assertEquals(1, stateWithPending.filterCounts.newPending)
        assertTrue(stateWithPending.allOverviews.single().isApprovalPending)

        val cleared = RemoteAppManagerStateReducer.recomputeDerived(
            stateWithPending.copy(
                allApps = listOf(InstalledAppDto("com.new.app", "NewApp", isSuspended = false)),
                localPendingApprovalPkgs = emptySet(),
                localRejectedApprovalPkgs = emptySet()
            ),
            aggregator
        )
        assertEquals(0, cleared.filterCounts.newPending)
        assertFalse(cleared.allOverviews.single().isApprovalPending)
    }

    @Test
    fun `resolveRemoteCurfewTargetPackages handles allow list and block list modes`() {
        val apps = listOf(
            InstalledAppDto("com.allowed", "Allowed"),
            InstalledAppDto("com.blocked", "Blocked"),
            InstalledAppDto("com.curfew.black", "CurfewBlack"),
            InstalledAppDto("com.android.chrome", "Chrome"),
            InstalledAppDto("com.android.settings", "Settings"),
            InstalledAppDto("com.sec.android.app.samsungapps", "Galaxy Store"),
            InstalledAppDto("com.android.vending", "Play Store")
        )

        val allowPolicy = DevicePolicyBundle.defaultPolicy().copy(
            curfewAppMode = FortressAppMode.ALLOW_LIST,
            customCurfewWhitelistPackages = setOf("com.allowed", "com.blocked", "com.sec.android.app.samsungapps"),
            customBlacklistPackages = setOf("com.blocked")
        )
        val allowTargets = RemoteAppManagerDataLoader.resolveRemoteCurfewTargetPackages(apps, allowPolicy)
        assertTrue("com.blocked" in allowTargets)
        assertTrue("com.android.chrome" in allowTargets)
        assertTrue("com.sec.android.app.samsungapps" in allowTargets)
        assertFalse("com.allowed" in allowTargets)
        assertFalse("com.android.settings" in allowTargets)
        assertFalse("com.android.vending" in allowTargets)

        val blockPolicy = DevicePolicyBundle.defaultPolicy().copy(
            curfewAppMode = FortressAppMode.BLOCK_LIST,
            customCurfewBlacklistPackages = setOf("com.curfew.black"),
            customBlacklistPackages = setOf("com.blocked")
        )
        val blockTargets = RemoteAppManagerDataLoader.resolveRemoteCurfewTargetPackages(apps, blockPolicy)
        assertFalse("com.android.chrome" in blockTargets)
        assertEquals(setOf("com.blocked", "com.curfew.black"), blockTargets)
    }

    @Test
    fun `parseAndSortInventory never synthesizes orphan rows for uninstalled policy packages and filters critical apps`() {
        val policyWithUninstalledRefs = DevicePolicyBundle.defaultPolicy().copy(
            customBlacklistPackages = setOf("com.uninstalled.blacklisted"),
            customCurfewWhitelistPackages = setOf("com.uninstalled.whitelisted"),
            curfewVpnBypassPackages = setOf("com.uninstalled.vpnbypass"),
            protectedAppPackages = setOf("com.uninstalled.protected"),
            customAiScanPackages = setOf("com.uninstalled.aiscan"),
            appTimerConfig = AppTimerConfig(dailyLimitsMinutes = mapOf("com.uninstalled.timed" to 30))
        )

        val emptyDocResult = RemoteAppManagerDataLoader.parseAndSortInventoryDoc(null, policyWithUninstalledRefs)
        assertTrue("Expected no synthesized orphan rows when inventoryDoc is null", emptyDocResult.isEmpty())

        val rawApps = listOf(
            mapOf("packageName" to "com.whatsapp", "appName" to "WhatsApp"),
            mapOf("packageName" to "com.drmohammed.antiporn", "appName" to "Hisn"),
            mapOf("packageName" to "com.android.settings", "appName" to "Settings"),
            mapOf("packageName" to "com.android.systemui", "appName" to "System UI"),
            mapOf("packageName" to "", "appName" to "Blank")
        )
        val parsed = RemoteAppManagerDataLoader.parseAndSortRawApps(rawApps)
        assertEquals(listOf("com.whatsapp"), parsed.map { it.packageName })
    }

    @Test
    fun `computeLocalAiRunning treats healthy OnDemand standby with enabled policy as active`() {
        val enabledPolicy = DevicePolicyBundle.defaultPolicy().copy(isScreenAiEnabledGlobally = true)
        val disabledPolicy = DevicePolicyBundle.defaultPolicy().copy(isScreenAiEnabledGlobally = false)

        assertTrue(
            RemoteAppManagerViewModel.computeLocalAiRunning(
                isProjectionRunning = false,
                isStandaloneActive = false,
                policy = enabledPolicy,
                isStandbyHealthy = true
            )
        )
        assertFalse(
            RemoteAppManagerViewModel.computeLocalAiRunning(
                isProjectionRunning = false,
                isStandaloneActive = false,
                policy = enabledPolicy,
                isStandbyHealthy = false
            )
        )
        assertFalse(
            RemoteAppManagerViewModel.computeLocalAiRunning(
                isProjectionRunning = false,
                isStandaloneActive = false,
                policy = disabledPolicy,
                isStandbyHealthy = true
            )
        )
        assertTrue(
            RemoteAppManagerViewModel.computeLocalAiRunning(
                isProjectionRunning = false,
                isStandaloneActive = true,
                policy = disabledPolicy,
                isStandbyHealthy = false
            )
        )
    }

    @Test
    fun `applyAppManagerDiffOntoLatest does not resurrect disabled waqfa targets and auto-enables waqfa`() {
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(isEnabled = false, targetPackages = setOf("com.stale"))
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialWaqfaTargetPackages = emptySet(),
            waqfaTargetPackages = setOf("com.added")
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)

        assertTrue(merged.waqfaConfig.isEnabled)
        assertEquals(setOf("com.added"), merged.waqfaConfig.targetPackages)
    }

    @Test
    fun `applyAppManagerDiffOntoLatest merges inline page shield toggle and preserves reaction`() {
        val existingPolicy = AppPageShieldPolicy(
            packageName = "com.google.android.youtube",
            enabledPageIds = setOf("existing_page"),
            reaction = com.drmohammed.antiporn.pageshield.model.PageShieldReaction.EXIT_AND_FREEZE,
            freezeDurationMinutes = 30
        )
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf("com.google.android.youtube" to existingPolicy)
            )
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialPageShieldEnabledPages = mapOf("com.google.android.youtube" to setOf("existing_page")),
            pageShieldEnabledPages = mapOf("com.google.android.youtube" to setOf("existing_page", "youtube_shorts"))
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)
        val yt = merged.pageShieldConfig.appPolicies["com.google.android.youtube"]

        assertTrue(merged.pageShieldConfig.isEnabled)
        assertEquals(setOf("existing_page", "youtube_shorts"), yt?.enabledPageIds)
        assertEquals(com.drmohammed.antiporn.pageshield.model.PageShieldReaction.EXIT_AND_FREEZE, yt?.reaction)
        assertEquals(30, yt?.freezeDurationMinutes)
    }

    @Test
    fun `applyAppManagerDiffOntoLatest merges inline hidden browser toggle defaults to BOTH and preserves custom mode`() {
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = mapOf(
                    "com.existing" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.WEBVIEW_ONLY
                )
            )
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialHiddenBrowserPackages = setOf("com.existing"),
            hiddenBrowserPackages = setOf("com.existing", "com.new.app")
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)

        assertTrue(merged.hiddenBrowserShieldConfig.isEnabled)
        assertEquals(
            com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.WEBVIEW_ONLY,
            merged.hiddenBrowserShieldConfig.appRules["com.existing"]
        )
        assertEquals(
            com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.BOTH,
            merged.hiddenBrowserShieldConfig.appRules["com.new.app"]
        )
    }

    @Test
    fun `applyAppManagerDiffOntoLatest does not resurrect disabled hidden browser rules`() {
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = false,
                appRules = mapOf(
                    "com.stale" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.WEBVIEW_ONLY
                )
            )
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialHiddenBrowserPackages = emptySet(),
            hiddenBrowserPackages = setOf("com.new.app")
        )

        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)

        assertTrue(merged.hiddenBrowserShieldConfig.isEnabled)
        assertEquals(setOf("com.new.app"), merged.hiddenBrowserShieldConfig.appRules.keys)
        assertEquals(
            com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.BOTH,
            merged.hiddenBrowserShieldConfig.appRules["com.new.app"]
        )
    }
}
