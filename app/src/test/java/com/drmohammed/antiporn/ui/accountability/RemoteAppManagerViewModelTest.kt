package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageEntity
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import com.drmohammed.antiporn.testing.FakeTestDevicePolicyDao
import com.drmohammed.antiporn.testing.FakeTestPartnerDao
import com.drmohammed.antiporn.testing.FakeTestPendingApprovalDao
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test
    fun `updateSessionCooldownMinutes validates range and enforces guardian floor`() {
        val base = RemoteAppManagerUiState(isLocalMode = true, isLoading = false, sessionCooldownMinutes = 10)
        assertTrue(RemoteAppManagerStateReducer.updateSessionCooldownMinutes(base, 0, aggregator) is SessionCooldownUpdateOutcome.InvalidRange)
        assertTrue(RemoteAppManagerStateReducer.updateSessionCooldownMinutes(base, -5, aggregator) is SessionCooldownUpdateOutcome.InvalidRange)
        assertTrue(RemoteAppManagerStateReducer.updateSessionCooldownMinutes(base, 121, aggregator) is SessionCooldownUpdateOutcome.InvalidRange)

        val valid = RemoteAppManagerStateReducer.updateSessionCooldownMinutes(base, 25, aggregator)
        assertTrue(valid is SessionCooldownUpdateOutcome.Applied)
        assertEquals(25, (valid as SessionCooldownUpdateOutcome.Applied).newState.sessionCooldownMinutes)
        assertTrue(valid.newState.hasUnsavedChanges)

        val snapshotPolicy = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(
                maxSessionMinutes = mapOf("com.yt" to 15),
                sessionCooldownMinutes = 20
            )
        )
        val supervisedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = true,
            guardianPolicySnapshot = snapshotPolicy.toJson(),
            appTimerConfig = AppTimerConfig(
                maxSessionMinutes = mapOf("com.yt" to 15),
                sessionCooldownMinutes = 20
            )
        )
        val supervisedState = RemoteAppManagerStateReducer.applyPolicyBaselines(
            RemoteAppManagerUiState(isLocalMode = true, isLoading = false),
            supervisedPolicy,
            aggregator
        )
        val weakened = RemoteAppManagerStateReducer.updateSessionCooldownMinutes(supervisedState, 10, aggregator)
        assertTrue(weakened is SessionCooldownUpdateOutcome.FloorViolated)
        assertEquals(20, (weakened as SessionCooldownUpdateOutcome.FloorViolated).floorMinutes)
    }

    @Test
    fun `local instant-save persists daily limit and cooldown immediately with hasUnsavedChanges false`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = true)
        try {
            val dailyOutcomeDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalDailyLimitMinutes("com.yt", 30) { dailyOutcomeDeferred.complete(it) }
            val dailyOutcome = withTimeout(5_000L) { dailyOutcomeDeferred.await() }
            assertEquals(LocalInstantSaveStatus.SAVED, dailyOutcome.status)
            assertFalse(env.vm.uiState.value.hasUnsavedChanges)
            assertEquals(30, env.policyRepo.getCurrentPolicy().appTimerConfig.dailyLimitsMinutes["com.yt"])
            val firstEvent = withTimeout(2_000L) { env.vm.events.first() }
            assertTrue(firstEvent is RemoteAppManagerEvent.InstantSaveResult && firstEvent.success)

            val noOpOutcomeDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalDailyLimitMinutes("com.yt", 30) { noOpOutcomeDeferred.complete(it) }
            assertEquals(LocalInstantSaveStatus.NO_OP, withTimeout(5_000L) { noOpOutcomeDeferred.await() }.status)

            val cooldownOutcomeDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalSessionCooldownMinutes(25) { cooldownOutcomeDeferred.complete(it) }
            val cooldownOutcome = withTimeout(5_000L) { cooldownOutcomeDeferred.await() }
            assertEquals(LocalInstantSaveStatus.SAVED, cooldownOutcome.status)
            assertFalse(env.vm.uiState.value.hasUnsavedChanges)
            assertEquals(25, env.policyRepo.getCurrentPolicy().appTimerConfig.sessionCooldownMinutes)

            val invalidLowDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalSessionCooldownMinutes(0) { invalidLowDeferred.complete(it) }
            val invalidHighDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalSessionCooldownMinutes(121) { invalidHighDeferred.complete(it) }
            assertEquals(LocalInstantSaveStatus.REJECTED_WITH_MESSAGE, withTimeout(5_000L) { invalidLowDeferred.await() }.status)
            assertEquals(LocalInstantSaveStatus.REJECTED_WITH_MESSAGE, withTimeout(5_000L) { invalidHighDeferred.await() }.status)
            assertEquals(25, env.policyRepo.getCurrentPolicy().appTimerConfig.sessionCooldownMinutes)
        } finally {
            env.dispose()
        }
    }

    @Test
    fun `remote mode keeps edits and cooldown updates in draft until saveChanges`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = false)
        try {
            assertFalse(env.vm.uiState.value.hasUnsavedChanges)

            env.vm.setDailyLimitMinutes("com.yt", 45)
            assertTrue(env.vm.uiState.value.hasUnsavedChanges)
            assertEquals(45, env.vm.uiState.value.appTimersMinutes["com.yt"])
            assertEquals(null, env.policyRepo.getCurrentPolicy().appTimerConfig.dailyLimitsMinutes["com.yt"])

            assertTrue(env.vm.setSessionCooldownMinutes(35))
            assertEquals(35, env.vm.uiState.value.sessionCooldownMinutes)
            assertTrue(env.vm.uiState.value.hasUnsavedChanges)

            assertFalse(env.vm.setSessionCooldownMinutes(0))
            assertFalse(env.vm.setSessionCooldownMinutes(150))
            assertEquals(35, env.vm.uiState.value.sessionCooldownMinutes)
            assertEquals(
                AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES,
                env.policyRepo.getCurrentPolicy().appTimerConfig.sessionCooldownMinutes
            )
        } finally {
            env.dispose()
        }
    }

    @Test
    fun `applyDiffOntoLatest merges changed sessionCooldownMinutes and preserves external update`() {
        val latest = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(sessionCooldownMinutes = 10)
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            initialSessionCooldownMinutes = 10,
            sessionCooldownMinutes = 40
        )
        val merged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, state)
        assertEquals(40, merged.appTimerConfig.sessionCooldownMinutes)

        // External change preserved when draft did not change
        val externalLatest = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(sessionCooldownMinutes = 25)
        )
        val unchangedDraft = RemoteAppManagerUiState(
            isLocalMode = true,
            initialSessionCooldownMinutes = 10,
            sessionCooldownMinutes = 10
        )
        val preserved = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(externalLatest, unchangedDraft)
        assertEquals(25, preserved.appTimerConfig.sessionCooldownMinutes)

        // Remote mode save diff persists changed sessionCooldownMinutes
        val remoteState = RemoteAppManagerUiState(
            isLocalMode = false,
            initialSessionCooldownMinutes = 10,
            sessionCooldownMinutes = 35
        )
        val remoteMerged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(latest, remoteState)
        assertEquals(35, remoteMerged.appTimerConfig.sessionCooldownMinutes)
    }

    @Test
    fun `local instant-save failure rolls back state cleanly and emits failure result`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = true)
        try {
            env.policyRepo.isDeviceOwnerProvider = { false }
            val outcomeDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalDailyLimitMinutes("com.yt", 20) { outcomeDeferred.complete(it) }
            val outcome = withTimeout(5_000L) { outcomeDeferred.await() }
            assertEquals(LocalInstantSaveStatus.FAILED_PERSIST, outcome.status)
            assertFalse(env.vm.uiState.value.hasUnsavedChanges)
            assertEquals(null, env.vm.uiState.value.appTimersMinutes["com.yt"])
            assertEquals(null, env.policyRepo.getCurrentPolicy().appTimerConfig.dailyLimitsMinutes["com.yt"])
            val event = withTimeout(2_000L) { env.vm.events.first() }
            assertTrue(event is RemoteAppManagerEvent.InstantSaveResult && !event.success)
        } finally {
            env.dispose()
        }
    }

    @Test
    fun `rapid consecutive local instant-save calls serialize and preserve both mutations`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = true)
        try {
            env.vm.ioDispatcher = Dispatchers.Default
            val dailyDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            val cooldownDeferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalDailyLimitMinutes("com.yt", 30) { dailyDeferred.complete(it) }
            env.vm.commitLocalSessionCooldownMinutes(22) { cooldownDeferred.complete(it) }

            val dailyOutcome = withTimeout(5_000L) { dailyDeferred.await() }
            val cooldownOutcome = withTimeout(5_000L) { cooldownDeferred.await() }
            assertEquals(LocalInstantSaveStatus.SAVED, dailyOutcome.status)
            assertEquals(LocalInstantSaveStatus.SAVED, cooldownOutcome.status)
            assertFalse(env.vm.uiState.value.hasUnsavedChanges)
            assertEquals(30, env.policyRepo.getCurrentPolicy().appTimerConfig.dailyLimitsMinutes["com.yt"])
            assertEquals(22, env.policyRepo.getCurrentPolicy().appTimerConfig.sessionCooldownMinutes)
        } finally {
            env.dispose()
        }
    }

    @Test
    fun `commitLocalMutation dispatches onResult on mainDispatcher rather than ioDispatcher`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = true)
        try {
            var mainDispatchCount = 0
            val trackingMainDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    mainDispatchCount++
                    block.run()
                }
            }
            env.vm.ioDispatcher = Dispatchers.Default
            env.vm.mainDispatcher = trackingMainDispatcher
            val deferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalDailyLimitMinutes("com.yt", 25) { deferred.complete(it) }
            val outcome = withTimeout(5_000L) { deferred.await() }
            assertEquals(LocalInstantSaveStatus.SAVED, outcome.status)
            assertEquals(1, mainDispatchCount)
        } finally {
            env.dispose()
        }
    }

    @Test
    fun `commitLocalDailyLimitMinutes with onResult suppresses duplicate toast event on rejection`() = runBlocking {
        val env = createVmTestEnv(isLocalMode = true)
        try {
            val deferred = CompletableDeferred<LocalInstantSaveOutcome>()
            env.vm.commitLocalSessionCooldownMinutes(0) { deferred.complete(it) }
            val outcome = withTimeout(5_000L) { deferred.await() }
            assertEquals(LocalInstantSaveStatus.REJECTED_WITH_MESSAGE, outcome.status)
            assertEquals(com.drmohammed.antiporn.R.string.app_control_cooldown_invalid_range, outcome.errorResId)
            val leakedEvent = kotlinx.coroutines.withTimeoutOrNull(100L) { env.vm.events.first() }
            assertEquals(null, leakedEvent)
        } finally {
            env.dispose()
        }
    }

    private class VmTestEnv(
        val scope: CoroutineScope,
        val policyRepo: PolicyRepository,
        val vm: RemoteAppManagerViewModel
    ) {
        fun dispose() {
            scope.cancel()
            PolicyRepository.setInstance(null)
            AccountabilityRepository.setInstance(null)
            TrustedTimeProvider.resetForTesting()
        }
    }

    private fun createVmTestEnv(isLocalMode: Boolean): VmTestEnv = runBlocking {
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { 10_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_790_000_000_000L }
        TrustedTimeProvider.setAnchorForTesting(1_790_000_000_000L, 10_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = FakeTestApplicationContext()
        val policyDao = FakeTestDevicePolicyDao()
        val partnerDao = FakeTestPartnerDao()
        val approvalDao = FakeTestPendingApprovalDao()
        val accRepo = AccountabilityRepository(app, partnerDao, policyDao)
        AccountabilityRepository.setInstance(accRepo)
        val policyRepo = PolicyRepository(context = app, policyDao = policyDao, partnerDao = partnerDao).apply {
            isDeviceOwnerProvider = { true }
        }
        PolicyRepository.setInstance(policyRepo)
        withTimeout(5_000L) {
            while (!policyRepo.isInitialPolicyLoaded) delay(5L)
        }
        val approvalRepo = ApprovalRepository(app, approvalDao)
        val appTimerRepo = AppTimerRepository(app, NoOpUsageDao(), AppTimerActiveSessionStore(app))
        val loader = RemoteAppManagerDataLoader(policyRepo, AppInventoryManager(app, scope), approvalRepo, appTimerRepo)
        val saveUseCase = RemoteAppManagerSaveUseCase(policyRepo, accRepo, approvalRepo)
        val vm = RemoteAppManagerViewModel(
            application = app,
            policyRepository = policyRepo,
            accountabilityRepository = accRepo,
            approvalRepository = approvalRepo,
            appTimerRepository = appTimerRepo,
            aggregator = aggregator,
            dataLoader = loader,
            saveUseCase = saveUseCase
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
            mainDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = scope
        }
        // Seed state cleanly without firing real Android/Firebase loaders.
        val field = RemoteAppManagerViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(vm) as MutableStateFlow<RemoteAppManagerUiState>
        stateFlow.value = RemoteAppManagerStateReducer.applyPolicyBaselines(
            RemoteAppManagerUiState(
                isLocalMode = isLocalMode,
                isLoading = false,
                wardId = if (isLocalMode) "" else "ward-1",
                allApps = listOf(InstalledAppDto("com.yt", "YouTube"))
            ),
            policyRepo.getCurrentPolicy(),
            aggregator
        )
        VmTestEnv(scope, policyRepo, vm)
    }

    private class NoOpUsageDao : AppDailyUsageDao {
        override fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>> = MutableStateFlow(emptyList())
        override fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity> = emptyList()
        override suspend fun getUsageInRange(startDateKey: String, endDateKey: String): List<AppDailyUsageEntity> = emptyList()
        override fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity? = null
        override fun upsertUsageBlocking(entity: AppDailyUsageEntity) {}
        override fun deleteOlderThanBlocking(cutoffDateKey: String): Int = 0
        override fun clearAllBlocking() {}
    }
}
