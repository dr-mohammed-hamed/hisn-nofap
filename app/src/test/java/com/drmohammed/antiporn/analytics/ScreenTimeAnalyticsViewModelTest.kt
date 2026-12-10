package com.drmohammed.antiporn.analytics

import android.os.SystemClock
import com.drmohammed.antiporn.analytics.data.UsageAnalyticsRepository
import com.drmohammed.antiporn.analytics.model.AppUsageItem
import com.drmohammed.antiporn.analytics.model.DailyTotalPoint
import com.drmohammed.antiporn.analytics.model.ScreenTimeDashboardData
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsViewModel
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageEntity
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import com.drmohammed.antiporn.testing.FakeTestDevicePolicyDao
import com.drmohammed.antiporn.testing.FakeTestPartnerDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScreenTimeAnalyticsViewModelTest {

    private lateinit var testScope: CoroutineScope
    private lateinit var policyRepo: PolicyRepository
    private lateinit var viewModel: ScreenTimeAnalyticsViewModel
    private val requestedDateKeys = mutableListOf<String?>()

    @Before
    fun setUp() {
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { 10_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_790_000_000_000L }
        TrustedTimeProvider.setAnchorForTesting(1_790_000_000_000L, 10_000L)

        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        requestedDateKeys.clear()
        val app = FakeTestApplicationContext()
        val policyDao = FakeTestDevicePolicyDao()
        val partnerDao = FakeTestPartnerDao()
        AccountabilityRepository.setInstance(AccountabilityRepository(app, partnerDao, policyDao))
        policyRepo = PolicyRepository(app, policyDao, partnerDao)
        runBlocking {
            withTimeout(5_000L) {
                while (!policyRepo.isInitialPolicyLoaded) delay(5L)
            }
        }
        val usageRepo = UsageAnalyticsRepository(
            context = app,
            appDailyUsageDao = StubUsageDao(),
            deviceDailyMetricsDao = StubMetricsDao(),
            policyRepository = policyRepo
        )
        viewModel = ScreenTimeAnalyticsViewModel(
            application = app,
            usageAnalyticsRepository = usageRepo,
            policyRepository = policyRepo
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = testScope
            dashboardLoaderOverride = { dateKey ->
                requestedDateKeys.add(dateKey)
                val targetKey = dateKey ?: "2026-12-10"
                ScreenTimeDashboardData(
                    todayTotalMillis = 7_200_000L,
                    yesterdayTotalMillis = 9_000_000L,
                    deltaPercentVsYesterday = -20,
                    todayUnlockCount = 24,
                    weeklyPoints = listOf(
                        DailyTotalPoint("2026-12-09", "Wed", 9_000_000L, 30),
                        DailyTotalPoint("2026-12-10", "Thu", 7_200_000L, 24)
                    ),
                    weeklyAverageMillis = 8_100_000L,
                    topApps = listOf(
                        AppUsageItem("com.instagram.android", "Instagram", 3_600_000L, 12, 30, false, true)
                    ),
                    hasUsageStatsPermission = true,
                    selectedDateKey = targetKey
                )
            }
        }
    }

    @After
    fun tearDown() {
        testScope.cancel()
        PolicyRepository.setInstance(null)
        AccountabilityRepository.setInstance(null)
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
        TrustedTimeProvider.wallTimeProvider = { System.currentTimeMillis() }
    }

    @Test
    fun `refresh populates UiState, selectDay switches day, and saveExcludedPackages updates policy`() = runBlocking {
        viewModel.refresh()
        withTimeout(5_000L) {
            viewModel.uiState.first { !it.isLoading && it.dashboard != null }
        }
        assertEquals("2026-12-10", viewModel.uiState.value.selectedDateKey)
        assertEquals(1, viewModel.uiState.value.selectedDayIndex)
        assertFalse(viewModel.uiState.value.isLoading)

        viewModel.selectDay(0)
        withTimeout(5_000L) {
            viewModel.uiState.first { !it.isLoading && it.selectedDateKey == "2026-12-09" }
        }
        assertEquals(0, viewModel.uiState.value.selectedDayIndex)
        assertTrue(requestedDateKeys.contains("2026-12-09"))

        viewModel.saveExcludedPackages(setOf("com.whatsapp"))
        withTimeout(5_000L) {
            viewModel.uiState.first { "com.whatsapp" in it.excludedPackages }
        }
        assertEquals(setOf("com.whatsapp"), policyRepo.getCurrentPolicy().appTimerConfig.excludedAnalyticsPackages)
    }

    private class StubUsageDao : AppDailyUsageDao {
        override fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>> = flowOf(emptyList())
        override fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity> = emptyList()
        override suspend fun getUsageInRange(startDateKey: String, endDateKey: String): List<AppDailyUsageEntity> = emptyList()
        override fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity? = null
        override fun upsertUsageBlocking(entity: AppDailyUsageEntity) {}
        override fun deleteOlderThanBlocking(cutoffDateKey: String): Int = 0
        override fun clearAllBlocking() {}
    }

    private class StubMetricsDao : com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsDao {
        override fun observeForDate(dateKey: String) = MutableStateFlow(null)
        override fun getForDateBlocking(dateKey: String) = null
        override suspend fun getInRange(startDateKey: String, endDateKey: String) = emptyList<com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsEntity>()
        override fun upsertBlocking(entity: com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsEntity) {}
        override fun incrementUnlockBlocking(dateKey: String, updatedEpochMs: Long) =
            com.drmohammed.antiporn.analytics.data.DeviceDailyMetricsEntity(dateKey, 1, 0L, updatedEpochMs)
    }
}
