package com.drmohammed.antiporn.ui.settings

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.core.engine.DeactivationDelayTier
import com.drmohammed.antiporn.core.engine.DeactivationSafetyConfigSnapshot
import com.drmohammed.antiporn.core.engine.DeactivationSafetyPolicy
import com.drmohammed.antiporn.core.engine.DeactivationWindowPhase
import com.drmohammed.antiporn.core.engine.TierChangeDecision
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsViewModelTest {

    private fun createViewModel(
        scope: CoroutineScope,
        initialPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy()
    ): SettingsViewModel {
        val app = FakeApplication()
        val policyDao = FakeDevicePolicyDao()
        val partnerDao = FakePartnerDao()
        val policyRepo = PolicyRepository(
            context = app,
            policyDao = policyDao,
            partnerDao = partnerDao
        )
        var policy = initialPolicy
        return SettingsViewModel(
            application = app,
            otaRepository = null,
            googleAuthManager = null,
            accountabilityRepo = null,
            policyRepository = policyRepo,
            waqfRepository = null,
            coroutineScopeOverride = scope
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
            mainDispatcher = Dispatchers.Unconfined
            trustedTimeReadyProvider = { true }
            deactivationSafetySnapshotProvider = { DeactivationSafetyConfigSnapshot() }
            isDeviceOwnerProvider = { false }
            trustedTimeProvider = { 1_000_000L }
            projectionRunningProvider = { false }
            standaloneActiveProvider = { false }
            projectionInitErrorProvider = { "" }
            standaloneInitErrorProvider = { "" }
            projectionFpsProvider = { 0f }
            standaloneFpsProvider = { 0f }
            projectionLastDetectionProvider = { ScreenAiProjectionService.Companion.LastDetection() }
            standaloneLastDetectionProvider = { ScreenAiProjectionService.Companion.LastDetection() }
            modelNameProvider = { "Halalify v2" }
            standbyHealthyProvider = { false }
            metricsSnapshotProvider = { VisionAiMetricsSnapshot() }
            acceleratorDecisionProvider = {
                AiAcceleratorDecision(
                    status = AiProbeStatus.UNKNOWN,
                    reason = AiProbeReason.NONE,
                    deviceModelKey = "test-key"
                )
            }
            resetForReprobeProvider = {
                AiAcceleratorDecision(
                    status = AiProbeStatus.UNKNOWN,
                    reason = AiProbeReason.NONE,
                    deviceModelKey = "test-key"
                )
            }
            ensureProbedProvider = { _, onComplete ->
                onComplete(
                    AiAcceleratorDecision(
                        status = AiProbeStatus.GPU_FP16_VERIFIED,
                        reason = AiProbeReason.GPU_VERIFIED_FP16,
                        deviceModelKey = "test-key",
                        gpuMedianMs = 11L,
                        xnnpackMedianMs = 34L
                    )
                )
            }
            activeCoordinatorProvider = { null }
            currentPolicyProvider = { policy }
            selfPolicyPatcher = { transform ->
                policy = transform(policy)
                policy
            }
        }
    }

    @Test
    fun `refreshAiState distinguishes active engine, smart standby ready, and stopped states`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var policy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
            )
            var standaloneActive = false
            var standbyHealthy = true
            var snapshot = VisionAiMetricsSnapshot(
                mode = "IDLE",
                delegateName = "UNKNOWN",
                probeStatus = "UNKNOWN",
                probeReason = "NONE"
            )
            var decision = AiAcceleratorDecision(
                status = AiProbeStatus.GPU_FP16_VERIFIED,
                reason = AiProbeReason.GPU_VERIFIED_FP16,
                deviceModelKey = "k",
                gpuMedianMs = 12L,
                xnnpackMedianMs = 38L
            )

            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                standaloneActiveProvider = { standaloneActive }
                standbyHealthyProvider = { standbyHealthy }
                metricsSnapshotProvider = { snapshot }
                acceleratorDecisionProvider = { decision }
            }

            // 1. Smart Standby Ready
            vm.refreshAiState()
            var state = vm.uiState.value
            assertTrue(state.isAiRunning)
            assertFalse(state.isAiEngineActiveNow)
            assertTrue(state.isAiStandbyReady)
            assertTrue(state.isAiEnabledInPolicy)
            assertEquals("GPU_FP16", state.aiDelegateName)
            assertEquals("GPU_FP16_VERIFIED", state.aiProbeStatus)
            assertEquals(12L, state.aiBenchmarkGpuMs)
            assertEquals(38L, state.aiBenchmarkXnnpackMs)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, state.aiSensitivity)

            // 2. Active Engine Now
            standaloneActive = true
            standbyHealthy = false
            snapshot = VisionAiMetricsSnapshot(
                mode = "STANDALONE_A11Y",
                delegateName = "GPU_FP16",
                avgCaptureMs = 9L,
                avgInferenceMs = 14L,
                effectiveFps = 18.5f,
                skippedStaticFrames = 7L,
                skippedTextOnlyFrames = 3L,
                probeStatus = "GPU_FP16_VERIFIED",
                probeReason = "GPU_VERIFIED_FP16",
                benchmarkGpuMs = 12L,
                benchmarkXnnpackMs = 38L
            )
            vm.refreshAiState()
            state = vm.uiState.value
            assertTrue(state.isAiRunning)
            assertTrue(state.isAiEngineActiveNow)
            assertFalse(state.isAiStandbyReady)
            assertEquals("STANDALONE_A11Y", state.aiCaptureMode)
            assertEquals(14L, state.aiAvgInferenceMs)
            assertEquals(9L, state.aiAvgCaptureMs)
            assertEquals(7L, state.aiSkippedStaticFrames)
            assertEquals(3L, state.aiSkippedTextFrames)
            assertEquals(18.5f, state.aiFps, 0.01f)

            // 3. Stopped
            standaloneActive = false
            policy = policy.copy(isScreenAiEnabledGlobally = false)
            vm.refreshAiState()
            state = vm.uiState.value
            assertFalse(state.isAiRunning)
            assertFalse(state.isAiEngineActiveNow)
            assertFalse(state.isAiStandbyReady)
            assertFalse(state.isAiEnabledInPolicy)
            assertEquals("IDLE", state.aiCaptureMode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setAiSensitivity updates normalized sensitivity when unlocked and blocks when guardian locked`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var policy = DevicePolicyBundle.defaultPolicy()
            var patchCalls = 0
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                selfPolicyPatcher = { transform ->
                    patchCalls++
                    policy = transform(policy)
                    policy
                }
            }

            vm.setAiSensitivity(" quiet ")
            assertEquals(1, patchCalls)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, vm.uiState.value.aiSensitivity)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, policy.screenAiSensitivity)

            // Guardian lock blocks self-control mutations
            policy = policy.copy(isSupervised = true, isSelfControlAllowed = false)
            vm.setAiSensitivity(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT)
            assertEquals(1, patchCalls)
            assertTrue(vm.uiState.value.isAiControlLocked)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, vm.uiState.value.aiSensitivity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `triggerGpuReprobe resets store, completes probe, and clears inProgress flag`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var resetCalled = false
            var storedDecision = AiAcceleratorDecision(
                status = AiProbeStatus.XNNPACK_ONLY,
                reason = AiProbeReason.GPU_PROBE_TIMEOUT,
                deviceModelKey = "k",
                gpuMedianMs = 0L,
                xnnpackMedianMs = 45L
            )
            val vm = createViewModel(scope).apply {
                acceleratorDecisionProvider = { storedDecision }
                resetForReprobeProvider = {
                    resetCalled = true
                    storedDecision = AiAcceleratorDecision(
                        status = AiProbeStatus.UNKNOWN,
                        reason = AiProbeReason.NONE,
                        deviceModelKey = "k"
                    )
                    storedDecision
                }
                ensureProbedProvider = { _, onComplete ->
                    assertTrue(uiState.value.isGpuReprobeInProgress)
                    storedDecision = AiAcceleratorDecision(
                        status = AiProbeStatus.GPU_FP32_VERIFIED,
                        reason = AiProbeReason.GPU_VERIFIED_FP32,
                        deviceModelKey = "k",
                        gpuMedianMs = 15L,
                        xnnpackMedianMs = 45L
                    )
                    onComplete(storedDecision)
                }
            }

            vm.triggerGpuReprobe()

            assertTrue(resetCalled)
            assertFalse(vm.uiState.value.isGpuReprobeInProgress)
            assertEquals("GPU_FP32", vm.uiState.value.aiDelegateName)
            assertEquals("GPU_FP32_VERIFIED", vm.uiState.value.aiProbeStatus)
            assertEquals("GPU_VERIFIED_FP32", vm.uiState.value.aiProbeReason)
            assertEquals(15L, vm.uiState.value.aiBenchmarkGpuMs)
            assertEquals(45L, vm.uiState.value.aiBenchmarkXnnpackMs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startAiMetricsTicker and stopAiMetricsTicker reference count observers and cancel job only at zero`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            assertFalse(vm.isAiMetricsTickerActive())
            assertEquals(0, vm.aiTickerObserverCountForTest())

            vm.startAiMetricsTicker()
            assertTrue(vm.isAiMetricsTickerActive())
            assertEquals(1, vm.aiTickerObserverCountForTest())

            vm.startAiMetricsTicker()
            assertTrue(vm.isAiMetricsTickerActive())
            assertEquals(2, vm.aiTickerObserverCountForTest())

            vm.stopAiMetricsTicker()
            assertTrue(vm.isAiMetricsTickerActive())
            assertEquals(1, vm.aiTickerObserverCountForTest())

            vm.stopAiMetricsTicker()
            assertFalse(vm.isAiMetricsTickerActive())
            assertEquals(0, vm.aiTickerObserverCountForTest())

            // Extra stop never underflows below zero
            vm.stopAiMetricsTicker()
            assertFalse(vm.isAiMetricsTickerActive())
            assertEquals(0, vm.aiTickerObserverCountForTest())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `observePolicy updates isAiEnabledInPolicy, aiSensitivity, and isAiControlLocked`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val policyFlow = MutableStateFlow(DevicePolicyBundle.defaultPolicy())
            val vm = createViewModel(scope).apply {
                policyFlowProvider = { policyFlow }
                currentPolicyProvider = { policyFlow.value }
            }

            vm.observePolicy()
            assertFalse(vm.uiState.value.isAiEnabledInPolicy)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED, vm.uiState.value.aiSensitivity)
            assertFalse(vm.uiState.value.isAiControlLocked)

            policyFlow.value = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
                isSupervised = true,
                isSelfControlAllowed = false
            )
            assertTrue(vm.uiState.value.isAiEnabledInPolicy)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, vm.uiState.value.aiSensitivity)
            assertTrue(vm.uiState.value.isAiControlLocked)

            policyFlow.value = policyFlow.value.copy(
                isScreenAiEnabledGlobally = false,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                isSelfControlAllowed = true
            )
            assertFalse(vm.uiState.value.isAiEnabledInPolicy)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, vm.uiState.value.aiSensitivity)
            assertFalse(vm.uiState.value.isAiControlLocked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `observePolicy_setsReadyToExecuteWithinSixHourWindow`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val unlockAt = 1_000_000L
            val now = unlockAt + 3_600_000L
            val policyFlow = MutableStateFlow(
                DevicePolicyBundle.defaultPolicy().copy(
                    deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                    deactivationUnlockAt = unlockAt
                )
            )
            val vm = createViewModel(scope).apply {
                trustedTimeProvider = { now }
                policyFlowProvider = { policyFlow }
                currentPolicyProvider = { policyFlow.value }
            }

            vm.observePolicy()

            assertTrue(vm.uiState.value.isDeactivationPending)
            assertEquals(DeactivationWindowPhase.READY_TO_EXECUTE, vm.uiState.value.deactivationWindowPhase)
            assertEquals(0L, vm.uiState.value.remainingDeactivationMs)
            assertEquals(
                DeactivationSafetyPolicy.EXECUTION_WINDOW_MS - 3_600_000L,
                vm.uiState.value.remainingExecutionWindowMs
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `observePolicy_autoCancelsWhenExecutionWindowExpired`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val unlockAt = 1_000_000L
            val expiredNow = unlockAt + DeactivationSafetyPolicy.EXECUTION_WINDOW_MS + 1L
            var autoCancelCalls = 0
            val policyFlow = MutableStateFlow(
                DevicePolicyBundle.defaultPolicy().copy(
                    deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                    deactivationUnlockAt = unlockAt
                )
            )
            val vm = createViewModel(scope).apply {
                trustedTimeProvider = { expiredNow }
                policyFlowProvider = { policyFlow }
                currentPolicyProvider = { policyFlow.value }
                deactivationAutoCanceller = {
                    autoCancelCalls++
                    Result.success(Unit)
                }
            }

            vm.observePolicy()

            assertEquals(1, autoCancelCalls)
            assertFalse(vm.uiState.value.isDeactivationPending)
            assertEquals(DeactivationWindowPhase.IDLE, vm.uiState.value.deactivationWindowPhase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `changeDeactivationDelayTier_updatesUiStateWithNewTierAndPendingReduction`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val now = 2_000_000L
            var currentConfig = DeactivationSafetyConfigSnapshot(
                effectiveTier = DeactivationDelayTier.STANDARD_48H
            )
            val vm = createViewModel(scope).apply {
                trustedTimeProvider = { now }
                deactivationSafetySnapshotProvider = { currentConfig }
                deactivationTierChangeHandler = { target, ts ->
                    if (target.delayMs > currentConfig.effectiveTier.delayMs) {
                        currentConfig = DeactivationSafetyConfigSnapshot(effectiveTier = target)
                        TierChangeDecision.AppliedImmediately(target)
                    } else {
                        val effectiveAt = ts + currentConfig.effectiveTier.delayMs
                        currentConfig = currentConfig.copy(
                            pendingReductionTier = target,
                            pendingReductionAt = effectiveAt
                        )
                        TierChangeDecision.ScheduledReduction(
                            currentTier = currentConfig.effectiveTier,
                            targetTier = target,
                            effectiveAt = effectiveAt
                        )
                    }
                }
            }

            var extendResult: Result<TierChangeDecision>? = null
            vm.changeDeactivationDelayTier(DeactivationDelayTier.EXTENDED_7D) { extendResult = it }
            assertEquals(
                TierChangeDecision.AppliedImmediately(DeactivationDelayTier.EXTENDED_7D),
                extendResult?.getOrNull()
            )
            assertEquals(DeactivationDelayTier.EXTENDED_7D, vm.uiState.value.deactivationDelayTier)

            var reduceResult: Result<TierChangeDecision>? = null
            vm.changeDeactivationDelayTier(DeactivationDelayTier.STANDARD_48H) { reduceResult = it }
            assertTrue(reduceResult?.getOrNull() is TierChangeDecision.ScheduledReduction)
            assertEquals(DeactivationDelayTier.EXTENDED_7D, vm.uiState.value.deactivationDelayTier)
            assertEquals(DeactivationDelayTier.STANDARD_48H, vm.uiState.value.pendingDelayReductionTier)
            assertEquals(
                now + DeactivationDelayTier.EXTENDED_7D.delayMs,
                vm.uiState.value.pendingDelayReductionAt
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `changeDeactivationDelayTier_failsWhenTrustedTimeUnavailable`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var handlerInvoked = false
            val vm = createViewModel(scope).apply {
                trustedTimeReadyProvider = { false }
                trustedTimeSyncer = { }
                deactivationTierChangeHandler = { _, _ ->
                    handlerInvoked = true
                    TierChangeDecision.AppliedImmediately(DeactivationDelayTier.EXTENDED_7D)
                }
            }

            var result: Result<TierChangeDecision>? = null
            vm.changeDeactivationDelayTier(DeactivationDelayTier.EXTENDED_7D) { result = it }

            assertFalse(handlerInvoked)
            assertTrue(result?.isFailure == true)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `triggerGpuReprobe resets inProgress flag when reset or probe provider throws or times out`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope).apply {
                resetForReprobeProvider = {
                    throw IllegalStateException("reset failed")
                }
            }

            vm.triggerGpuReprobe()
            assertFalse(vm.uiState.value.isGpuReprobeInProgress)

            vm.resetForReprobeProvider = {
                AiAcceleratorDecision(
                    status = AiProbeStatus.UNKNOWN,
                    reason = AiProbeReason.NONE,
                    deviceModelKey = "k"
                )
            }
            vm.ensureProbedProvider = { _, _ ->
                throw IllegalStateException("ensureProbed failed")
            }

            vm.triggerGpuReprobe()
            assertFalse(vm.uiState.value.isGpuReprobeInProgress)

            // Watchdog clears inProgress if ensureProbedProvider never invokes callback
            vm.reprobeWatchdogTimeoutMs = 25L
            vm.ensureProbedProvider = { _, _ -> }
            vm.triggerGpuReprobe()
            assertTrue(vm.uiState.value.isGpuReprobeInProgress)

            delay(150L)
            assertFalse(vm.uiState.value.isGpuReprobeInProgress)
        } finally {
            scope.cancel()
        }
    }

    private class FakeDevicePolicyDao : DevicePolicyDao {
        private var entity: DevicePolicyEntity? = null
        private val flow = MutableStateFlow<DevicePolicyEntity?>(null)
        override fun getDevicePolicyFlow(): Flow<DevicePolicyEntity?> = flow
        override suspend fun getDevicePolicy(): DevicePolicyEntity? = entity
        override fun getDevicePolicyBlocking(): DevicePolicyEntity? = entity
        override suspend fun saveDevicePolicy(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
        override fun saveDevicePolicyBlocking(entity: DevicePolicyEntity) { this.entity = entity; flow.value = entity }
    }

    private class FakePartnerDao : PartnerDao {
        override fun getAllPartnersFlow(): Flow<List<PartnerEntity>> = MutableStateFlow(emptyList())
        override suspend fun getAllPartners(): List<PartnerEntity> = emptyList()
        override fun getAllPartnersBlocking(): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleFlow(role: String): Flow<List<PartnerEntity>> = MutableStateFlow(emptyList())
        override suspend fun getPartnersByRole(role: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByRoleBlocking(role: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnersById(id: String): List<PartnerEntity> = emptyList()
        override fun getPartnersByIdBlocking(id: String): List<PartnerEntity> = emptyList()
        override suspend fun getPartnerByIdAndRole(id: String, role: String): PartnerEntity? = null
        override fun getPartnerByIdAndRoleBlocking(id: String, role: String): PartnerEntity? = null
        override suspend fun savePartner(partner: PartnerEntity) {}
        override fun savePartnerBlocking(partner: PartnerEntity) {}
        override fun savePartnersBlocking(partners: List<PartnerEntity>) {}
        override suspend fun deletePartnerByIdAndRole(id: String, role: String): Int = 0
        override fun deletePartnerByIdAndRoleBlocking(id: String, role: String): Int = 0
        override suspend fun updatePartnerDisplayNameByRole(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
        override fun updatePartnerDisplayNameByRoleBlocking(id: String, role: String, newName: String, syncTimestamp: Long): Int = 0
    }

    private class FakeApplication : Application() {
        private val prefsMap = mutableMapOf<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsMap.getOrPut(name ?: "default") { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { if (key != null) data[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) data[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) data[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) data[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) data[key] = value }
            override fun remove(key: String?) = apply { if (key != null) data.remove(key) }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean = true
            override fun apply() {}
        }
    }
}
