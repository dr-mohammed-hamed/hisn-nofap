package com.drmohammed.antiporn.analytics

import android.os.SystemClock
import com.drmohammed.antiporn.analytics.ui.AppGroupsViewModel
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageDao
import com.drmohammed.antiporn.apptimer.data.AppDailyUsageEntity
import com.drmohammed.antiporn.core.model.AppTimerGroup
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppGroupsViewModelTest {

    private lateinit var testScope: CoroutineScope
    private lateinit var policyRepo: PolicyRepository
    private lateinit var viewModel: AppGroupsViewModel

    @Before
    fun setUp() {
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { 10_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_790_000_000_000L }
        TrustedTimeProvider.setAnchorForTesting(1_790_000_000_000L, 10_000L)

        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = FakeTestApplicationContext()
        val policyDao = FakeTestDevicePolicyDao()
        val partnerDao = FakeTestPartnerDao()
        AccountabilityRepository.setInstance(AccountabilityRepository(app, partnerDao, policyDao))
        policyRepo = PolicyRepository(context = app, policyDao = policyDao, partnerDao = partnerDao).apply {
            isDeviceOwnerProvider = { true }
        }
        runBlocking {
            withTimeout(5_000L) {
                while (!policyRepo.isInitialPolicyLoaded) delay(5L)
            }
        }
        viewModel = AppGroupsViewModel(
            application = app,
            policyRepository = policyRepo,
            appDailyUsageDao = InMemoryUsageDao()
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
            coroutineScopeOverride = testScope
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
    fun `adding, toggling, and deleting a group updates DevicePolicyBundle appTimerConfig`() = runBlocking {
        val group = AppTimerGroup(
            id = "social",
            name = "Social Media",
            packages = setOf("com.instagram.android", "com.zhiliaoapp.musically"),
            dailyLimitMinutes = 60,
            isEnabled = true
        )

        viewModel.upsertGroup(group)
        withTimeout(5_000L) {
            viewModel.uiState.first { it.groups.size == 1 && !it.isSaving }
        }
        assertEquals(1, policyRepo.getCurrentPolicy().appTimerConfig.appGroups.size)
        assertEquals("Social Media", viewModel.uiState.value.groups.first().group.name)

        viewModel.toggleGroupEnabled("social", false)
        withTimeout(5_000L) {
            viewModel.uiState.first { it.groups.firstOrNull()?.group?.isEnabled == false && !it.isSaving }
        }
        assertFalse(policyRepo.getCurrentPolicy().appTimerConfig.appGroups.first().isEnabled)

        viewModel.saveCustomBlockMessage("Protect your time")
        withTimeout(5_000L) {
            viewModel.uiState.first { it.customBlockMessage == "Protect your time" && !it.isSaving }
        }
        assertEquals("Protect your time", policyRepo.getCurrentPolicy().appTimerConfig.customBlockMessage)

        viewModel.deleteGroup("social")
        withTimeout(5_000L) {
            viewModel.uiState.first { it.groups.isEmpty() && !it.isSaving }
        }
        assertTrue(policyRepo.getCurrentPolicy().appTimerConfig.appGroups.isEmpty())
    }

    @Test
    fun `testSetSessionCooldownMinutesPersistsToPolicy`() = runBlocking {
        viewModel.setSessionCooldownMinutes(15)
        withTimeout(5_000L) {
            viewModel.uiState.first { it.sessionCooldownMinutes == 15 && !it.isSaving }
        }
        assertEquals(15, policyRepo.getCurrentPolicy().appTimerConfig.sessionCooldownMinutes)
    }

    private class InMemoryUsageDao : AppDailyUsageDao {
        private val rows = linkedMapOf<Pair<String, String>, AppDailyUsageEntity>()
        private val flow = MutableStateFlow<List<AppDailyUsageEntity>>(emptyList())
        override fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>> =
            flow.map { it.filter { row -> row.dateKey == dateKey } }
        override fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity> =
            rows.values.filter { it.dateKey == dateKey }
        override suspend fun getUsageInRange(startDateKey: String, endDateKey: String): List<AppDailyUsageEntity> =
            rows.values.filter { it.dateKey in startDateKey..endDateKey }
        override fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity? =
            rows[dateKey to packageName]
        override fun upsertUsageBlocking(entity: AppDailyUsageEntity) {
            rows[entity.dateKey to entity.packageName] = entity
            flow.value = rows.values.toList()
        }
        override fun deleteOlderThanBlocking(cutoffDateKey: String): Int = 0
        override fun clearAllBlocking() { rows.clear() }
    }
}
