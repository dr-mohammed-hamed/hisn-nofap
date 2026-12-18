package com.drmohammed.antiporn.appmanager

import com.drmohammed.antiporn.appmanager.domain.ActiveFreezeReason
import com.drmohammed.antiporn.appmanager.domain.ManagedAppAggregationInput
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedAppStateAggregatorTest {

    private val aggregator = ManagedAppStateAggregator()

    @Test
    fun `aggregate in local mode unifies leases, timers, curfew, shields, approvals, and counts`() {
        val now = 1_000_000L
        val snapshotPolicy = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(dailyLimitsMinutes = mapOf("com.video.app" to 45))
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = true,
            guardianPolicySnapshot = snapshotPolicy.toJson().toString(),
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.video.app" to 30, "com.social.app" to 20),
                guardianFloorLimitsMinutes = mapOf("com.video.app" to 30)
            ),
            waqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.video.app")),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    "com.video.app" to AppPageShieldPolicy(
                        packageName = "com.video.app",
                        enabledPageIds = setOf("youtube_shorts")
                    )
                )
            ),
            isScreenAiEnabledGlobally = true
        )

        val apps = listOf(
            InstalledAppDto(packageName = "com.video.app", appName = "Video", isSuspended = true),
            InstalledAppDto(packageName = "com.social.app", appName = "Social", isSuspended = false),
            InstalledAppDto(packageName = "com.frozen.app", appName = "Frozen247", isSuspended = true),
            InstalledAppDto(packageName = "com.pending.app", appName = "NewApp", isSuspended = true),
            InstalledAppDto(packageName = "com.clean.app", appName = "Clean", isSuspended = false)
        )

        val leases = mapOf(
            "com.video.app" to listOf(
                FreezeLeaseStore.FreezeLease(
                    packageName = "com.video.app",
                    ownerShieldId = FreezeLeaseStore.SHIELD_APP_TIMER,
                    appName = "Video",
                    freezeStartEpochMs = now - 5_000L,
                    freezeEndEpochMs = now + 3_600_000L,
                    durationMinutes = 60
                )
            )
        )

        val (list, counts) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = apps,
                policy = policy,
                draftBlacklist = setOf("com.frozen.app"),
                draftCurfewWhitelist = setOf("com.clean.app"),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = setOf("com.clean.app"),
                draftCustomAiScan = setOf("com.social.app"),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = policy.appTimerConfig.dailyLimitsMinutes,
                localActiveLeasesByPkg = leases,
                localTodayUsageMillisByPkg = mapOf(
                    "com.video.app" to 30 * 60_000L,
                    "com.social.app" to 5 * 60_000L
                ),
                todayDateKey = "2026-11-29",
                localPendingApprovalPkgs = setOf("com.pending.app"),
                isLocalMode = true,
                nowEpochMs = now
            )
        )

        val byPkg = list.associateBy { it.packageName }

        val video = byPkg.getValue("com.video.app")
        assertEquals(ActiveFreezeReason.APP_TIMER, video.activeFreezeReason)
        assertFalse(video.canQuickUnsuspend)
        assertTrue(video.isDailyTimerExhausted)
        assertEquals(30, video.guardianFloorLimitMinutes)
        assertTrue(video.isWaqfaTargeted)
        assertTrue(video.hasPageShieldRules)
        assertEquals(1, video.pageShieldEnabledCount)

        val social = byPkg.getValue("com.social.app")
        assertNull(social.activeFreezeReason)
        assertEquals(20, social.dailyLimitMinutes)
        assertEquals(300, social.dailyUsedSeconds)
        assertEquals(900, social.dailyRemainingSeconds)
        assertFalse(social.isDailyTimerExhausted)
        assertTrue(social.isAiScanActive)

        val pending = byPkg.getValue("com.pending.app")
        assertEquals(ActiveFreezeReason.APPROVAL_LOCK, pending.activeFreezeReason)
        assertTrue(pending.canQuickUnsuspend)

        assertEquals(5, counts.all)
        assertEquals(3, counts.frozenNow)
        assertEquals(2, counts.dailyTimer)
        assertEquals(1, counts.frozen247)
        assertEquals(3, counts.protectedShields)
        assertEquals(1, counts.curfewAllowed)
        assertEquals(1, counts.newPending)

        assertTrue(video.matchesFilter(ManagedAppFilter.FROZEN_NOW))
        assertTrue(video.matchesFilter(ManagedAppFilter.DAILY_TIMER))
        assertFalse(video.matchesFilter(ManagedAppFilter.FROZEN_247))
    }

    @Test
    fun `aggregate in remote mode blocks quick unsuspend when synced freeze owner is app_timer`() {
        val dto = InstalledAppDto(
            packageName = "com.tiktok",
            appName = "TikTok",
            isSuspended = true,
            activeFreezeOwners = listOf(FreezeLeaseStore.SHIELD_APP_TIMER),
            freezeUntilEpochMs = 2_000_000L,
            dailyUsedSecondsToday = 1800,
            dailyUsageDayKey = "2026-11-29"
        )
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = AppTimerConfig(dailyLimitsMinutes = mapOf("com.tiktok" to 30))
        )

        val (list, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(dto),
                policy = policy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = policy.appTimerConfig.dailyLimitsMinutes,
                todayDateKey = "2026-11-29",
                isLocalMode = false
            )
        )

        val item = list.single()
        assertEquals(ActiveFreezeReason.APP_TIMER, item.activeFreezeReason)
        assertFalse(item.canQuickUnsuspend)
        assertTrue(item.isDailyTimerExhausted)
        assertEquals(2_000_000L, item.freezeUntilEpochMs)
    }

    @Test
    fun `rejected app allows quick unsuspend when not blocked by local supervised self-control`() {
        val dto = InstalledAppDto(packageName = "com.rejected.app", appName = "Rejected", isSuspended = true)
        val lockedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            isSelfControlAllowed = true,
            selfControlAppsAllowed = false
        )
        val (lockedList, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(dto),
                policy = lockedPolicy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                localRejectedApprovalPkgs = setOf("com.rejected.app"),
                isLocalMode = true
            )
        )
        assertFalse(lockedList.single().canQuickUnsuspend)

        val allowedPolicy = lockedPolicy.copy(selfControlAppsAllowed = true)
        val (allowedList, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(dto),
                policy = allowedPolicy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                localRejectedApprovalPkgs = setOf("com.rejected.app"),
                isLocalMode = true
            )
        )
        assertTrue(allowedList.single().canQuickUnsuspend)

        val (remoteList, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(dto),
                policy = lockedPolicy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                localRejectedApprovalPkgs = setOf("com.rejected.app"),
                isLocalMode = false
            )
        )
        assertTrue(remoteList.single().canQuickUnsuspend)
    }

    @Test
    fun `resolveFreezeLeases uses maximum freezeEndEpochMs across active leases`() {
        val now = 1_000_000L
        val dto = InstalledAppDto(packageName = "com.multi.lease", appName = "Multi", isSuspended = true)
        val leases = mapOf(
            "com.multi.lease" to listOf(
                FreezeLeaseStore.FreezeLease(
                    packageName = "com.multi.lease",
                    ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
                    appName = "Multi",
                    freezeStartEpochMs = now - 1_000L,
                    freezeEndEpochMs = now + 60_000L,
                    durationMinutes = 1
                ),
                FreezeLeaseStore.FreezeLease(
                    packageName = "com.multi.lease",
                    ownerShieldId = FreezeLeaseStore.SHIELD_WORD_SHIELD,
                    appName = "Multi",
                    freezeStartEpochMs = now - 1_000L,
                    freezeEndEpochMs = now + 300_000L,
                    durationMinutes = 5
                )
            )
        )

        val (list, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(dto),
                policy = DevicePolicyBundle.defaultPolicy(),
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                localActiveLeasesByPkg = leases,
                isLocalMode = true,
                nowEpochMs = now
            )
        )

        assertEquals(now + 300_000L, list.single().freezeUntilEpochMs)
    }

    @Test
    fun `aggregate populates scheduleWindows, ActiveFreezeReason APP_SCHEDULE, and scheduled filter count`() {
        val now = 1_000_000L
        val window = com.drmohammed.antiporn.core.model.AppScheduleWindow(20 * 60, 5 * 60)
        val apps = listOf(
            InstalledAppDto(packageName = "com.video.app", appName = "Video", isSuspended = true),
            InstalledAppDto(packageName = "com.clean.app", appName = "Clean", isSuspended = false)
        )
        val leases = mapOf(
            "com.video.app" to listOf(
                FreezeLeaseStore.FreezeLease(
                    packageName = "com.video.app",
                    ownerShieldId = FreezeLeaseStore.SHIELD_APP_SCHEDULE,
                    appName = "Video",
                    freezeStartEpochMs = now - 5_000L,
                    freezeEndEpochMs = now + 3_600_000L,
                    durationMinutes = 60
                )
            )
        )

        val (list, counts) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = apps,
                policy = DevicePolicyBundle.defaultPolicy(),
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                draftAppSchedules = mapOf("com.video.app" to listOf(window)),
                localActiveLeasesByPkg = leases,
                isLocalMode = true,
                nowEpochMs = now
            )
        )

        val video = list.first { it.packageName == "com.video.app" }
        assertEquals(ActiveFreezeReason.APP_SCHEDULE, video.activeFreezeReason)
        assertTrue(video.hasActiveSchedule)
        assertEquals(listOf(window), video.scheduleWindows)
        assertTrue(video.matchesFilter(ManagedAppFilter.SCHEDULED))
        assertEquals(1, counts.scheduled)
    }

    @Test
    fun `aggregate marks guardianLockedScheduleWindows in supervised local mode`() {
        val window = com.drmohammed.antiporn.core.model.AppScheduleWindow(20 * 60, 5 * 60)
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appScheduleConfig = com.drmohammed.antiporn.core.model.AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf("com.video.app" to listOf(window)),
                guardianLockedSchedules = mapOf("com.video.app" to listOf(window))
            )
        )

        val (list, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = listOf(InstalledAppDto(packageName = "com.video.app", appName = "Video")),
                policy = policy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = emptySet(),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                draftAppSchedules = policy.appScheduleConfig.appSchedules,
                isLocalMode = true
            )
        )

        val video = list.single()
        assertEquals(listOf(window), video.guardianLockedScheduleWindows)
        assertFalse(video.isScheduleLockedByGuardian)
    }

    @Test
    fun `aggregate excludes exempt system apps and banking apps from isAiScanConfigured`() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(isScreenAiEnabledGlobally = true)
        val apps = listOf(
            InstalledAppDto(packageName = "com.android.settings", appName = "Settings"),
            InstalledAppDto(packageName = "com.egyptianbanks.instapay", appName = "InstaPay"),
            InstalledAppDto(packageName = "com.google.android.youtube", appName = "YouTube")
        )

        val (list, _) = aggregator.aggregate(
            ManagedAppAggregationInput(
                apps = apps,
                policy = policy,
                draftBlacklist = emptySet(),
                draftCurfewWhitelist = emptySet(),
                draftCurfewVpnBypass = emptySet(),
                draftProtectedApps = emptySet(),
                draftCustomAiScan = setOf("com.android.settings", "com.egyptianbanks.instapay"),
                draftExcludedAiScan = emptySet(),
                draftDailyLimitsMinutes = emptyMap(),
                isLocalMode = true
            )
        )

        val byPkg = list.associateBy { it.packageName }
        assertFalse(byPkg.getValue("com.android.settings").isAiScanConfigured)
        assertFalse(byPkg.getValue("com.egyptianbanks.instapay").isAiScanConfigured)
        assertTrue(byPkg.getValue("com.google.android.youtube").isAiScanConfigured)
    }
}
