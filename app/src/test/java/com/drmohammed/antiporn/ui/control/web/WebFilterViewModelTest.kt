package com.drmohammed.antiporn.ui.control.web

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.DnsFilteringValidator
import com.drmohammed.antiporn.curfew.WebFilterCapabilityResult
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFilterViewModelTest {

    private fun createViewModel(
        scope: CoroutineScope,
        validateDnsHost: (String) -> DnsFilteringValidator.ValidationResult = { DnsFilteringValidator.ValidationResult.Valid },
        isKnownFamilyPreset: (String) -> Boolean = { DnsFilteringValidator.isKnownFamilyPreset(it) },
        evaluateCapability: (android.content.Context, String, String, Boolean) -> WebFilterCapabilityResult = { _, _, _, _ -> WebFilterCapabilityResult.Allowed },
        canAccessSelfControl: (android.content.Context) -> Boolean = { true },
        isUnaffiliatedBlocked: (android.content.Context) -> Boolean = { false },
        canWriteSecure: (android.content.Context) -> Boolean = { false }
    ): WebFilterViewModel {
        val app = FakeApplication()
        val policyDao = FakeDevicePolicyDao()
        val partnerDao = FakePartnerDao()
        val policyRepo = PolicyRepository(
            context = app,
            policyDao = policyDao,
            partnerDao = partnerDao
        )
        val accRepo = AccountabilityRepository(
            context = app,
            partnerDao = partnerDao,
            policyDao = policyDao
        )
        return WebFilterViewModel(
            application = app,
            policyRepository = policyRepo,
            accountabilityRepository = accRepo
        ).apply {
            this.ioDispatcher = Dispatchers.Unconfined
            this.validateDnsHost = validateDnsHost
            this.isKnownFamilyPreset = isKnownFamilyPreset
            this.evaluateCapability = evaluateCapability
            this.canAccessSelfControl = canAccessSelfControl
            this.isUnaffiliatedBlockedProvider = isUnaffiliatedBlocked
            this.canWriteSecureSettingsProvider = canWriteSecure
            this.coroutineScopeOverride = scope
        }
    }

    @Test
    fun `initialize is idempotent and returns true only on first call`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            val first = DevicePolicyBundle.defaultPolicy().copy(dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST)
            val second = DevicePolicyBundle.defaultPolicy().copy(dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST)

            assertTrue(vm.initialize(isRemote = false, wardId = "", initialPolicy = first))
            assertFalse(vm.initialize(isRemote = true, wardId = "w1", initialPolicy = second))
            assertEquals(DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST, vm.uiState.value.dnsHost)
            assertFalse(vm.uiState.value.isRemote)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `saveChanges emits EmptyWhitelistError when whitelist mode has no allowed urls`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.setWhitelistOnlyMode(true)
            vm.saveChanges()

            val event = vm.events.first()
            assertTrue(event is WebFilterUiEvent.EmptyWhitelistError)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun saveChanges_whitelistModeWithEmptyList_blocksSaveAndEmitsWarning() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var saveCalled = false
            val vm = createViewModel(scope).apply {
                selfPolicyPatchSaver = { patch ->
                    saveCalled = true
                    patch(DevicePolicyBundle.defaultPolicy())
                }
            }
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.setWhitelistOnlyMode(true)
            vm.saveChanges()

            val event = vm.events.first()
            assertTrue(event is WebFilterUiEvent.EmptyWhitelistError)
            assertFalse(saveCalled)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun uiState_adguardOrControlD_exposesDnsAdblockBadge() {
        assertTrue(WebFilterUiState(dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST).showDnsAdblockBadge)
        assertTrue(WebFilterUiState(dnsHost = DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST).showDnsAdblockBadge)
        assertTrue(WebFilterUiState(dnsHost = DevicePolicyBundle.CONTROLD_FAMILY_DNS_HOST).showDnsAdblockBadge)
        assertTrue(WebFilterUiState(dnsHost = "dns-family.adguard.com").showDnsAdblockBadge)
        assertTrue(WebFilterUiState(dnsHost = "family.adguard-dns.com.").showDnsAdblockBadge)
        assertFalse(WebFilterUiState(dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST).showDnsAdblockBadge)
        assertFalse(WebFilterUiState(dnsHost = DevicePolicyBundle.CLEANBROWSING_FAMILY_DNS_HOST).showDnsAdblockBadge)
        assertFalse(WebFilterUiState(dnsHost = "custom.example.org").showDnsAdblockBadge)
    }

    @Test
    fun `setWhitelistOnlyMode with promptIfEmpty emits OpenAllowedRulesForStudyMode when allowedUrls is empty`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.setWhitelistOnlyMode(true, promptIfEmpty = true)

            val event = vm.events.first()
            assertTrue(event is WebFilterUiEvent.OpenAllowedRulesForStudyMode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `toggleAdvancedExpanded flips isAdvancedExpanded state`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            assertFalse(vm.uiState.value.isAdvancedExpanded)
            vm.toggleAdvancedExpanded()
            assertTrue(vm.uiState.value.isAdvancedExpanded)
            vm.toggleAdvancedExpanded()
            assertFalse(vm.uiState.value.isAdvancedExpanded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `saveChanges emits InvalidDnsHostFormat for malformed custom host`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope)
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.updateDnsHost("..bad..host")
            vm.saveChanges()

            val event = vm.events.first()
            assertTrue(event is WebFilterUiEvent.InvalidDnsHostFormat)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `saveChanges emits SaveFailed when self-control access gate denies access`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope, canAccessSelfControl = { false })
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.setIncognitoBlocked(false)
            vm.saveChanges()

            val event = vm.events.first()
            assertEquals(WebFilterUiEvent.SaveFailed(isRemote = false), event)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `saveChanges skips probe for validated custom host and emits CapabilityBlocked when blocked`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var probeCalls = 0
            val vm = createViewModel(
                scope = scope,
                validateDnsHost = {
                    probeCalls++
                    DnsFilteringValidator.ValidationResult.Valid
                },
                evaluateCapability = { _, _, _, _ ->
                    WebFilterCapabilityResult.BlockedLocalFilterByLockedDot("family.cloudflare-dns.com")
                }
            )
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.updateDnsHost("custom.family.dns.org", validated = true)
            vm.setFullSystemFiltering(true)
            vm.saveChanges()

            assertEquals(0, probeCalls)
            val event = vm.events.first()
            assertTrue(event is WebFilterUiEvent.CapabilityBlocked)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `refreshUnaffiliatedStatusAsync catches exceptions without crashing`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(
                scope = scope,
                isUnaffiliatedBlocked = { throw IllegalStateException("binder failure") }
            )
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            vm.refreshUnaffiliatedStatusAsync()
            assertFalse(vm.uiState.value.isUnaffiliatedBlocked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `isLocalVpnFallbackEnabled defaults to false, persists across savedState, and saves into DevicePolicyBundle`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var savedBundle: DevicePolicyBundle? = null
            val vm = createViewModel(scope).apply {
                selfPolicyPatchSaver = { transform ->
                    transform(DevicePolicyBundle.defaultPolicy()).also { savedBundle = it }
                }
            }
            vm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            assertFalse(vm.uiState.value.isLocalVpnFallbackEnabled)

            vm.setLocalVpnFallbackEnabled(true)
            assertTrue(vm.uiState.value.isLocalVpnFallbackEnabled)
            assertTrue(vm.uiState.value.hasUnsavedChanges())

            val savedState = MapSavedStateAccessor()
            vm.writeToSavedState(savedState)

            val restoredVm = createViewModel(scope).apply {
                selfPolicyPatchSaver = { transform ->
                    transform(DevicePolicyBundle.defaultPolicy()).also { savedBundle = it }
                }
            }
            restoredVm.initialize(false, "", DevicePolicyBundle.defaultPolicy())
            restoredVm.restoreFromSavedState(savedState)
            assertTrue(restoredVm.uiState.value.isLocalVpnFallbackEnabled)
            assertTrue(restoredVm.uiState.value.hasUnsavedChanges())

            restoredVm.saveChanges()
            val event = restoredVm.events.first()
            assertTrue(event is WebFilterUiEvent.SaveSuccess)
            assertTrue(savedBundle?.isLocalVpnFallbackEnabled == true)
            assertTrue(restoredVm.uiState.value.initialPolicy.isLocalVpnFallbackEnabled)
            assertFalse(restoredVm.uiState.value.hasUnsavedChanges())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `requiresLocalVpnForAdBlocking skips native presets and requires full system filtering`() {
        assertFalse(
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(
                isAdBlockingEnabled = true,
                dnsHost = DevicePolicyBundle.CONTROLD_NO_ADS_PORN_DNS_HOST,
                isFullSystemFilteringEnabled = true
            )
        )
        assertTrue(
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(
                isAdBlockingEnabled = true,
                dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
                isFullSystemFilteringEnabled = true
            )
        )
        assertFalse(
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(
                isAdBlockingEnabled = true,
                dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
                isFullSystemFilteringEnabled = false
            )
        )
        assertFalse(
            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(
                isAdBlockingEnabled = false,
                dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST,
                isFullSystemFilteringEnabled = true
            )
        )
    }

    @Test
    fun `WebFilterUiState reports LIGHT_PRIVATE_DNS when full system is off and LOCAL_VPN when full system is on`() {
        val fullOffState = WebFilterUiState(
            isAdBlocking = true,
            isFullSystemFiltering = false,
            dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
        )
        assertFalse(fullOffState.isLocalVpnNeeded)
        assertEquals(EngineMode.LIGHT_PRIVATE_DNS, fullOffState.engineMode)

        val fullOnNativeDnsState = WebFilterUiState(
            isAdBlocking = true,
            isFullSystemFiltering = true,
            dnsHost = DevicePolicyBundle.ADGUARD_FAMILY_DNS_HOST
        )
        assertTrue(fullOnNativeDnsState.isLocalVpnNeeded)
        assertEquals(EngineMode.LOCAL_VPN, fullOnNativeDnsState.engineMode)
        assertFalse(fullOnNativeDnsState.needsLocalVpnForAdBlocking)

        val fullOnCloudflareState = fullOnNativeDnsState.copy(dnsHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST)
        assertTrue(fullOnCloudflareState.isLocalVpnNeeded)
        assertEquals(EngineMode.LOCAL_VPN, fullOnCloudflareState.engineMode)
        assertTrue(fullOnCloudflareState.needsLocalVpnForAdBlocking)
    }

    @Test
    fun `saveChanges emits SaveFailed when supervised selfControlWebAllowed is revoked`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val initial = DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                selfControlWebAllowed = true
            )
            val vm = createViewModel(scope).apply {
                selfPolicyPatchSaver = { _ ->
                    initial.copy(selfControlWebAllowed = false)
                }
            }
            vm.initialize(false, "", initial)
            vm.setIncognitoBlocked(false)
            vm.saveChanges()

            val event = vm.events.first()
            assertEquals(WebFilterUiEvent.SaveFailed(isRemote = false), event)
            assertFalse(vm.uiState.value.isSaving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `setForceGoogleSearchEnabled updates state, survives savedState round-trip, and persists`() = runBlocking {
        val initial = DevicePolicyBundle.defaultPolicy().copy(isForceGoogleSearchEnabled = true)
        var persistedBundle: DevicePolicyBundle? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = createViewModel(scope).apply {
                selfPolicyPatchSaver = { patch ->
                    patch(initial).also { persistedBundle = it }
                }
            }
            vm.initialize(false, "", initial)

            vm.setForceGoogleSearchEnabled(false)
            assertFalse(vm.uiState.value.isForceGoogleSearchEnabled)

            val savedState = MapSavedStateAccessor()
            vm.writeToSavedState(savedState)
            vm.setForceGoogleSearchEnabled(true)
            vm.restoreFromSavedState(savedState)
            assertFalse(vm.uiState.value.isForceGoogleSearchEnabled)

            vm.saveChanges()
            assertFalse(requireNotNull(persistedBundle).isForceGoogleSearchEnabled)
        } finally {
            scope.cancel()
        }
    }

    private class MapSavedStateAccessor : WebFilterViewModel.SavedStateAccessor {
        private val map = mutableMapOf<String, Any?>()
        override fun getString(key: String, defaultValue: String): String = (map[key] as? String) ?: defaultValue
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (map[key] as? Boolean) ?: defaultValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringArrayList(key: String): ArrayList<String>? = map[key] as? ArrayList<String>
        override fun putString(key: String, value: String) { map[key] = value }
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun putStringArrayList(key: String, value: ArrayList<String>) { map[key] = value }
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

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            return prefsMap.getOrPut(name ?: "default") { InMemorySharedPreferences() }
        }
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
