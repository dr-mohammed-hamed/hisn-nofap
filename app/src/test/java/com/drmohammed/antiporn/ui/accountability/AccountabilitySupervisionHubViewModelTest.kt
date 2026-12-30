package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AccountabilitySupervisionHubViewModelTest {

    private lateinit var fakeApp: FakeApplication
    private var fakeElapsed = 10_000L
    private var fakeWall = 1_700_000_000_000L

    @Before
    fun setUp() {
        fakeElapsed = 10_000L
        fakeWall = 1_700_000_000_000L
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsed }
        TrustedTimeProvider.wallTimeProvider = { fakeWall }
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.setAnchorForTesting(fakeWall, fakeElapsed, isStrictlyTrusted = true)
        CloudSyncManager.resetForTesting()
        fakeApp = FakeApplication()
        CloudSyncManager.init(fakeApp)
        CloudSyncManager.setCloudSyncEnabled(fakeApp, true)
    }

    @After
    fun tearDown() {
        CloudSyncManager.resetForTesting()
        TrustedTimeProvider.resetForTesting()
    }

    @Test
    fun wardPolicySummary_mapsBreakoutPending_online_offlineDays_andNullUnavailable() {
        assertEquals(WardConnectionStatus.UNAVAILABLE, WardPolicySummary.fromPolicy(null, fakeWall).status)

        val defaultPolicy = DevicePolicyBundle.defaultPolicy().copy(
            breakoutStatus = null,
            lastHeartbeat = 0L
        )
        assertEquals(WardConnectionStatus.ACTIVE_DEFAULT, WardPolicySummary.fromPolicy(defaultPolicy, fakeWall).status)

        val breakoutPolicy = defaultPolicy.copy(
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            lastHeartbeat = fakeWall - 2_000L
        )
        assertEquals(WardConnectionStatus.BREAKOUT_PENDING, WardPolicySummary.fromPolicy(breakoutPolicy, fakeWall).status)

        val onlinePolicy = defaultPolicy.copy(lastHeartbeat = fakeWall - 60_000L)
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, WardPolicySummary.fromPolicy(onlinePolicy, fakeWall).status)

        val offlinePolicy = defaultPolicy.copy(lastHeartbeat = fakeWall - (3L * 24L * 3600L * 1000L + 5000L))
        val offlineSummary = WardPolicySummary.fromPolicy(offlinePolicy, fakeWall)
        assertEquals(WardConnectionStatus.OFFLINE_DAYS, offlineSummary.status)
        assertEquals(3, offlineSummary.offlineDays)

        // Exact boundary checks: future heartbeat clamps to ONLINE_RECENTLY; ONE_DAY_MS - 1 vs ONE_DAY_MS
        val oneDayMs = 24L * 3600L * 1000L
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, WardPolicySummary.fromPolicy(defaultPolicy.copy(lastHeartbeat = fakeWall + 60_000L), fakeWall).status)
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, WardPolicySummary.fromPolicy(defaultPolicy.copy(lastHeartbeat = fakeWall - (oneDayMs - 1L)), fakeWall).status)
        val exactOneDay = WardPolicySummary.fromPolicy(defaultPolicy.copy(lastHeartbeat = fakeWall - oneDayMs), fakeWall)
        assertEquals(WardConnectionStatus.OFFLINE_DAYS, exactOneDay.status)
        assertEquals(1, exactOneDay.offlineDays)
    }

    @Test
    fun refreshWardPolicies_fetchesInParallel_andCachesWithoutRedundantFetchWhenForceFalse() = runBlocking {
        val ward1 = ward("ward-1", "Ward One")
        val ward2 = ward("ward-2", "Ward Two")
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val bothEntered = CompletableDeferred<Unit>()
        val enteredCount = AtomicInteger(0)
        val allowFinish = CompletableDeferred<Unit>()
        val repo = FakeAccountabilityRepository(
            context = fakeApp,
            wardsList = listOf(ward1, ward2),
            onFetchWardPolicy = { id ->
                counts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                if (enteredCount.incrementAndGet() == 2) bothEntered.complete(Unit)
                allowFinish.await()
                DevicePolicyBundle.defaultPolicy().copy(lastHeartbeat = fakeWall - 30_000L)
            }
        )
        val vm = createViewModel(repo).apply {
            ioDispatcher = Dispatchers.Default
        }

        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        withTimeout(5_000L) {
            bothEntered.await()
            allowFinish.complete(Unit)
            vm.awaitWardPolicies()
        }
        assertEquals(1, counts["ward-1"]?.get())
        assertEquals(1, counts["ward-2"]?.get())
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, vm.uiState.value.wardPolicySummaries["ward-1"]?.status)
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, vm.uiState.value.wardPolicySummaries["ward-2"]?.status)

        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        withTimeout(5_000L) { vm.awaitWardPolicies() }
        assertEquals(1, counts["ward-1"]?.get())
        assertEquals(1, counts["ward-2"]?.get())

        // Advance past POLICY_CACHE_TTL_MS (60s) -> stale cache refetches on force = false
        fakeWall += 65_000L
        TrustedTimeProvider.setAnchorForTesting(fakeWall, fakeElapsed, isStrictlyTrusted = true)
        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        withTimeout(5_000L) { vm.awaitWardPolicies() }
        assertEquals(2, counts["ward-1"]?.get())
        assertEquals(2, counts["ward-2"]?.get())

        vm.refreshWardPolicies(listOf(ward1, ward2), force = true)
        withTimeout(5_000L) { vm.awaitWardPolicies() }
        assertEquals(3, counts["ward-1"]?.get())
        assertEquals(3, counts["ward-2"]?.get())
    }

    @Test
    fun invalidateWardPolicy_evictsSingleWardSummaryForImmediateRefresh() = runBlocking {
        val ward1 = ward("ward-1", "Ward One")
        val ward2 = ward("ward-2", "Ward Two")
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val repo = FakeAccountabilityRepository(
            context = fakeApp,
            wardsList = listOf(ward1, ward2),
            onFetchWardPolicy = { id ->
                counts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                DevicePolicyBundle.defaultPolicy().copy(lastHeartbeat = fakeWall - 10_000L)
            }
        )
        val vm = createViewModel(repo)
        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        assertEquals(1, counts["ward-1"]?.get())
        assertEquals(1, counts["ward-2"]?.get())

        vm.invalidateWardPolicy("ward-1")
        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        assertEquals(2, counts["ward-1"]?.get())
        assertEquals(1, counts["ward-2"]?.get())
    }

    @Test
    fun refreshWardPolicies_skipsFetchWhenCloudSyncDisabled_andRetriesUnavailable() = runBlocking {
        val ward1 = ward("ward-1", "Ward One")
        val fetchCount = AtomicInteger(0)
        var returnNull = true
        val repo = FakeAccountabilityRepository(
            context = fakeApp,
            wardsList = listOf(ward1),
            onFetchWardPolicy = {
                fetchCount.incrementAndGet()
                if (returnNull) null else DevicePolicyBundle.defaultPolicy().copy(lastHeartbeat = fakeWall - 10_000L)
            }
        )
        val vm = createViewModel(repo)

        CloudSyncManager.setCloudSyncEnabled(fakeApp, false)
        vm.refreshWardPolicies(listOf(ward1), force = true)
        assertEquals(0, fetchCount.get())

        CloudSyncManager.setCloudSyncEnabled(fakeApp, true)
        vm.refreshWardPolicies(listOf(ward1), force = false)
        assertEquals(1, fetchCount.get())
        assertEquals(WardConnectionStatus.UNAVAILABLE, vm.uiState.value.wardPolicySummaries["ward-1"]?.status)

        returnNull = false
        vm.refreshWardPolicies(listOf(ward1), force = false)
        assertEquals(2, fetchCount.get())
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, vm.uiState.value.wardPolicySummaries["ward-1"]?.status)
    }

    @Test
    fun refreshWardPolicies_prunesRemovedWardsFromState() = runBlocking {
        val ward1 = ward("ward-1", "Ward One")
        val ward2 = ward("ward-2", "Ward Two")
        val repo = FakeAccountabilityRepository(
            context = fakeApp,
            wardsList = listOf(ward1, ward2),
            onFetchWardPolicy = {
                DevicePolicyBundle.defaultPolicy().copy(lastHeartbeat = fakeWall - 10_000L)
            }
        )
        val vm = createViewModel(repo)

        vm.refreshWardPolicies(listOf(ward1, ward2), force = false)
        assertEquals(2, vm.uiState.value.wardPolicySummaries.size)

        vm.refreshWardPolicies(listOf(ward1), force = false)
        assertEquals(1, vm.uiState.value.wardPolicySummaries.size)
        assertTrue(vm.uiState.value.wardPolicySummaries.containsKey("ward-1"))
        assertNull(vm.uiState.value.wardPolicySummaries["ward-2"])
    }

    @Test
    fun onPullToRefresh_togglesIsRefreshing_andForcesPolicyReload() = runBlocking {
        val ward1 = ward("ward-1", "Ward One")
        val fetchCount = AtomicInteger(0)
        val repo = FakeAccountabilityRepository(
            context = fakeApp,
            wardsList = listOf(ward1),
            onFetchWardPolicy = {
                fetchCount.incrementAndGet()
                DevicePolicyBundle.defaultPolicy().copy(lastHeartbeat = fakeWall - 15_000L)
            }
        )
        val vm = createViewModel(repo)

        vm.refreshWardPolicies(listOf(ward1), force = false)
        assertEquals(1, fetchCount.get())

        vm.onPullToRefresh()
        assertFalse(vm.uiState.value.isRefreshing)
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun wardCardUiModel_preservesPlusBadgeAndPendingCountMapping() {
        val defaultState = AccountabilityUiState()
        assertTrue(defaultState.wardPolicySummaries.isEmpty())
        assertTrue(defaultState.pendingCountsByWard.isEmpty())
        assertFalse(defaultState.isRefreshing)

        val ward1 = ward("ward-1", "Ward One")
        val state = defaultState.copy(
            wards = listOf(ward1),
            wardPlusBadgeVisibility = mapOf("ward-1" to true),
            wardPolicySummaries = mapOf("ward-1" to WardPolicySummary(status = WardConnectionStatus.ONLINE_RECENTLY)),
            pendingCountsByWard = mapOf("ward-1" to 4)
        )
        val model = WardCardUiModel(
            partner = ward1,
            isPlusBadgeVisible = state.wardPlusBadgeVisibility[ward1.id] == true,
            policySummary = state.wardPolicySummaries[ward1.id] ?: WardPolicySummary(),
            pendingRequestsCount = state.pendingCountsByWard[ward1.id] ?: 0
        )
        assertTrue(model.isPlusBadgeVisible)
        assertEquals(WardConnectionStatus.ONLINE_RECENTLY, model.policySummary.status)
        assertEquals(4, model.pendingRequestsCount)
    }

    private fun ward(id: String, name: String): PartnerEntity = PartnerEntity(
        id = id,
        pairingCode = "ABC123",
        displayName = name,
        role = PartnerEntity.ROLE_WARD,
        status = PartnerEntity.STATUS_ACTIVE,
        createdAt = fakeWall,
        lastSyncAt = fakeWall
    )

    private fun createViewModel(repo: FakeAccountabilityRepository): AccountabilityViewModel {
        return object : AccountabilityViewModel(
            application = fakeApp,
            accountabilityRepo = repo,
            approvalRepo = null,
            googleAuthManager = null,
            policyRepository = null,
            guardianSupervisionCoordinator = null
        ) {
            override fun shouldAutoObserveOnInit(): Boolean = false
        }.apply {
            this.ioDispatcher = Dispatchers.Unconfined
            this.mainDispatcher = Dispatchers.Unconfined
        }
    }

    private class FakeAccountabilityRepository(
        context: Context,
        private val wardsList: List<PartnerEntity> = emptyList(),
        private val onFetchWardPolicy: suspend (String) -> DevicePolicyBundle? = { null }
    ) : AccountabilityRepository(
        context = context,
        partnerDao = dummyPartnerDao(),
        policyDao = dummyPolicyDao()
    ) {
        override suspend fun getWards(): List<PartnerEntity> = wardsList
        override suspend fun getGuardians(): List<PartnerEntity> = emptyList()
        override fun getMyDisplayName(): String = "Test Device"
        override suspend fun fetchWardPolicy(wardUid: String): DevicePolicyBundle? = onFetchWardPolicy(wardUid)
    }

    private class FakeApplication : Application() {
        private val prefsByName = mutableMapOf<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsByName.getOrPut(name ?: "default") { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val store = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = store.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = store[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = store.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removed.remove(key); pending[key] = values } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removed.remove(key); pending[key] = value } }
            override fun remove(key: String?) = apply { if (key != null) { pending.remove(key); removed.add(key) } }
            override fun clear() = apply { cleared = true; pending.clear(); removed.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (cleared) store.clear()
                removed.forEach { store.remove(it) }
                store.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    companion object {
        private fun dummyPartnerDao(): PartnerDao = Proxy.newProxyInstance(
            PartnerDao::class.java.classLoader,
            arrayOf(PartnerDao::class.java)
        ) { _, method, _ ->
            when {
                Flow::class.java.isAssignableFrom(method.returnType) -> emptyFlow<Any>()
                List::class.java.isAssignableFrom(method.returnType) -> emptyList<Any>()
                method.returnType == Int::class.javaPrimitiveType || method.returnType == Int::class.javaObjectType -> 0
                else -> null
            }
        } as PartnerDao

        private fun dummyPolicyDao(): DevicePolicyDao = Proxy.newProxyInstance(
            DevicePolicyDao::class.java.classLoader,
            arrayOf(DevicePolicyDao::class.java)
        ) { _, method, _ ->
            if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else null
        } as DevicePolicyDao
    }
}
