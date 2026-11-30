package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.model.InstalledAppDto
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
}
