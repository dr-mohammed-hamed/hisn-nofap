package com.drmohammed.antiporn.plus.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.drmohammed.antiporn.plus.data.PlusApiClient
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.data.PlusEntitlementStore
import com.drmohammed.antiporn.plus.data.PlusInstallIdProvider
import com.drmohammed.antiporn.plus.data.PlusKeyValueStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.domain.PlusIconSwitcher
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusFontId
import com.drmohammed.antiporn.plus.model.PlusHeroStyleId
import com.drmohammed.antiporn.plus.model.PlusIconId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import com.drmohammed.antiporn.plus.model.PlusWaqfaStyleId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class PlusCustomizationViewModelTest {

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeKeyValueStore : PlusKeyValueStore {
        private val strings = mutableMapOf<String, String>()
        private val booleans = mutableMapOf<String, Boolean>()
        private val longs = mutableMapOf<String, Long>()
        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String?) {
            if (value == null) strings.remove(key) else strings[key] = value
        }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
        override fun putLong(key: String, value: Long) { longs[key] = value }
    }

    private class FakeApplication : Application() {
        private val prefsMap = mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            prefsMap.getOrPut(name ?: "default") { InMemoryPrefs() }
    }

    private suspend fun createEntitlementManager(app: Application, active: Boolean): PlusEntitlementManager {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        val installId = "dev_closet_test_0001"
        val nowMs = 1_700_000_000_000L
        val store = PlusEntitlementStore(
            kvStore = FakeKeyValueStore(),
            localInstallIdProvider = { installId },
            nowMsProvider = { nowMs },
            publicKeyB64Provider = { pubB64 }
        )
        if (active) {
            val expMs = nowMs + 90L * 86_400_000L
            val payloadJson =
                """{"v":1,"tier":"plus","sub":"$installId","lid":"lic_1","plan":"quarterly_150","iat":$nowMs,"exp":$expMs,"epoch":1}"""
            val payloadB64Url = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
            val sigBytes = Signature.getInstance("Ed25519").apply {
                initSign(kp.private)
                update(payloadB64Url.toByteArray(Charsets.UTF_8))
            }.sign()
            store.saveVerifiedToken("$payloadB64Url.${Base64.getUrlEncoder().withoutPadding().encodeToString(sigBytes)}")
        }
        val installProvider = PlusInstallIdProvider(app)
        return PlusEntitlementManager(
            entitlementStore = store,
            apiClient = PlusApiClient(installProvider),
            installIdProvider = installProvider,
            nowMsProvider = { nowMs }
        )
    }

    private fun withScopedVm(
        active: Boolean,
        block: suspend (PlusCustomizationViewModel, PlusAppearanceStore, CoroutineScope) -> Unit
    ) = runBlocking {
        val app = FakeApplication()
        val appearanceStore = PlusAppearanceStore(app)
        val entitlementManager = createEntitlementManager(app, active)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        PlusCustomizationViewModel.testScopeOverride = scope
        try {
            val vm = PlusCustomizationViewModel(
                application = app,
                appearanceStore = appearanceStore,
                entitlementManager = entitlementManager,
                iconSwitcher = PlusIconSwitcher(app)
            )
            block(vm, appearanceStore, scope)
        } finally {
            PlusCustomizationViewModel.testScopeOverride = null
            scope.cancel()
        }
    }

    @Test
    fun themeFontBackdrop_previewOnlyUntilApplyClicked() = withScopedVm(active = true) { vm, store, scope ->
        val receivedEvents = mutableListOf<PlusCustomizationEvent>()
        val recreateReceived = CompletableDeferred<PlusCustomizationEvent.RecreateForAppearance>()
        val collector = scope.launch(Dispatchers.Unconfined) {
            vm.events.collect { event ->
                receivedEvents.add(event)
                if (event is PlusCustomizationEvent.RecreateForAppearance && !recreateReceived.isCompleted) {
                    recreateReceived.complete(event)
                }
            }
        }

        vm.onThemePreviewed(PlusThemeId.DEEP_SAPPHIRE)
        vm.onFontSelected(PlusFontId.CAIRO)
        vm.onBackdropStyleSelected(PlusBackdropStyleId.SHARP)
        vm.onHeroPledgePreviewChanged("  ثبات ويقين  ")

        assertEquals(PlusThemeId.DEEP_SAPPHIRE, vm.uiState.value.previewThemeId)
        assertEquals(PlusFontId.CAIRO, vm.uiState.value.previewFontId)
        assertEquals(PlusBackdropStyleId.SHARP, vm.uiState.value.previewBackdropStyleId)
        assertEquals("ثبات ويقين", vm.uiState.value.previewHeroCustomPledge)
        assertEquals(PlusThemeId.DEFAULT_EMERALD, vm.uiState.value.savedPrefs.themeId)
        assertEquals(PlusFontId.TAJAWAL, vm.uiState.value.savedPrefs.fontId)
        assertTrue(vm.uiState.value.hasPendingPreviewChanges)
        assertTrue(receivedEvents.isEmpty())

        vm.onApplyPreviewClicked()

        withTimeout(5_000L) { recreateReceived.await() }
        assertEquals(PlusThemeId.DEEP_SAPPHIRE, store.currentPrefs().themeId)
        assertEquals(PlusFontId.CAIRO, store.currentPrefs().fontId)
        assertEquals(PlusBackdropStyleId.SHARP, store.currentPrefs().backdropStyleId)
        assertFalse(vm.uiState.value.hasPendingPreviewChanges)
        collector.cancel()
    }

    @Test
    fun freeUser_applyOpensPaywall_andBundleRestoreIsIdempotent() = withScopedVm(active = false) { vm, _, scope ->
        val openPaywall = CompletableDeferred<Unit>()
        val collector = scope.launch(Dispatchers.Unconfined) {
            vm.events.collect { event ->
                if (event is PlusCustomizationEvent.OpenPaywall && !openPaywall.isCompleted) {
                    openPaywall.complete(Unit)
                }
            }
        }

        vm.restoreFromBundleIfNeeded(
            PlusThemeId.MIDNIGHT_AMOLED,
            PlusFontId.AMIRI,
            PlusBackdropStyleId.OFF,
            PlusIconId.PLUS_GOLD,
            PlusHeroStyleId.GEOMETRIC,
            PlusWaqfaStyleId.DAWN_CALM
        )
        vm.restoreFromBundleIfNeeded(
            PlusThemeId.WARM_PARCHMENT,
            PlusFontId.CAIRO,
            PlusBackdropStyleId.SHARP,
            PlusIconId.DEFAULT,
            PlusHeroStyleId.CLASSIC,
            PlusWaqfaStyleId.CLASSIC
        )

        assertEquals(PlusThemeId.MIDNIGHT_AMOLED, vm.uiState.value.previewThemeId)
        assertEquals(PlusFontId.AMIRI, vm.uiState.value.previewFontId)
        assertEquals(PlusBackdropStyleId.OFF, vm.uiState.value.previewBackdropStyleId)

        vm.onApplyPreviewClicked()
        withTimeout(5_000L) { openPaywall.await() }
        collector.cancel()
    }

    @Test
    fun rapidAppLockToggleAndTimeoutChange_persistBothWithoutCancelling() = withScopedVm(active = true) { vm, store, scope ->
        val feedbackReceived = CompletableDeferred<Int>()
        val collector = scope.launch(Dispatchers.Unconfined) {
            vm.events.collect { event ->
                if (event is PlusCustomizationEvent.ShowFeedback && !feedbackReceived.isCompleted) {
                    feedbackReceived.complete(event.messageRes)
                }
            }
        }

        vm.onToggleAppBiometricLock(true)
        vm.onAppLockTimeoutSelected(com.drmohammed.antiporn.plus.model.PlusAppLockTimeout.IMMEDIATE)

        withTimeout(5_000L) {
            store.prefsFlow.first {
                it.appBiometricLockEnabled &&
                    it.appBiometricLockTimeout == com.drmohammed.antiporn.plus.model.PlusAppLockTimeout.IMMEDIATE
            }
        }
        withTimeout(5_000L) { feedbackReceived.await() }
        assertTrue(store.currentPrefs().appBiometricLockEnabled)
        assertEquals(
            com.drmohammed.antiporn.plus.model.PlusAppLockTimeout.IMMEDIATE,
            store.currentPrefs().appBiometricLockTimeout
        )
        collector.cancel()
    }
}
