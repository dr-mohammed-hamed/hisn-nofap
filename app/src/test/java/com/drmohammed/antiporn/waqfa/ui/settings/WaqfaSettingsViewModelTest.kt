package com.drmohammed.antiporn.waqfa.ui.settings

import android.os.SystemClock
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import com.drmohammed.antiporn.testing.FakeTestDevicePolicyDao
import com.drmohammed.antiporn.testing.FakeTestPartnerDao
import com.drmohammed.antiporn.waqfa.data.WaqfaDao
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStats
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.data.WaqfaSessionEntity
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WaqfaSettingsViewModelTest {

    private lateinit var app: FakeTestApplicationContext
    private lateinit var policyRepo: PolicyRepository
    private lateinit var sessionManager: WaqfaSessionManager
    private lateinit var dhikrStatsStore: WaqfaDhikrStatsStore
    private lateinit var viewModel: WaqfaSettingsViewModel
    private lateinit var testScope: CoroutineScope
    private var engineStatus: Pair<Boolean, Boolean> = false to false

    @Before
    fun setUp() {
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { 10_000L }
        TrustedTimeProvider.wallTimeProvider = { 1_790_000_000_000L }
        TrustedTimeProvider.setAnchorForTesting(1_790_000_000_000L, 10_000L)

        app = FakeTestApplicationContext()
        val policyDao = FakeTestDevicePolicyDao()
        val partnerDao = FakeTestPartnerDao()
        AccountabilityRepository.setInstance(AccountabilityRepository(app, partnerDao, policyDao))
        policyRepo = PolicyRepository(context = app, policyDao = policyDao, partnerDao = partnerDao).apply {
            isDeviceOwnerProvider = { true }
        }
        PolicyRepository.setInstance(policyRepo)
        runBlocking {
            withTimeout(5_000L) {
                while (!policyRepo.isInitialPolicyLoaded) delay(5L)
            }
        }
        sessionManager = WaqfaSessionManager(app, WaqfaRepository(EmptyWaqfaDao(), app))
        dhikrStatsStore = WaqfaDhikrStatsStore(app)
        engineStatus = false to false
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        viewModel = WaqfaSettingsViewModel(
            application = app,
            policyRepository = policyRepo,
            sessionManager = sessionManager,
            retreatStatsStore = null,
            dhikrStatsStore = dhikrStatsStore
        ).apply {
            engineStatusOverride = { engineStatus }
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

    private fun policyJson(waqfaConfig: WaqfaConfig): String =
        DevicePolicyBundle.defaultPolicy().copy(waqfaConfig = waqfaConfig).toJson()

    @Test
    fun `initialize with legacy instant mode sets migration flag without dirtying hasUnsavedChanges`() {
        val legacyConfig = WaqfaConfig(
            useInstantAccessibilityMode = true,
            targetPackages = emptySet()
        )

        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(legacyConfig)
        )

        val state = viewModel.uiState.value
        assertTrue(state.needsLegacyInstantModeMigration)
        assertFalse(state.hasUnsavedChanges)
        assertTrue(state.config.useInstantAccessibilityMode)
    }

    @Test
    fun `hasUnsavedChanges turns true when config changes and returns false when reverted`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(isReasonRequired = false, targetPackages = emptySet()))
        )
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setReasonRequired(true)
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setReasonRequired(false)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `cooldown stepper clamps strictly within 1 to 180`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(cooldownMinutes = 3, targetPackages = emptySet()))
        )

        viewModel.setCooldownMinutes(0)
        assertEquals(1, viewModel.uiState.value.config.cooldownMinutes)

        viewModel.decrementCooldownMinutes()
        assertEquals(1, viewModel.uiState.value.config.cooldownMinutes)

        viewModel.incrementCooldownMinutes()
        assertEquals(2, viewModel.uiState.value.config.cooldownMinutes)

        viewModel.setCooldownMinutes(500)
        assertEquals(180, viewModel.uiState.value.config.cooldownMinutes)

        viewModel.incrementCooldownMinutes()
        assertEquals(180, viewModel.uiState.value.config.cooldownMinutes)

        viewModel.decrementCooldownMinutes()
        assertEquals(179, viewModel.uiState.value.config.cooldownMinutes)
    }

    @Test
    fun `buildPreviewConfigJson reflects unsaved draft strips targetPackages and forces instant mode false`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(
                WaqfaConfig(
                    useInstantAccessibilityMode = true,
                    isReasonRequired = false,
                    cooldownMinutes = 3,
                    allowOpenSession = false,
                    targetPackages = setOf("com.example.one", "com.example.two")
                )
            )
        )

        viewModel.setReasonRequired(true)
        viewModel.setCooldownMinutes(12)
        viewModel.setAllowOpenSession(true)

        val preview = WaqfaConfig.fromJson(JSONObject(viewModel.buildPreviewConfigJson()))

        assertTrue(preview.isReasonRequired)
        assertEquals(12, preview.cooldownMinutes)
        assertTrue(preview.allowOpenSession)
        assertFalse(preview.useInstantAccessibilityMode)
        assertTrue(preview.targetPackages.isEmpty())
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `addQuickDuration and removeQuickDuration maintain sorted unique list and keep at least one`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(
                WaqfaConfig(
                    quickDurationsMinutes = listOf(10, 30),
                    targetPackages = emptySet()
                )
            )
        )

        viewModel.addQuickDuration(5)
        viewModel.addQuickDuration(10)
        viewModel.addQuickDuration(20)
        viewModel.addQuickDuration(0)
        viewModel.addQuickDuration(999)
        assertEquals(
            listOf(1, 5, 10, 20, 30, 180),
            viewModel.uiState.value.config.quickDurationsMinutes
        )

        assertFalse(viewModel.removeQuickDuration(99))
        for (minutes in listOf(1, 5, 10, 20, 30)) {
            assertTrue(viewModel.removeQuickDuration(minutes))
        }
        assertEquals(listOf(180), viewModel.uiState.value.config.quickDurationsMinutes)
        assertFalse(viewModel.removeQuickDuration(180))
        assertEquals(listOf(180), viewModel.uiState.value.config.quickDurationsMinutes)
    }

    @Test
    fun `refreshEngineStatus prioritizes accessibility then usage access then dormant`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(targetPackages = emptySet()))
        )

        val cases = listOf(
            (true to true) to WaqfaEngineType.INSTANT_0MS,
            (true to false) to WaqfaEngineType.INSTANT_0MS,
            (false to true) to WaqfaEngineType.USAGE_STATS_FALLBACK,
            (false to false) to WaqfaEngineType.DORMANT
        )

        for ((status, expectedEngine) in cases) {
            engineStatus = status
            viewModel.refreshEngineStatus()
            val state = viewModel.uiState.value
            assertEquals(expectedEngine, state.engineType)
            assertEquals(status.first, state.isAccessibilityActive)
            assertEquals(status.second, state.hasUsageStatsPermission)
        }
    }

    @Test
    fun `saveSettings clears legacy instant mode and migration flag`() = runBlocking {
        val legacy = WaqfaConfig(useInstantAccessibilityMode = true, targetPackages = emptySet())
        viewModel.initialize(isRemote = false, wardId = null, policyJson = policyJson(legacy))

        var success: Boolean? = null
        var saved: DevicePolicyBundle? = null
        viewModel.saveSettings { ok, policy, _ ->
            success = ok
            saved = policy
        }
        withTimeout(5_000L) {
            while (success == null) delay(5L)
        }

        assertEquals(true, success)
        assertEquals(false, saved!!.waqfaConfig.useInstantAccessibilityMode)
        assertFalse(viewModel.uiState.value.needsLegacyInstantModeMigration)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `saveSettings sanitizes rapid tap message and clears hasUnsavedChanges`() = runBlocking {
        viewModel.initialize(isRemote = false, wardId = null, policyJson = policyJson(WaqfaConfig(targetPackages = emptySet())))
        viewModel.setDhikrRapidTapMessage("  تمهل   واذكر الله  ")

        var success: Boolean? = null
        var saved: DevicePolicyBundle? = null
        viewModel.saveSettings { ok, policy, _ ->
            success = ok
            saved = policy
        }
        withTimeout(5_000L) {
            while (success == null) delay(5L)
        }

        assertEquals(true, success)
        assertEquals("تمهل واذكر الله", saved!!.waqfaConfig.dhikrRapidTapMessage)
        assertEquals("تمهل واذكر الله", viewModel.uiState.value.config.dhikrRapidTapMessage)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `remote initialize with blank wardId emits RemoteLoadFailed`() = runBlocking {
        viewModel.initialize(
            isRemote = true,
            wardId = "   ",
            policyJson = policyJson(WaqfaConfig())
        )

        val event = withTimeout(2_000L) { viewModel.events.first() }
        assertTrue(event is WaqfaSettingsEvent.RemoteLoadFailed)
        assertTrue(viewModel.uiState.value.isRemote)
    }

    @Test
    fun `shouldPromptMasterActivation returns true only when disabled with rule edits and targets`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(isEnabled = false, targetPackages = emptySet()))
        )

        assertFalse(viewModel.shouldPromptMasterActivation())

        viewModel.setReasonRequired(true)
        assertFalse(viewModel.shouldPromptMasterActivation())

        viewModel.setTargetPackages(setOf("com.example.distract"))
        assertTrue(viewModel.shouldPromptMasterActivation())

        viewModel.setWaqfaEnabled(true)
        assertFalse(viewModel.shouldPromptMasterActivation())
    }

    @Test
    fun `setTargetPackages immediately prunes removed selectedAppPreviews`() = runBlocking {
        viewModel.appLabelsLoaderOverride = { pkgs ->
            pkgs.map { WaqfaSelectedAppPreview(it, "Label:$it") }.sortedBy { it.appName }
        }
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(targetPackages = setOf("com.a", "com.b")))
        )
        withTimeout(2_000L) {
            while (viewModel.uiState.value.selectedAppPreviews.size != 2) delay(5L)
        }

        viewModel.setTargetPackages(setOf("com.a"))

        assertEquals(
            listOf("com.a"),
            viewModel.uiState.value.selectedAppPreviews.map { it.packageName }
        )
    }

    @Test
    fun `WaqfaConfig fromMap and fromJson clamp cooldown and normalize quickDurations`() {
        val rawMap = mapOf(
            "cooldownMinutes" to 999,
            "quickDurationsMinutes" to listOf(30, 0, -5, 10, 30, 250, 10)
        )
        val fromMap = WaqfaConfig.fromMap(rawMap)
        assertEquals(180, fromMap.cooldownMinutes)
        assertEquals(listOf(10, 30), fromMap.quickDurationsMinutes)

        val rawJson = JSONObject()
            .put("cooldownMinutes", 999)
            .put("quickDurationsMinutes", org.json.JSONArray(listOf(30, 0, -5, 10, 30, 250, 10)))
        val fromJson = WaqfaConfig.fromJson(rawJson)
        assertEquals(180, fromJson.cooldownMinutes)
        assertEquals(listOf(10, 30), fromJson.quickDurationsMinutes)
    }

    @Test
    fun `dhikr mutators clamp target count normalize option truncate custom phrase and toggle dirty flag`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(targetPackages = emptySet()))
        )
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setPauseMode(WaqfaPauseMode.TIMED_BREATHING)
        assertEquals(WaqfaPauseMode.TIMED_BREATHING, viewModel.uiState.value.config.pauseMode)
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setDhikrTargetCount(5)
        assertEquals(10, viewModel.uiState.value.config.dhikrTargetCount)

        viewModel.setDhikrTargetCount(250)
        assertEquals(100, viewModel.uiState.value.config.dhikrTargetCount)

        viewModel.setDhikrOptionId("  RANDOM ")
        assertEquals(WaqfaDhikrOption.RANDOM.id, viewModel.uiState.value.config.dhikrOptionId)

        viewModel.setDhikrOptionId("unknown_option")
        assertEquals(WaqfaDhikrOption.SUBHANALLAH.id, viewModel.uiState.value.config.dhikrOptionId)

        viewModel.setDhikrOptionId("custom")
        val overlong = "أ".repeat(80)
        viewModel.setDhikrCustomPhrase(overlong)
        assertEquals(60, viewModel.uiState.value.config.dhikrCustomPhrase.length)

        // Revert all back to initial defaults -> hasUnsavedChanges becomes false
        viewModel.setPauseMode(WaqfaPauseMode.DHIKR_COUNTER)
        viewModel.setDhikrTargetCount(WaqfaConfig.DEFAULT_DHIKR_TARGET_COUNT)
        viewModel.setDhikrOptionId(WaqfaDhikrOption.RANDOM.id)
        viewModel.setDhikrCustomPhrase("")
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `buildPreviewConfigJson includes unsaved dhikr configuration fields`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(targetPackages = setOf("com.example.app")))
        )

        viewModel.setPauseMode(WaqfaPauseMode.DHIKR_COUNTER)
        viewModel.setDhikrTargetCount(50)
        viewModel.setDhikrOptionId(WaqfaDhikrOption.CUSTOM.id)
        viewModel.setDhikrCustomPhrase("أستغفر الله")

        val preview = WaqfaConfig.fromJson(JSONObject(viewModel.buildPreviewConfigJson()))

        assertEquals(WaqfaPauseMode.DHIKR_COUNTER, preview.pauseMode)
        assertEquals(50, preview.dhikrTargetCount)
        assertEquals(WaqfaDhikrOption.CUSTOM.id, preview.dhikrOptionId)
        assertEquals("أستغفر الله", preview.dhikrCustomPhrase)
        assertTrue(preview.targetPackages.isEmpty())
    }

    @Test
    fun `local initialize loads dhikrStats while remote initialize skips local dhikrStats`() = runBlocking {
        dhikrStatsStore.addCount(33)

        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(pauseMode = WaqfaPauseMode.DHIKR_COUNTER))
        )
        withTimeout(2_000L) {
            while (viewModel.uiState.value.dhikrStats.totalCount != 33) delay(5L)
        }
        assertEquals(WaqfaDhikrStats(todayCount = 33, totalCount = 33), viewModel.uiState.value.dhikrStats)

        val remoteViewModel = WaqfaSettingsViewModel(
            application = app,
            policyRepository = policyRepo,
            sessionManager = sessionManager,
            retreatStatsStore = null,
            dhikrStatsStore = dhikrStatsStore
        ).apply {
            engineStatusOverride = { engineStatus }
            coroutineScopeOverride = testScope
        }
        remoteViewModel.initialize(
            isRemote = true,
            wardId = "ward-123",
            policyJson = policyJson(WaqfaConfig(pauseMode = WaqfaPauseMode.DHIKR_COUNTER))
        )
        delay(50L)
        assertEquals(WaqfaDhikrStats(todayCount = 0, totalCount = 0), remoteViewModel.uiState.value.dhikrStats)
    }

    @Test
    fun `refreshLocalStats picks up newly added dhikr counts`() = runBlocking {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(pauseMode = WaqfaPauseMode.DHIKR_COUNTER))
        )
        dhikrStatsStore.addCount(12)
        viewModel.refreshLocalStats()
        withTimeout(2_000L) {
            while (viewModel.uiState.value.dhikrStats.totalCount != 12) delay(5L)
        }
        assertEquals(WaqfaDhikrStats(todayCount = 12, totalCount = 12), viewModel.uiState.value.dhikrStats)
    }

    @Test
    fun `updating dhikr haptic, rapid tap action, custom warning, and gate stats marks unsaved changes`() {
        viewModel.initialize(
            isRemote = false,
            wardId = null,
            policyJson = policyJson(WaqfaConfig(targetPackages = emptySet()))
        )
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setDhikrHapticEnabled(false)
        assertFalse(viewModel.uiState.value.config.dhikrHapticEnabled)
        assertTrue(viewModel.uiState.value.hasUnsavedChanges)

        viewModel.setDhikrRapidTapAction(WaqfaRapidTapAction.RESET_COUNT)
        assertEquals(WaqfaRapidTapAction.RESET_COUNT, viewModel.uiState.value.config.dhikrRapidTapAction)

        viewModel.setDhikrRapidTapMessage("ا".repeat(120))
        assertEquals(WaqfaConfig.MAX_DHIKR_WARNING_LENGTH, viewModel.uiState.value.config.dhikrRapidTapMessage.length)

        viewModel.setShowGateStatsDuringPause(true)
        assertTrue(viewModel.uiState.value.config.showGateStatsDuringPause)

        // Revert all back to defaults -> clean
        viewModel.setDhikrHapticEnabled(true)
        viewModel.setDhikrRapidTapAction(WaqfaRapidTapAction.IGNORE_RAPID_TAP)
        viewModel.setDhikrRapidTapMessage("")
        viewModel.setShowGateStatsDuringPause(false)
        assertFalse(viewModel.uiState.value.hasUnsavedChanges)
    }

    @Test
    fun `shouldAutoExpandFlexibleOptions expands only when open session or warn only is active`() {
        assertFalse(
            WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(
                WaqfaConfig(
                    allowOpenSession = false,
                    dhikrRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP
                )
            )
        )
        assertFalse(
            WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(
                WaqfaConfig(
                    allowOpenSession = false,
                    dhikrRapidTapAction = WaqfaRapidTapAction.RESET_COUNT
                )
            )
        )
        assertTrue(
            WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(
                WaqfaConfig(
                    allowOpenSession = true,
                    dhikrRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP
                )
            )
        )
        assertFalse(
            WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(
                WaqfaConfig(
                    allowOpenSession = false,
                    pauseMode = com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode.TIMED_BREATHING,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            )
        )
        assertTrue(
            WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(
                WaqfaConfig(
                    allowOpenSession = false,
                    pauseMode = com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode.DHIKR_COUNTER,
                    dhikrRapidTapAction = WaqfaRapidTapAction.WARN_ONLY
                )
            )
        )
    }

    @Test
    fun `shouldShowSaveBar is visible only when dirty or legacy migration needed`() {
        assertFalse(WaqfaSettingsViewModel.shouldShowSaveBar(hasUnsavedChanges = false, needsLegacyInstantModeMigration = false))
        assertTrue(WaqfaSettingsViewModel.shouldShowSaveBar(hasUnsavedChanges = true, needsLegacyInstantModeMigration = false))
        assertTrue(WaqfaSettingsViewModel.shouldShowSaveBar(hasUnsavedChanges = false, needsLegacyInstantModeMigration = true))
        assertTrue(WaqfaSettingsViewModel.shouldShowSaveBar(hasUnsavedChanges = true, needsLegacyInstantModeMigration = true))
    }

    private class EmptyWaqfaDao : WaqfaDao {
        override suspend fun insertSession(session: WaqfaSessionEntity): Long = 1L
        override fun insertSessionBlocking(session: WaqfaSessionEntity): Long = 1L
        override suspend fun updateSession(session: WaqfaSessionEntity) {}
        override fun updateSessionBlocking(session: WaqfaSessionEntity) {}
        override suspend fun getActiveSession(packageName: String): WaqfaSessionEntity? = null
        override fun getActiveSessionBlocking(packageName: String): WaqfaSessionEntity? = null
        override suspend fun getAllActiveSessions(): List<WaqfaSessionEntity> = emptyList()
        override fun getAllActiveSessionsBlocking(): List<WaqfaSessionEntity> = emptyList()
        override suspend fun markSessionCompleted(id: Long, actualEndMs: Long, action: String) {}
        override fun markSessionCompletedBlocking(id: Long, actualEndMs: Long, action: String) {}
        override suspend fun markActiveSessionsCompletedForPackage(packageName: String, actualEndMs: Long, action: String) {}
        override suspend fun markAllActiveSessionsCompleted(actualEndMs: Long, action: String) {}
        override suspend fun updateExtensionState(
            id: Long,
            newPlannedEndMs: Long,
            newDurationMinutes: Int,
            newRemainingActiveMs: Long,
            isExtended: Int
        ) {}
        override suspend fun updateActiveBudgetState(
            id: Long,
            remainingActiveMs: Long,
            pausedAtTrustedMs: Long?,
            plannedEndAtTrustedMs: Long
        ) {}
        override fun getRecentSessions(limit: Int): Flow<List<WaqfaSessionEntity>> = flowOf(emptyList())
        override fun getAllSessionsFlow(): Flow<List<WaqfaSessionEntity>> = flowOf(emptyList())
        override suspend fun getTotalSessionCount(): Int = 0
        override suspend fun deleteSessionsOlderThan(cutoffTimeMs: Long): Int = 0
    }
}
