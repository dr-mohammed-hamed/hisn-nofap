package com.drmohammed.antiporn.ui.accountability

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianAiSettingsTest {

    private fun createViewModel(
        scope: CoroutineScope,
        wardId: String = "ward-1",
        initialPolicy: DevicePolicyBundle = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            version = 5L
        ),
        acknowledgedVersion: Long = 5L
    ): GuardianControlViewModel {
        val app = FakeApplication()
        val policyDao = FakeDevicePolicyDao()
        val partnerDao = FakePartnerDao()
        val policyRepo = PolicyRepository(app, policyDao, partnerDao)
        val accountabilityRepo = AccountabilityRepository(app, partnerDao, policyDao)
        return GuardianControlViewModel(
            application = app,
            policyRepository = policyRepo,
            accountabilityRepository = accountabilityRepo,
            partnerDao = partnerDao,
            coroutineScopeOverride = scope
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
            mainDispatcher = Dispatchers.Unconfined
            isOnlineNowProvider = { true }
            guardianUidProvider = { "guardian-1" }
            guardianNameProvider = { "Guardian" }
            setStateForTest(
                GuardianControlUiState(
                    wardId = wardId,
                    wardName = "Ward One",
                    isLoading = false,
                    isSaving = false,
                    currentPolicy = initialPolicy,
                    initialPolicySnapshot = initialPolicy.copy(),
                    isScreenAiEnabledGlobally = initialPolicy.isScreenAiEnabledGlobally,
                    version = initialPolicy.version,
                    acknowledgedVersion = acknowledgedVersion
                )
            )
        }
    }

    @Test
    fun `stale draft conflict emits reload prompt without overwriting server policy`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
        val serverPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            version = 6L
        )
        vm.remoteAiPatchPusher = { _, _, _, _ ->
            AiPolicyMergeOutcome.Conflict(
                conflictingFields = setOf(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL),
                latestPolicy = serverPolicy
            )
        }

        vm.updateScreenAiSettingsFromSheet(
            enabled = true,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            targetWardIdOverride = "ward-1"
        )

        val event = vm.events.first() as GuardianControlEvent.ShowActionFeedbackRes
        assertEquals(R.string.guardian_ai_sheet_conflict_reload, event.resId)
        assertEquals(R.string.guardian_ai_sheet_reload_action, event.actionResId)
        assertEquals(HisnFeedback.Severity.WARNING, event.severity)
        // Baseline must not have been overwritten and pending patch must be cleared so reload never auto-replays
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            vm.uiState.value.currentPolicy.screenAiProtectionLevel
        )
        assertNull(vm.pendingRemoteAiPatchForTest())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `offline save keeps draft intact and never reports fake success`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
        var pusherCalled = false
        vm.isOnlineNowProvider = { false }
        vm.remoteAiPatchPusher = { _, _, _, _ ->
            pusherCalled = true
            AiPolicyMergeOutcome.Offline
        }

        vm.updateScreenAiSettingsFromSheet(
            enabled = true,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            targetWardIdOverride = "ward-1"
        )

        val event = vm.events.first() as GuardianControlEvent.ShowFeedbackRes
        assertEquals(R.string.toast_remote_save_offline_draft_kept, event.resId)
        assertEquals(HisnFeedback.Severity.WARNING, event.severity)
        assertEquals(false, pusherCalled)
        val retained = vm.pendingRemoteAiPatchForTest()
        assertNotNull(retained)
        assertEquals("ward-1", retained?.wardId)
        assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM, retained?.updatedProtectionLevel)
        assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, retained?.updatedSensitivity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cross ward result is ignored and switching ward clears pending draft`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, wardId = "ward-A")
        var pusherCalled = false
        vm.remoteAiPatchPusher = { _, _, _, _ ->
            pusherCalled = true
            AiPolicyMergeOutcome.Offline
        }

        // Mismatched ward result must be rejected
        vm.updateScreenAiSettingsFromSheet(
            enabled = false,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
            targetWardIdOverride = "ward-B"
        )
        assertEquals(false, pusherCalled)
        assertTrue(vm.uiState.value.isScreenAiEnabledGlobally)
        assertNull(vm.pendingRemoteAiPatchForTest())

        // Queue draft for ward-A, then switch to ward-B -> draft must not leak
        vm.isOnlineNowProvider = { false }
        vm.updateScreenAiSettingsFromSheet(
            enabled = true,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            targetWardIdOverride = "ward-A"
        )
        assertNotNull(vm.pendingRemoteAiPatchForTest())
        vm.initialize("ward-B", "Ward Two")
        assertNull(vm.pendingRemoteAiPatchForTest())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `legacy result omitting protectionLevel does not reset existing level`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                initialPolicy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                version = 3L
            )
        )
        var capturedRequest: RemoteAiPolicyPatchRequest? = null
        vm.remoteAiPatchPusher = { request, _, _, _ ->
            capturedRequest = request
            AiPolicyMergeOutcome.Merged(
                policy = DevicePolicyBundle.defaultPolicy().copy(
                    isScreenAiEnabledGlobally = true,
                    screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                    screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                    version = 4L
                ),
                changedFields = setOf(RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY),
                savedVersion = 4L,
                wardAckConfirmed = false
            )
        }

        // protectionLevel = null simulates an older sheet/caller omitting the field
        vm.updateScreenAiSettingsFromSheet(
            enabled = true,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            protectionLevel = null,
            targetWardIdOverride = "ward-1"
        )

        assertNotNull(capturedRequest)
        assertNull(capturedRequest?.updatedProtectionLevel)
        assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, capturedRequest?.updatedSensitivity)
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            vm.uiState.value.currentPolicy.screenAiProtectionLevel
        )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `unconfirmed ward acknowledgment shows unconfirmed feedback instead of applied`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, acknowledgedVersion = 5L)
        vm.remoteAiPatchPusher = { _, _, _, _ ->
            AiPolicyMergeOutcome.Merged(
                policy = DevicePolicyBundle.defaultPolicy().copy(
                    isScreenAiEnabledGlobally = true,
                    screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                    screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                    version = 6L
                ),
                changedFields = setOf(RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL),
                savedVersion = 6L,
                wardAckConfirmed = false
            )
        }

        vm.updateScreenAiSettingsFromSheet(
            enabled = true,
            sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            targetWardIdOverride = "ward-1"
        )

        val event = vm.events.first() as GuardianControlEvent.ShowFeedbackRes
        assertEquals(R.string.guardian_ai_sheet_saved_unconfirmed, event.resId)
        assertEquals(HisnFeedback.Severity.SUCCESS, event.severity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `saving unrelated sensitivity on ward with unsupported future level succeeds without overwriting level`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                initialPolicy = DevicePolicyBundle.defaultPolicy().copy(
                    isScreenAiEnabledGlobally = true,
                    screenAiProtectionLevel = "FUTURE_V9",
                    screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                    version = 7L
                )
            )
            var capturedRequest: RemoteAiPolicyPatchRequest? = null
            vm.remoteAiPatchPusher = { request, _, _, _ ->
                capturedRequest = request
                AiPolicyMergeOutcome.Merged(
                    policy = DevicePolicyBundle.defaultPolicy().copy(
                        isScreenAiEnabledGlobally = true,
                        screenAiProtectionLevel = "FUTURE_V9",
                        screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                        version = 8L
                    ),
                    changedFields = setOf(RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY),
                    savedVersion = 8L,
                    wardAckConfirmed = true
                )
            }

            vm.updateScreenAiSettingsFromSheet(
                enabled = true,
                sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                protectionLevel = "FUTURE_V9",
                targetWardIdOverride = "ward-1"
            )

            assertNotNull(capturedRequest)
            assertNull(capturedRequest?.updatedProtectionLevel)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, capturedRequest?.updatedSensitivity)
            assertEquals("FUTURE_V9", vm.uiState.value.currentPolicy.screenAiProtectionLevel)
            val event = vm.events.first() as GuardianControlEvent.ShowFeedbackRes
            assertEquals(R.string.guardian_ai_sheet_saved_applied, event.resId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `invalid sensitivity wire input is rejected with invalid input error`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            var pusherCalled = false
            vm.remoteAiPatchPusher = { _, _, _, _ ->
                pusherCalled = true
                AiPolicyMergeOutcome.Error("should_not_be_called")
            }

            vm.updateScreenAiSettingsFromSheet(
                enabled = true,
                sensitivity = "EXTREME_INVALID",
                protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                targetWardIdOverride = "ward-1"
            )

            assertFalse(pusherCalled)
            val event = vm.events.first() as GuardianControlEvent.ShowFeedbackRes
            assertEquals(R.string.guardian_ai_sheet_invalid_input, event.resId)
            assertEquals(HisnFeedback.Severity.ERROR, event.severity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `queued sheet result preserves conflict detection baseline and unsupported future level on replay`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.setStateForTest(
                GuardianControlUiState(
                    wardId = "ward-1",
                    wardName = "Ward One",
                    isLoading = true,
                    isSaving = false,
                    initialPolicySnapshot = null
                )
            )
            var capturedRequest: RemoteAiPolicyPatchRequest? = null
            vm.remoteAiPatchPusher = { request, _, _, _ ->
                capturedRequest = request
                AiPolicyMergeOutcome.Merged(
                    policy = DevicePolicyBundle.defaultPolicy().copy(
                        isScreenAiEnabledGlobally = true,
                        screenAiProtectionLevel = "FUTURE_V9",
                        screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                        version = 8L
                    ),
                    changedFields = setOf(RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY),
                    savedVersion = 8L,
                    wardAckConfirmed = true
                )
            }

            vm.updateScreenAiSettingsFromSheet(
                enabled = true,
                sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                protectionLevel = "FUTURE_V9",
                targetWardIdOverride = "ward-1"
            )

            // Must queue sheet inputs instead of synthesizing a null-baseline patch request
            assertNull(capturedRequest)
            assertNull(vm.pendingRemoteAiPatchForTest())
            assertTrue(vm.hasQueuedSheetAiResultForTest())

            val loadedBaseline = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true,
                screenAiProtectionLevel = "FUTURE_V9",
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                version = 7L
            )
            vm.setStateForTest(
                GuardianControlUiState(
                    wardId = "ward-1",
                    wardName = "Ward One",
                    isLoading = false,
                    isSaving = false,
                    currentPolicy = loadedBaseline,
                    initialPolicySnapshot = loadedBaseline.copy(),
                    isScreenAiEnabledGlobally = loadedBaseline.isScreenAiEnabledGlobally,
                    version = loadedBaseline.version
                )
            )

            vm.drainPendingAiChangesAfterLoad(
                activeWardId = "ward-1",
                baseline = loadedBaseline,
                isAccessDenied = false
            )

            assertFalse(vm.hasQueuedSheetAiResultForTest())
            val req = capturedRequest
            assertNotNull(req)
            assertEquals(true, req?.baseEnabled)
            assertEquals("FUTURE_V9", req?.baseProtectionLevel)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED, req?.baseSensitivity)
            assertNull(req?.updatedProtectionLevel)
            assertEquals(DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET, req?.updatedSensitivity)
            assertEquals("FUTURE_V9", vm.uiState.value.currentPolicy.screenAiProtectionLevel)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `missing baseline emits save failed error instead of silently dropping save`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            var pusherCalled = false
            vm.remoteAiPatchPusher = { _, _, _, _ ->
                pusherCalled = true
                AiPolicyMergeOutcome.Error("should_not_be_called")
            }
            vm.setStateForTest(
                GuardianControlUiState(
                    wardId = "ward-1",
                    wardName = "Ward One",
                    isLoading = false,
                    isSaving = false,
                    isOffline = true,
                    initialPolicySnapshot = null
                )
            )

            vm.updateScreenAiSettingsFromSheet(
                enabled = true,
                sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
                protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                targetWardIdOverride = "ward-1"
            )

            assertFalse(pusherCalled)
            val event = vm.events.first() as GuardianControlEvent.ShowFeedbackRes
            assertEquals(R.string.toast_guardian_policy_save_failed, event.resId)
            assertEquals(HisnFeedback.Severity.ERROR, event.severity)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cross ward switch during in flight push does not overwrite new ward state`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val policyA = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = false,
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                version = 5L
            )
            val policyB = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = false,
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
                version = 20L
            )
            val vm = createViewModel(scope, wardId = "ward-A", initialPolicy = policyA)
            val pushDeferred = CompletableDeferred<AiPolicyMergeOutcome>()
            vm.remoteAiPatchPusher = { _, _, _, _ -> pushDeferred.await() }

            vm.updateScreenAiSettingsFromSheet(
                enabled = true,
                sensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
                protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                targetWardIdOverride = "ward-A"
            )
            assertTrue(vm.uiState.value.isSaving)

            // Switch active UI state to ward-B before ward-A's in-flight push returns
            vm.setStateForTest(
                GuardianControlUiState(
                    wardId = "ward-B",
                    wardName = "Ward Two",
                    isLoading = false,
                    isSaving = false,
                    currentPolicy = policyB,
                    initialPolicySnapshot = policyB.copy(),
                    isScreenAiEnabledGlobally = policyB.isScreenAiEnabledGlobally,
                    version = policyB.version
                )
            )

            pushDeferred.complete(
                AiPolicyMergeOutcome.Merged(
                    policy = policyA.copy(
                        isScreenAiEnabledGlobally = true,
                        screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
                        screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
                        version = 6L
                    ),
                    changedFields = setOf(
                        RemoteAiPolicyPatchRequest.FIELD_ENABLED,
                        RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL,
                        RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY
                    ),
                    savedVersion = 6L,
                    wardAckConfirmed = true
                )
            )

            assertEquals("ward-B", vm.uiState.value.wardId)
            assertEquals(policyB, vm.uiState.value.currentPolicy)
            assertEquals(20L, vm.uiState.value.version)
            assertFalse(vm.uiState.value.isScreenAiEnabledGlobally)
            assertNull(withTimeoutOrNull(50L) { vm.events.first() })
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
    fun r12_partialProtectionLevelEdit_preservesNewerRemoteEnabledAndSensitivity() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val latestServerPolicy = DevicePolicyBundle.defaultPolicy().copy(
                isScreenAiEnabledGlobally = true, // Enabled concurrently on ward/server
                screenAiProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED,
                screenAiSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT, // Changed concurrently
                version = 12L
            )
            val vm = createViewModel(scope, wardId = "ward-1", initialPolicy = latestServerPolicy)
            var captured: RemoteAiPolicyPatchRequest? = null
            vm.remoteAiPatchPusher = { req, _, _, _ ->
                captured = req
                AiPolicyMergeOutcome.Merged(
                    policy = latestServerPolicy.copy(
                        screenAiProtectionLevel = req.updatedProtectionLevel ?: latestServerPolicy.screenAiProtectionLevel,
                        version = 13L
                    ),
                    changedFields = req.modifiedFields(),
                    savedVersion = 13L,
                    wardAckConfirmed = true
                )
            }

            // Guardian only modified protection level from stale open-time draft (baseEnabled=false, baseSens=BALANCED).
            vm.updateScreenAiSettingsFromSheet(
                enabled = null,
                sensitivity = null,
                protectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
                targetWardIdOverride = "ward-1",
                baseEnabledOverride = false,
                baseSensitivityOverride = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
                baseProtectionLevelOverride = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_BALANCED
            )

            val req = captured
            assertNotNull(req)
            assertNull("Unmodified enabled must NOT be sent in patch", req?.updatedEnabled)
            assertNull("Unmodified sensitivity must NOT be sent in patch", req?.updatedSensitivity)
            assertEquals(DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT, req?.updatedProtectionLevel)
            assertTrue("Newer remote enabled=true must remain intact", vm.uiState.value.currentPolicy.isScreenAiEnabledGlobally)
            assertEquals(
                "Newer remote sensitivity=STRICT must remain intact",
                DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
                vm.uiState.value.currentPolicy.screenAiSensitivity
            )
        } finally {
            scope.cancel()
        }
    }
}
