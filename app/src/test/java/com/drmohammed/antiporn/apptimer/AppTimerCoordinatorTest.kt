package com.drmohammed.antiporn.apptimer

import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageEntity
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.engine.AppTimerAlarmScheduler
import com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AppTimerCoordinatorTest {

    private lateinit var context: FakeTestApplicationContext
    private lateinit var dao: FakeAppDailyUsageDao
    private lateinit var sessionStore: AppTimerActiveSessionStore
    private lateinit var repository: AppTimerRepository
    private lateinit var coordinator: AppTimerCoordinator

    private val utc = ZoneId.of("UTC")
    private var nowEpochMs = 0L
    private var nowElapsedMs = 10_000L
    private var isInteractiveUnlocked = true
    private var currentPolicy = DevicePolicyBundle.defaultPolicy()
    private val frozenPackages = mutableSetOf<String>()
    private val sessionFrozenPackages = mutableListOf<Pair<String, Int>>()
    private val immunePackages = mutableSetOf("com.drmohammed.antiporn", "com.android.settings", "com.android.launcher3")

    private val scheduledMilestones = mutableListOf<Triple<String, String, Long>>() // pkg, milestone, delayMs
    private var milestoneCancelledCount = 0
    private var lastMidnightAlarmEpoch: Long? = null
    private var midnightScheduleCount = 0
    private val warningAlerts = mutableListOf<Pair<String, Int>>()
    private val frozenAlerts = mutableListOf<Pair<String, Int>>()
    private var navigatedHomeCount = 0

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        dao = FakeAppDailyUsageDao()
        sessionStore = AppTimerActiveSessionStore(context).apply {
            clearAllSync()
            bootCountOverride = { 7 }
        }
        nowEpochMs = ZonedDateTime.of(2026, 11, 29, 14, 0, 0, 0, utc).toInstant().toEpochMilli()
        nowElapsedMs = 10_000L
        isInteractiveUnlocked = true
        frozenPackages.clear()
        sessionFrozenPackages.clear()
        scheduledMilestones.clear()
        milestoneCancelledCount = 0
        lastMidnightAlarmEpoch = null
        midnightScheduleCount = 0
        warningAlerts.clear()
        frozenAlerts.clear()
        navigatedHomeCount = 0

        AppTimerDateBoundaryHelper.nowEpochOverride = { nowEpochMs }
        AppTimerDateBoundaryHelper.zoneIdOverride = { utc }
        AppTimerAlarmScheduler.scheduleMilestoneOverride = { pkg, _, milestone, delay ->
            scheduledMilestones.add(Triple(pkg, milestone, delay))
        }
        AppTimerAlarmScheduler.cancelMilestoneOverride = { milestoneCancelledCount++ }
        AppTimerAlarmScheduler.scheduleMidnightOverride = { epoch ->
            lastMidnightAlarmEpoch = epoch
            midnightScheduleCount++
        }
        AppTimerAlarmScheduler.cancelMidnightOverride = { lastMidnightAlarmEpoch = null }

        repository = AppTimerRepository(context, dao, sessionStore).apply {
            policyProvider = { currentPolicy }
            elapsedRealtimeProvider = { nowElapsedMs }
            freezeCheckOverride = { pkg -> pkg in frozenPackages }
        }

        coordinator = AppTimerCoordinator(context, repository, sessionStore).apply {
            elapsedRealtimeProvider = { nowElapsedMs }
            policyProvider = { currentPolicy }
            interactiveUnlockedChecker = { isInteractiveUnlocked }
            immunePackageChecker = { pkg -> pkg in immunePackages }
            appLabelProvider = { pkg -> "Label($pkg)" }
            freezeAcquireProvider = { pkg, _, _ -> frozenPackages.add(pkg); true }
            sessionFreezeAcquireProvider = { pkg, _, cooldownMins -> sessionFrozenPackages.add(pkg to cooldownMins); true }
            freezeReleaseProvider = { pkg -> frozenPackages.remove(pkg); true }
            activeTimerFrozenQuery = { frozenPackages.toList() }
            notifyWarningProvider = { pkg, _, mins, _ -> warningAlerts.add(pkg to mins) }
            notifyFrozenProvider = { pkg, _, mins, _ -> frozenAlerts.add(pkg to mins) }
            navigateHomeProvider = { navigatedHomeCount++ }
            inventorySyncProvider = {}
            gapSyncProvider = { _, _, _, _ -> emptySet() }
            usageAccessGrantedChecker = { true }
        }
    }

    @After
    fun tearDown() {
        AppTimerDateBoundaryHelper.nowEpochOverride = null
        AppTimerDateBoundaryHelper.zoneIdOverride = null
        AppTimerAlarmScheduler.scheduleMilestoneOverride = null
        AppTimerAlarmScheduler.cancelMilestoneOverride = null
        AppTimerAlarmScheduler.scheduleMidnightOverride = null
        AppTimerAlarmScheduler.cancelMidnightOverride = null
        AppTimerCoordinator.setInstance(null)
    }

    @Test
    fun milestoneChain_warnsAt5mAnd1m_thenFreezesAndNavigatesHomeAtQuota() {
        val yt = "com.google.android.youtube"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(yt to 10))
        )

        coordinator.onForegroundChangedSync(yt)
        assertEquals(AppTimerAlarmScheduler.MILESTONE_WARN_5M, scheduledMilestones.last().second)
        assertEquals(5 * 60_000L, scheduledMilestones.last().third)

        // Advance 5m -> fire 5m warning alarm
        nowEpochMs += 5 * 60_000L
        nowElapsedMs += 5 * 60_000L
        coordinator.onAlarmMilestoneFired(yt, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_WARN_5M)
        assertEquals(listOf(yt to 5), warningAlerts)
        assertEquals(AppTimerAlarmScheduler.MILESTONE_WARN_1M, scheduledMilestones.last().second)
        assertEquals(4 * 60_000L, scheduledMilestones.last().third)

        // Advance 4m -> fire 1m warning alarm
        nowEpochMs += 4 * 60_000L
        nowElapsedMs += 4 * 60_000L
        coordinator.onAlarmMilestoneFired(yt, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_WARN_1M)
        assertEquals(listOf(yt to 5, yt to 1), warningAlerts)
        assertEquals(AppTimerAlarmScheduler.MILESTONE_EXHAUSTED, scheduledMilestones.last().second)
        assertEquals(60_000L, scheduledMilestones.last().third)

        // Advance final 1m -> fire exhausted cutoff alarm
        nowEpochMs += 60_000L
        nowElapsedMs += 60_000L
        coordinator.onAlarmMilestoneFired(yt, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertTrue(frozenPackages.contains(yt))
        assertEquals(listOf(yt to 10), frozenAlerts)
        assertEquals(1, navigatedHomeCount)
        assertNull(sessionStore.getActiveSession())
    }

    @Test
    fun screenOffAndKeyguardLock_flushSessionAndPreventPhantomAccumulation() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(ig to 30))
        )

        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 120_000L
        nowElapsedMs += 120_000L
        coordinator.onScreenStateChangedSync(isInteractiveAndUnlocked = false)

        assertNull(sessionStore.getActiveSession())
        assertEquals(120_000L, dao.getUsageForPackageBlocking("2026-11-29", ig)?.usedMillis)
        assertTrue(milestoneCancelledCount >= 1)

        // Screen turns on briefly while still locked on keyguard -> must NOT reopen session
        isInteractiveUnlocked = false
        coordinator.onForegroundChangedSync(ig)
        assertNull(sessionStore.getActiveSession())
    }

    @Test
    fun midDayQuotaRaise_releasesFreezeImmediately_andLoweringFreezesImmediately() {
        val pkg = "com.zhiliaoapp.musically"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(pkg to 10))
        )
        dao.addUsedMillisAtomic("2026-11-29", pkg, 10 * 60_000L, nowEpochMs)
        frozenPackages.add(pkg)

        // Guardian / standalone user raises limit to 25m -> 15m left -> unfreezes immediately
        val raisedPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(pkg to 25))
        )
        currentPolicy = raisedPolicy
        coordinator.onPolicyUpdatedSync(raisedPolicy)
        assertFalse("Raising limit above consumed minutes must release freeze", frozenPackages.contains(pkg))

        // Guardian lowers limit back down to 5m (< 10m already consumed) -> freezes immediately
        val loweredPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(pkg to 5))
        )
        currentPolicy = loweredPolicy
        coordinator.onPolicyUpdatedSync(loweredPolicy)
        assertTrue("Lowering limit below consumed minutes must freeze immediately", frozenPackages.contains(pkg))
    }

    @Test
    fun midnightRollover_releasesFrozenAppsAndSplitsOpenSessionIntoYesterdayAndToday() {
        val pkg = "com.reddit.frontpage"
        val preMidnight = ZonedDateTime.of(2026, 11, 29, 23, 55, 0, 0, utc).toInstant().toEpochMilli()
        nowEpochMs = preMidnight
        nowElapsedMs = 50_000L

        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(pkg to 20))
        )
        frozenPackages.add("com.frozen.yesterday")

        coordinator.onForegroundChangedSync(pkg)
        assertNotNull(sessionStore.getActiveSession())

        // Roll forward 6 minutes into 2026-11-30 00:01 -> 5m belongs to Nov 29, 1m carried into Nov 30
        nowEpochMs += 6 * 60_000L
        nowElapsedMs += 6 * 60_000L
        scheduledMilestones.clear()
        coordinator.onMidnightResetFired()

        assertFalse("Yesterday's timer freeze must lift on midnight rollover", frozenPackages.contains("com.frozen.yesterday"))
        assertEquals(5 * 60_000L, dao.getUsageForPackageBlocking("2026-11-29", pkg)?.usedMillis)
        assertEquals(60_000L, dao.getUsageForPackageBlocking("2026-11-30", pkg)?.usedMillis)
        assertEquals("2026-11-30", sessionStore.getActiveSession()?.dayKey)
        assertTrue(scheduledMilestones.any { it.first == pkg && it.second == AppTimerAlarmScheduler.MILESTONE_WARN_5M })
    }

    @Test
    fun splitScreenOrPip_tracksVisibleLimitedPackage_andIgnoresImmunePackages() {
        val limited = "com.google.android.youtube"
        val nonLimited = "com.android.chrome"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf(limited to 20, "com.android.settings" to 10)
            )
        )

        // Immune package in foreground -> ignored completely
        coordinator.onForegroundChangedSync("com.android.settings")
        assertNull(sessionStore.getActiveSession())

        // Split-screen/PiP: non-limited browser focused, limited app visible in adjacent window -> tracks limited!
        coordinator.onForegroundChangedSync(nonLimited, visiblePackages = setOf(nonLimited, limited))
        assertEquals(limited, sessionStore.getActiveSession()?.packageName)
    }

    @Test
    fun sameAppWindowEvents_doNotRescheduleAlarmAndSubtractLiveDelta() {
        val yt = "com.google.android.youtube"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(yt to 10))
        )

        coordinator.onForegroundChangedSync(yt)
        assertEquals(1, scheduledMilestones.size)

        // Repeated window event for same app within same boot -> must NOT reschedule alarm
        nowEpochMs += 2 * 60_000L
        nowElapsedMs += 2 * 60_000L
        coordinator.onForegroundChangedSync(yt)
        assertEquals(1, scheduledMilestones.size)

        // Advance past remaining 8m -> liveDelta exhausts quota -> freezes immediately on foreground event
        nowEpochMs += 9 * 60_000L
        nowElapsedMs += 9 * 60_000L
        coordinator.onForegroundChangedSync(yt)
        assertTrue(frozenPackages.contains(yt))
        assertNull(sessionStore.getActiveSession())
    }

    @Test
    fun policyUpdate_closesUnlistedSession_startsVisibleLimitedApp_andResetsAlertFlags() {
        val yt = "com.google.android.youtube"
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(yt to 10))
        )
        coordinator.onForegroundChangedSync(yt, visiblePackages = setOf(yt, ig))
        assertEquals(yt, sessionStore.getActiveSession()?.packageName)

        // Remove yt from limits, add ig -> closes yt, starts ig immediately
        val switchedPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(ig to 15))
        )
        currentPolicy = switchedPolicy
        coordinator.onPolicyUpdatedSync(switchedPolicy)
        assertEquals(ig, sessionStore.getActiveSession()?.packageName)

        // Raise limit on yt after it was warned/frozen -> flags reset
        dao.upsertUsageBlocking(
            AppDailyUsageEntity("2026-11-29", yt, 10 * 60_000L, nowEpochMs, warned5m = true, warned1m = true, limitFrozenNotified = true)
        )
        val raisedPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(yt to 25, ig to 15))
        )
        currentPolicy = raisedPolicy
        coordinator.onPolicyUpdatedSync(raisedPolicy)
        val updatedYt = dao.getUsageForPackageBlocking("2026-11-29", yt)
        assertFalse(updatedYt?.warned5m == true)
        assertFalse(updatedYt?.warned1m == true)
        assertFalse(updatedYt?.limitFrozenNotified == true)
    }

    @Test
    fun splitScreenResumeAndFreeze_usesVisiblePackagesAndDeduplicatesMidnightAlarm() {
        val yt = "com.google.android.youtube"
        val browser = "com.android.chrome"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(isEnabled = true, dailyLimitsMinutes = mapOf(yt to 1))
        )
        coordinator.onForegroundChangedSync(browser, visiblePackages = setOf(browser, yt))
        val schedulesAfterFirst = midnightScheduleCount
        assertEquals(1, schedulesAfterFirst)

        // Screen off -> screen on -> resumes yt from lastObservedVisiblePackages without redundant midnight reschedule
        coordinator.onScreenStateChangedSync(false)
        coordinator.onScreenStateChangedSync(true)
        assertEquals(yt, sessionStore.getActiveSession()?.packageName)
        assertEquals(schedulesAfterFirst, midnightScheduleCount)

        // Exhaust quota -> navigates home because yt is in lastObservedVisiblePackages
        nowEpochMs += 60_000L
        nowElapsedMs += 60_000L
        coordinator.onAlarmMilestoneFired(yt, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)
        assertTrue(frozenPackages.contains(yt))
        assertEquals(1, navigatedHomeCount)
    }

    @Test
    fun observeUsageMapForToday_switchesReactivelyOnDayRollover() = runBlocking {
        val pkg = "com.google.android.youtube"
        dao.addUsedMillisAtomic("2026-11-29", pkg, 30_000L, nowEpochMs)
        dao.addUsedMillisAtomic("2026-11-30", pkg, 5_000L, nowEpochMs)
        sessionStore.setLastTrackedDayKeySync("2026-11-29")

        assertEquals(30_000L, repository.observeUsageMapForToday().first()[pkg]?.usedMillis)

        sessionStore.setLastTrackedDayKeySync("2026-11-30")
        assertEquals(5_000L, repository.observeUsageMapForToday().first()[pkg]?.usedMillis)
    }

    @Test
    fun testGroupSharedQuotaFreezesAllGroupAppsWhenCombinedUsageReachesLimit() {
        val ig = "com.instagram.android"
        val tiktok = "com.zhiliaoapp.musically"
        val group = AppTimerGroup(
            id = "social",
            name = "Social",
            packages = setOf(ig, tiktok),
            dailyLimitMinutes = 10,
            isEnabled = true
        )
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                appGroups = listOf(group),
                customBlockMessage = "Back to focus!"
            )
        )

        // Use Instagram for 6 minutes
        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 6 * 60_000L
        nowElapsedMs += 6 * 60_000L
        coordinator.onForegroundChangedSync("com.android.launcher3")
        assertEquals(6 * 60_000L, dao.getUsageForPackageBlocking("2026-11-29", ig)?.usedMillis)
        assertFalse(ig in frozenPackages)
        assertFalse(tiktok in frozenPackages)

        // Switch to TikTok for 4 minutes -> combined group usage = 10m -> freezes BOTH apps!
        coordinator.onForegroundChangedSync(tiktok)
        nowEpochMs += 4 * 60_000L
        nowElapsedMs += 4 * 60_000L
        coordinator.onAlarmMilestoneFired(tiktok, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertTrue(ig in frozenPackages)
        assertTrue(tiktok in frozenPackages)
        assertTrue(navigatedHomeCount >= 1)
    }

    @Test
    fun testContinuousSessionLimitAcquiresSessionCooldownLease() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                maxSessionMinutes = mapOf(ig to 5),
                sessionCooldownMinutes = 10
            )
        )

        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 5 * 60_000L
        nowElapsedMs += 5 * 60_000L
        coordinator.onAlarmMilestoneFired(ig, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertEquals(listOf(ig to 10), sessionFrozenPackages)
        assertEquals(1, navigatedHomeCount)
        assertEquals(5 * 60_000L, dao.getUsageForPackageBlocking("2026-11-29", ig)?.longestSessionMs)
    }

    @Test
    fun testForegroundSwitchIncrementsLaunchCount() {
        val ig = "com.instagram.android"
        coordinator.onForegroundChangedSync(ig)
        assertEquals(1, dao.getUsageForPackageBlocking("2026-11-29", ig)?.launchCount)

        // Repeated same-app foreground event should not double-count launch
        coordinator.onForegroundChangedSync(ig)
        assertEquals(1, dao.getUsageForPackageBlocking("2026-11-29", ig)?.launchCount)

        // Switching away and back increments launch count
        coordinator.onForegroundChangedSync("com.google.android.youtube")
        coordinator.onForegroundChangedSync(ig)
        assertEquals(2, dao.getUsageForPackageBlocking("2026-11-29", ig)?.launchCount)
    }

    @Test
    fun testPolicyUpdateDoesNotFreezeUnexhaustedOverlappingGroup() {
        val pkg1 = "com.instagram.android"
        val pkg2 = "com.zhiliaoapp.musically"
        val pkg3 = "com.reddit.frontpage"
        dao.upsertUsageBlocking(
            AppDailyUsageEntity(
                dateKey = "2026-11-29",
                packageName = pkg1,
                usedMillis = 10 * 60_000L,
                lastUpdatedEpochMs = nowEpochMs
            )
        )
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                appGroups = listOf(
                    AppTimerGroup(id = "g1", name = "Short", packages = setOf(pkg1, pkg2), dailyLimitMinutes = 10),
                    AppTimerGroup(id = "g2", name = "Long", packages = setOf(pkg1, pkg3), dailyLimitMinutes = 60)
                )
            )
        )

        coordinator.onPolicyUpdatedSync(currentPolicy)

        assertTrue(pkg1 in frozenPackages)
        assertTrue(pkg2 in frozenPackages)
        assertFalse(pkg3 in frozenPackages)
    }

    @Test
    fun testLiveDeltaFlushedBeforeQuotaFreezePreventsImmediateUnfreeze() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf(ig to 5)
            )
        )

        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 5 * 60_000L
        nowElapsedMs += 5 * 60_000L
        // Trigger foreground evaluation directly while active session still holds liveDelta in memory
        coordinator.onForegroundChangedSync(ig)

        assertTrue(ig in frozenPackages)
        assertEquals(5 * 60_000L, dao.getUsageForPackageBlocking("2026-11-29", ig)?.usedMillis)

        // Subsequent policy sync must keep the app frozen
        coordinator.onPolicyUpdatedSync(currentPolicy)
        assertTrue(ig in frozenPackages)
    }

    @Test
    fun testContinuousSessionLimitTriggersWhenMaxSessionExceedsCooldown() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                maxSessionMinutes = mapOf(ig to 15),
                sessionCooldownMinutes = 10
            )
        )

        coordinator.onForegroundChangedSync(ig)
        // User stays continuously in the foreground for 15 minutes (>= 10m cooldown)
        nowEpochMs += 15 * 60_000L
        nowElapsedMs += 15 * 60_000L
        coordinator.onAlarmMilestoneFired(ig, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertTrue(
            "Continuous session limit >= cooldown must freeze on MILESTONE_EXHAUSTED",
            sessionFrozenPackages.any { it.first == ig }
        )
    }

    @Test
    fun testEarlyAlarmJitterReschedulesNextMilestoneInsteadOfDropping() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf(ig to 10),
                warnAt5Minutes = false,
                warnAt1Minute = false
            )
        )

        coordinator.onForegroundChangedSync(ig)
        val initialSchedules = scheduledMilestones.size
        // Alarm fires 2s early due to AlarmManager jitter
        nowEpochMs += 10 * 60_000L - 2_000L
        nowElapsedMs += 10 * 60_000L - 2_000L
        coordinator.onAlarmMilestoneFired(ig, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertFalse("Should not freeze yet at 2s remaining", ig in frozenPackages)
        assertTrue(
            "Early jitter alarm must reschedule remaining delay instead of skipping",
            scheduledMilestones.size > initialSchedules
        )
    }

    @Test
    fun testOverlappingGroupsGraceWindowFreezesTightestRemainingGroup() {
        val shared = "com.instagram.android"
        val otherA = "com.zhiliaoapp.musically"
        val otherB = "com.reddit.frontpage"
        // Group A: 20m limit, 0m used (20m remaining)
        // Group B: 30m limit, 29m59.5s used on otherB (500ms remaining — within 1s grace window)
        dao.upsertUsageBlocking(
            AppDailyUsageEntity(
                dateKey = "2026-11-29",
                packageName = otherB,
                usedMillis = 30 * 60_000L - 500L,
                lastUpdatedEpochMs = nowEpochMs
            )
        )
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                appGroups = listOf(
                    AppTimerGroup(id = "gA", name = "SmallLimit", packages = setOf(shared, otherA), dailyLimitMinutes = 20),
                    AppTimerGroup(id = "gB", name = "AlmostDone", packages = setOf(shared, otherB), dailyLimitMinutes = 30)
                )
            )
        )

        coordinator.onForegroundChangedSync(shared)
        coordinator.onAlarmMilestoneFired(shared, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertTrue(shared in frozenPackages)
        assertTrue("Tightest-remaining group B member must be frozen", otherB in frozenPackages)
        assertFalse("Unexhausted smaller-limit group A member must NOT be frozen", otherA in frozenPackages)
    }

    @Test
    fun testAwayGapShorterThanCooldownDoesNotCountAsActiveSessionTime() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                maxSessionMinutes = mapOf(ig to 5),
                sessionCooldownMinutes = 10
            )
        )

        coordinator.onForegroundChangedSync(ig)
        // Use 2 minutes
        nowEpochMs += 2 * 60_000L
        nowElapsedMs += 2 * 60_000L
        coordinator.onForegroundChangedSync("com.android.launcher3")
        // Leave for 6 minutes (< 10m cooldown)
        nowEpochMs += 6 * 60_000L
        nowElapsedMs += 6 * 60_000L
        coordinator.onForegroundChangedSync(ig)

        assertTrue("App must NOT be frozen after 2m active + 6m away", sessionFrozenPackages.isEmpty())
        val lastDelay = scheduledMilestones.last().third
        assertEquals("Remaining session must be 3 minutes", 3 * 60_000L, lastDelay)

        // Use 3 more minutes -> total 5m active -> freeze
        nowEpochMs += 3 * 60_000L
        nowElapsedMs += 3 * 60_000L
        coordinator.onAlarmMilestoneFired(ig, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)
        assertTrue("App must freeze after 5m total active use", sessionFrozenPackages.any { it.first == ig })
    }

    @Test
    fun testBriefScreenOffDoesNotResetContinuousSession() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                maxSessionMinutes = mapOf(ig to 5),
                sessionCooldownMinutes = 10
            )
        )

        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 4 * 60_000L
        nowElapsedMs += 4 * 60_000L
        isInteractiveUnlocked = false
        coordinator.onScreenStateChangedSync(false)

        nowEpochMs += 5_000L
        nowElapsedMs += 5_000L
        isInteractiveUnlocked = true
        coordinator.onScreenStateChangedSync(true)
        assertTrue("Should not freeze yet at 4m active", sessionFrozenPackages.isEmpty())

        nowEpochMs += 60_000L
        nowElapsedMs += 60_000L
        coordinator.onAlarmMilestoneFired(ig, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)
        assertTrue("Brief screen-off must not reset continuous session", sessionFrozenPackages.any { it.first == ig })
    }

    @Test
    fun testAwayGapAtLeastCooldownResetsContinuousSession() {
        val ig = "com.instagram.android"
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                maxSessionMinutes = mapOf(ig to 5),
                sessionCooldownMinutes = 10
            )
        )

        coordinator.onForegroundChangedSync(ig)
        nowEpochMs += 4 * 60_000L
        nowElapsedMs += 4 * 60_000L
        coordinator.onForegroundChangedSync("com.android.launcher3")

        nowEpochMs += 10 * 60_000L
        nowElapsedMs += 10 * 60_000L
        coordinator.onForegroundChangedSync(ig)

        assertTrue(sessionFrozenPackages.isEmpty())
        val lastDelay = scheduledMilestones.last().third
        assertEquals("Full 5m session must be available after >= 10m away", 5 * 60_000L, lastDelay)
    }

    @Test
    fun testOverlappingGroupsBothFreezeWhenExhaustedSimultaneously() {
        val shared = "com.instagram.android"
        val otherA = "com.zhiliaoapp.musically"
        val otherB = "com.reddit.frontpage"
        dao.upsertUsageBlocking(
            AppDailyUsageEntity(
                dateKey = "2026-11-29",
                packageName = otherA,
                usedMillis = 15 * 60_000L,
                lastUpdatedEpochMs = nowEpochMs
            )
        )
        dao.upsertUsageBlocking(
            AppDailyUsageEntity(
                dateKey = "2026-11-29",
                packageName = otherB,
                usedMillis = 15 * 60_000L,
                lastUpdatedEpochMs = nowEpochMs
            )
        )
        currentPolicy = currentPolicy.copy(
            appTimerConfig = AppTimerConfig(
                isEnabled = true,
                appGroups = listOf(
                    AppTimerGroup(id = "gA", name = "GroupA", packages = setOf(shared, otherA), dailyLimitMinutes = 20),
                    AppTimerGroup(id = "gB", name = "GroupB", packages = setOf(shared, otherB), dailyLimitMinutes = 20)
                )
            )
        )

        coordinator.onForegroundChangedSync(shared)
        nowEpochMs += 5 * 60_000L
        nowElapsedMs += 5 * 60_000L
        coordinator.onAlarmMilestoneFired(shared, "2026-11-29", AppTimerAlarmScheduler.MILESTONE_EXHAUSTED)

        assertTrue(shared in frozenPackages)
        assertTrue("Group A member must be frozen", otherA in frozenPackages)
        assertTrue("Group B member must also be frozen when both exhaust together", otherB in frozenPackages)
    }

    private class FakeAppDailyUsageDao : AppDailyUsageDao {
        private val rows = linkedMapOf<Pair<String, String>, AppDailyUsageEntity>()
        private val flow = MutableStateFlow<List<AppDailyUsageEntity>>(emptyList())

        override fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>> =
            flow.map { list -> list.filter { it.dateKey == dateKey } }

        override fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity> =
            rows.values.filter { it.dateKey == dateKey }

        override suspend fun getUsageInRange(startDateKey: String, endDateKey: String): List<AppDailyUsageEntity> =
            rows.values.filter { it.dateKey in startDateKey..endDateKey }.sortedBy { it.dateKey }

        override fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity? =
            rows[dateKey to packageName]

        override fun upsertUsageBlocking(entity: AppDailyUsageEntity) {
            rows[entity.dateKey to entity.packageName] = entity
            flow.value = rows.values.toList()
        }

        override fun deleteOlderThanBlocking(cutoffDateKey: String): Int {
            val before = rows.size
            rows.keys.removeIf { (dateKey, _) -> dateKey < cutoffDateKey }
            flow.value = rows.values.toList()
            return before - rows.size
        }

        override fun clearAllBlocking() {
            rows.clear()
            flow.value = emptyList()
        }
    }
}
