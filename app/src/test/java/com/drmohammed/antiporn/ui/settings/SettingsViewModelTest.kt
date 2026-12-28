package com.drmohammed.antiporn.ui.settings

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.ai.core.inference.AiAcceleratorDecision
import com.drmohammed.antiporn.ai.core.inference.AiProbeReason
import com.drmohammed.antiporn.ai.core.inference.AiProbeStatus
import com.drmohammed.antiporn.ai.core.policy.AiEngineFlags
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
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
            localAiProfileUpdater = { level, sens ->
                policy = policy.copy(
                    screenAiProtectionLevel = level ?: policy.screenAiProtectionLevel,
                    screenAiSensitivity = sens ?: policy.screenAiSensitivity
                )
                com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome.Merged(
                    policy = policy,
                    changedFields = buildSet {
                        if (level != null) add("screenAiProtectionLevel")
                        if (sens != null) add("screenAiSensitivity")
                    },
                    savedVersion = policy.version,
                    wardAckConfirmed = true
                )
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
                localAiProfileUpdater = { level, sens ->
                    patchCalls++
                    policy = policy.copy(
                        screenAiProtectionLevel = level ?: policy.screenAiProtectionLevel,
                        screenAiSensitivity = sens ?: policy.screenAiSensitivity
                    )
                    com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome.Merged(
                        policy = policy,
                        changedFields = setOf("screenAiSensitivity"),
                        savedVersion = policy.version,
                        wardAckConfirmed = true
                    )
                }
            }

            vm.setAiSensitivity(" quiet ")
            assertEquals(1, patchCalls)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, vm.uiState.value.aiSensitivity)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, policy.screenAiSensitivity)

            // Guardian lock blocks self-control mutations (including effective supervision via guardianUid)
            policy = policy.copy(isSupervised = false, guardianUid = "g-1", isSelfControlAllowed = false)
            vm.setAiSensitivity(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT)
            assertEquals(1, patchCalls)
            assertTrue(vm.uiState.value.isAiControlLocked)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, vm.uiState.value.aiSensitivity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setAiProtectionLevel and setAiSensitivity save independently across all 9 combinations without altering enabled or apps`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val initialApps = setOf("com.example.browser")
            var policy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                customAiScanPackages = initialApps,
                excludedAiScanPackages = setOf("com.example.safe")
            )
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                localAiProfileUpdater = { level, sens ->
                    policy = policy.copy(
                        screenAiProtectionLevel = level ?: policy.screenAiProtectionLevel,
                        screenAiSensitivity = sens ?: policy.screenAiSensitivity,
                        version = policy.version + 1
                    )
                    com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome.Merged(
                        policy = policy,
                        changedFields = buildSet {
                            if (level != null) add("screenAiProtectionLevel")
                            if (sens != null) add("screenAiSensitivity")
                        },
                        savedVersion = policy.version,
                        wardAckConfirmed = true
                    )
                }
            }

            val levels = listOf(
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
            )
            val sensitivities = listOf(
                DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
            )
            for (level in levels) {
                vm.setAiProtectionLevel(level)
                for (sens in sensitivities) {
                    vm.setAiSensitivity(sens)
                    assertEquals(level, vm.uiState.value.aiProtectionLevel)
                    assertEquals(sens, vm.uiState.value.aiSensitivity)
                    assertTrue(policy.isScreenAiEnabledGlobally)
                    assertEquals(initialApps, policy.customAiScanPackages)
                    assertEquals(setOf("com.example.safe"), policy.excludedAiScanPackages)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setAiProtectionLevel ignores out of order stale save completion and reverts on failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var policy = DevicePolicyBundle.defaultPolicy()
            val firstDeferred = kotlinx.coroutines.CompletableDeferred<AiPolicyMergeOutcome>()
            val secondDeferred = kotlinx.coroutines.CompletableDeferred<AiPolicyMergeOutcome>()
            val recordedLevels = mutableListOf<String?>()
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                localAiProfileUpdater = { level, _ ->
                    recordedLevels.add(level)
                    if (recordedLevels.size == 1) firstDeferred.await() else secondDeferred.await()
                }
            }

            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT)
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM)

            // First save finishes while superseded by MAXIMUM: must NOT update UI state, then unblocks MAXIMUM
            val strictPolicy = policy.copy(screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT)
            firstDeferred.complete(
                AiPolicyMergeOutcome.Merged(
                    policy = strictPolicy,
                    changedFields = setOf("screenAiProtectionLevel"),
                    savedVersion = 1L,
                    wardAckConfirmed = true
                )
            )
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED, vm.uiState.value.aiProtectionLevel)
            assertEquals(
                listOf(
                    DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                    DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
                ),
                recordedLevels
            )

            // Second save completes and becomes the final persisted state
            val maxPolicy = policy.copy(screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM)
            secondDeferred.complete(
                AiPolicyMergeOutcome.Merged(
                    policy = maxPolicy,
                    changedFields = setOf("screenAiProtectionLevel"),
                    savedVersion = 2L,
                    wardAckConfirmed = true
                )
            )
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, vm.uiState.value.aiProtectionLevel)

            // Failure reverts to last confirmed policy state
            policy = DevicePolicyBundle.defaultPolicy().copy(
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
            )
            vm.localAiProfileUpdater = { _, _ ->
                AiPolicyMergeOutcome.Error("disk_error")
            }
            var result: SettingsViewModel.AiSensitivitySaveResult? = null
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT) { result = it }
            assertEquals(SettingsViewModel.AiSensitivitySaveResult.FAILED, result)
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED, vm.uiState.value.aiProtectionLevel)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `serialized rapid taps on setAiProtectionLevel and setAiSensitivity persist final tap and skip superseded middle tap`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var policy = DevicePolicyBundle.defaultPolicy()
            val levelGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val persistedLevels = mutableListOf<String>()
            val levelResults = mutableListOf<SettingsViewModel.AiSensitivitySaveResult>()
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                localAiProfileUpdater = { level, sens ->
                    if (level != null) {
                        if (persistedLevels.isEmpty()) {
                            levelGate.await()
                        }
                        persistedLevels.add(level)
                        policy = policy.copy(screenAiProtectionLevel = level, version = policy.version + 1)
                        AiPolicyMergeOutcome.Merged(
                            policy = policy,
                            changedFields = setOf("screenAiProtectionLevel"),
                            savedVersion = policy.version,
                            wardAckConfirmed = true
                        )
                    } else {
                        val nextSens = sens ?: policy.screenAiSensitivity
                        policy = policy.copy(screenAiSensitivity = nextSens, version = policy.version + 1)
                        AiPolicyMergeOutcome.Merged(
                            policy = policy,
                            changedFields = setOf("screenAiSensitivity"),
                            savedVersion = policy.version,
                            wardAckConfirmed = true
                        )
                    }
                }
            }

            // Rapid triple tap on protection level: STRICT -> BALANCED (superseded) -> MAXIMUM (final)
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT) { levelResults.add(it) }
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED) { levelResults.add(it) }
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM) { levelResults.add(it) }

            levelGate.complete(Unit)

            assertEquals(
                listOf(
                    DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                    DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
                ),
                persistedLevels
            )
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, policy.screenAiProtectionLevel)
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, vm.uiState.value.aiProtectionLevel)
            assertEquals(listOf(SettingsViewModel.AiSensitivitySaveResult.SAVED), levelResults)

            // Rapid triple tap on sensitivity: QUIET -> BALANCED (superseded) -> STRICT (final)
            val sensGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val persistedSensitivities = mutableListOf<String>()
            val sensResults = mutableListOf<SettingsViewModel.AiSensitivitySaveResult>()
            vm.localAiProfileUpdater = { _, sens ->
                val targetSens = sens ?: policy.screenAiSensitivity
                if (persistedSensitivities.isEmpty()) {
                    sensGate.await()
                }
                persistedSensitivities.add(targetSens)
                policy = policy.copy(screenAiSensitivity = targetSens, version = policy.version + 1)
                AiPolicyMergeOutcome.Merged(
                    policy = policy,
                    changedFields = setOf("screenAiSensitivity"),
                    savedVersion = policy.version,
                    wardAckConfirmed = true
                )
            }

            vm.setAiSensitivity(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET) { sensResults.add(it) }
            vm.setAiSensitivity(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED) { sensResults.add(it) }
            vm.setAiSensitivity(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT) { sensResults.add(it) }

            sensGate.complete(Unit)

            assertEquals(
                listOf(
                    DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                    DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT
                ),
                persistedSensitivities
            )
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, policy.screenAiSensitivity)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, vm.uiState.value.aiSensitivity)
            assertEquals(listOf(SettingsViewModel.AiSensitivitySaveResult.SAVED), sensResults)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `loadAiStateOnce does not set CLEAN_CAPTURE_UNAVAILABLE when AI is disabled with engineV2 off and MAXIMUM`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val previousEngineV2 = AiEngineFlags.isEngineV2Enabled
        try {
            AiEngineFlags.isEngineV2Enabled = false
            var policy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = false,
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
            )
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                standbyHealthyProvider = { true }
            }

            vm.refreshAiState()
            assertEquals(AiProtectionFallbackReason.NONE.name, vm.uiState.value.aiProtectionFallbackReason)

            policy = policy.copy(isScreenAiEnabledGlobally = true)
            vm.refreshAiState()
            assertEquals(
                AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE.name,
                vm.uiState.value.aiProtectionFallbackReason
            )
        } finally {
            AiEngineFlags.isEngineV2Enabled = previousEngineV2
            scope.cancel()
        }
    }

    @Test
    fun `setAiProtectionLevel blocks when effectively supervised via guardianUid and preserves unsupported future value`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var policy = DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                guardianUid = "guardian-uid-1",
                isSelfControlAllowed = false,
                screenAiProtectionLevel = "FUTURE_ULTRA_V9"
            )
            var patchCalled = false
            val vm = createViewModel(scope, policy).apply {
                currentPolicyProvider = { policy }
                localAiProfileUpdater = { _, _ ->
                    patchCalled = true
                    com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome.Error("should_not_be_called")
                }
            }

            vm.refreshAiState()
            assertTrue(vm.uiState.value.isAiControlLocked)
            assertTrue(vm.uiState.value.aiIsUnsupportedProtectionLevel)
            assertEquals("FUTURE_ULTRA_V9", vm.uiState.value.aiProtectionLevel)
            assertEquals("FUTURE_ULTRA_V9", vm.uiState.value.aiRawProtectionLevel)
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED, vm.uiState.value.aiEffectiveProtectionLevel)

            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM)
            assertFalse(patchCalled)
            assertEquals("FUTURE_ULTRA_V9", vm.uiState.value.aiProtectionLevel)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `loadAiStateOnce reports truthful scanner stopped, overlay unavailable, touch restricted, and preserves live degraded level`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val policy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
            )
            val policyFlow = MutableStateFlow(policy)
            var snapshot = VisionAiMetricsSnapshot()
            var engineActive = false
            var standbyReady = false
            var projState = ScreenAiProjectionService.Companion.ProjectionState.STOPPED_NEEDS_CONSENT
            val vm = createViewModel(scope, policy).apply {
                policyFlowProvider = { policyFlow }
                currentPolicyProvider = { policyFlow.value }
                standaloneActiveProvider = { engineActive }
                standbyHealthyProvider = { standbyReady }
                projectionStateProvider = { projState }
                metricsSnapshotProvider = { snapshot }
            }

            // 1. Enabled in policy, stopped engine, no standby -> SCANNER_STOPPED
            vm.refreshAiState()
            assertEquals(
                com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.SCANNER_STOPPED.name,
                vm.uiState.value.aiProtectionFallbackReason
            )

            // 2. Hard failure OVERLAY_UNAVAILABLE propagated even when engineActive == false
            snapshot = VisionAiMetricsSnapshot(
                protectionFallbackReason = com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.OVERLAY_UNAVAILABLE.name
            )
            vm.refreshAiState()
            assertEquals(
                com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.OVERLAY_UNAVAILABLE.name,
                vm.uiState.value.aiProtectionFallbackReason
            )

            // 3. Hard failure TOUCH_PASSTHROUGH_RESTRICTED propagated
            snapshot = VisionAiMetricsSnapshot(
                protectionFallbackReason = com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED.name
            )
            vm.refreshAiState()
            assertEquals(
                com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED.name,
                vm.uiState.value.aiProtectionFallbackReason
            )

            // 4. Live MAXIMUM -> STRICT degradation survives policy observation (applyDeactivationState)
            engineActive = true
            standbyReady = false
            projState = ScreenAiProjectionService.Companion.ProjectionState.ACTIVE
            snapshot = VisionAiMetricsSnapshot(
                effectiveProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                protectionFallbackReason = com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.PROJECTION_CAPTURE_DEGRADED.name
            )
            vm.refreshAiState()
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT, vm.uiState.value.aiEffectiveProtectionLevel)

            vm.observePolicy()
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT, vm.uiState.value.aiEffectiveProtectionLevel)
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

    @Test
    fun r13_rapidLocalSelectionAtoBtoA_keepsFinalAInUiAndStorage() = kotlinx.coroutines.runBlocking {
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            var currentPolicy = DevicePolicyBundle.defaultPolicy().copy(
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED
            )
            val savedLevels = mutableListOf<String>()
            val gateB = kotlinx.coroutines.CompletableDeferred<Unit>()
            val vm = createViewModel(scope).apply {
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
                mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
                currentPolicyProvider = { currentPolicy }
                localAiProfileUpdater = { level, _ ->
                    if (level == DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT) {
                        gateB.await()
                    }
                    if (level != null) {
                        savedLevels.add(level)
                        currentPolicy = currentPolicy.copy(screenAiProtectionLevel = level)
                    }
                    com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome.Merged(
                        policy = currentPolicy,
                        changedFields = emptySet()
                    )
                }
            }

            // A (BALANCED) -> B (STRICT, slow) -> A (BALANCED, rapid tap before B returns)
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT)
            vm.setAiProtectionLevel(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED)
            gateB.complete(Unit)

            assertEquals(
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                vm.uiState.value.aiProtectionLevel
            )
            assertEquals(
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                currentPolicy.screenAiProtectionLevel
            )
            assertEquals(
                "Final intended choice A must be persisted last (never overwritten by slow B)",
                DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                savedLevels.lastOrNull()
            )
        } finally {
            scope.cancel()
        }
    }
}
