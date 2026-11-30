package com.drmohammed.antiporn.apptimer

import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageEntity
import com.drmohammed.antiporn.apptimer.data.AppTimerActiveSessionStore
import com.drmohammed.antiporn.apptimer.data.AppTimerRepository
import com.drmohammed.antiporn.apptimer.engine.AppTimerAlarmScheduler
import com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator
import com.drmohammed.antiporn.apptimer.time.AppTimerDateBoundaryHelper
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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
    private val immunePackages = mutableSetOf("com.drmohammed.antiporn", "com.android.settings", "com.android.launcher3")

    private val scheduledMilestones = mutableListOf<Triple<String, String, Long>>() // pkg, milestone, delayMs
    private var milestoneCancelledCount = 0
    private var lastMidnightAlarmEpoch: Long? = null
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
        scheduledMilestones.clear()
        milestoneCancelledCount = 0
        lastMidnightAlarmEpoch = null
        warningAlerts.clear()
        frozenAlerts.clear()
        navigatedHomeCount = 0

        AppTimerDateBoundaryHelper.nowEpochOverride = { nowEpochMs }
        AppTimerDateBoundaryHelper.zoneIdOverride = { utc }
        AppTimerAlarmScheduler.scheduleMilestoneOverride = { pkg, _, milestone, delay ->
            scheduledMilestones.add(Triple(pkg, milestone, delay))
        }
        AppTimerAlarmScheduler.cancelMilestoneOverride = { milestoneCancelledCount++ }
        AppTimerAlarmScheduler.scheduleMidnightOverride = { epoch -> lastMidnightAlarmEpoch = epoch }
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
            freezeReleaseProvider = { pkg -> frozenPackages.remove(pkg); true }
            activeTimerFrozenQuery = { frozenPackages.toList() }
            notifyWarningProvider = { pkg, _, mins, _ -> warningAlerts.add(pkg to mins) }
            notifyFrozenProvider = { pkg, _, mins, _ -> frozenAlerts.add(pkg to mins) }
            navigateHomeProvider = { navigatedHomeCount++ }
            inventorySyncProvider = {}
            gapSyncProvider = { _, _, _ -> emptySet() }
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

        // Roll forward 6 minutes into 2026-11-30 00:01 -> 5m belongs to Nov 29, 0m carried into Nov 30
        nowEpochMs += 6 * 60_000L
        nowElapsedMs += 6 * 60_000L
        coordinator.onMidnightResetFired()

        assertFalse("Yesterday's timer freeze must lift on midnight rollover", frozenPackages.contains("com.frozen.yesterday"))
        assertEquals(5 * 60_000L, dao.getUsageForPackageBlocking("2026-11-29", pkg)?.usedMillis)
        assertEquals("2026-11-30", sessionStore.getActiveSession()?.dayKey)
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

    private class FakeAppDailyUsageDao : AppDailyUsageDao {
        private val rows = linkedMapOf<Pair<String, String>, AppDailyUsageEntity>()
        private val flow = MutableStateFlow<List<AppDailyUsageEntity>>(emptyList())

        override fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>> =
            flow.map { list -> list.filter { it.dateKey == dateKey } }

        override fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity> =
            rows.values.filter { it.dateKey == dateKey }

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
