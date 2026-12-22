package com.drmohammed.antiporn.ui.control.gate.ui

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SelfControlOptionLockHelperTest {

    private lateinit var store: SelfControlLockStore
    private var nowTrustedMs = 1_750_000_000_000L
    private var nowElapsedMs = 50_000L

    private data class PendingUnlockRequest(
        val requestKey: String,
        val targetId: String,
        val section: SelfControlSection,
        val onResult: (SelfControlGuard.UnlockResult) -> Unit
    )

    private class FakeGuardDriver(private val store: SelfControlLockStore) {
        val activeRequests = linkedMapOf<String, PendingUnlockRequest>()
        val launchedRequestKeys = mutableListOf<String>()
        val exportedFlowPayloads = mutableMapOf<String, String>()

        fun requestUnlock(
            requestKey: String,
            targetId: String,
            section: SelfControlSection,
            onResult: (SelfControlGuard.UnlockResult) -> Unit
        ) {
            launchedRequestKeys.add(requestKey)
            activeRequests[requestKey] = PendingUnlockRequest(requestKey, targetId, section, onResult)
            exportedFlowPayloads[requestKey] = "flow:$requestKey:$targetId"
        }

        fun exportPendingFlow(requestKey: String): Any? = exportedFlowPayloads[requestKey]

        fun reattachPendingUnlock(
            requestKey: String,
            savedPendingFlow: Any?,
            onResult: (SelfControlGuard.UnlockResult) -> Unit
        ) {
            val token = savedPendingFlow as? String ?: return
            val parts = token.split(":")
            val targetId = parts.drop(2).joinToString(":")
            activeRequests[requestKey] = PendingUnlockRequest(
                requestKey = requestKey,
                targetId = targetId,
                section = SelfControlSection.WEB_FILTER,
                onResult = onResult
            )
            exportedFlowPayloads[requestKey] = token
        }

        fun resolve(requestKey: String, granted: Boolean) {
            val req = requireNotNull(activeRequests.remove(requestKey)) {
                "No active unlock request for key=$requestKey"
            }
            exportedFlowPayloads.remove(requestKey)
            if (granted) {
                store.grantVerifiedTargetAccess(req.targetId, setOf(SelfControlLockType.QR_CODE))
            }
            req.onResult(SelfControlGuard.UnlockResult(granted = granted))
        }
    }

    private class InMemoryPendingStateStore : SelfControlOptionLockHelper.PendingStateStore {
        private val map = linkedMapOf<String, Any>()

        override fun putFlow(key: String, value: Any) {
            map[key] = value
        }

        override fun getFlow(key: String): Any? = map[key]

        override fun putString(key: String, value: String) {
            map[key] = value
        }

        override fun getString(key: String): String? = map[key] as? String

        override fun putStringList(key: String, value: List<String>) {
            map[key] = value.toList()
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringList(key: String): List<String>? = map[key] as? List<String>

        override fun keys(): Set<String> = map.keys.toSet()
    }

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { nowElapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { nowTrustedMs }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { true },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
    }

    private fun createHelper(
        driver: FakeGuardDriver,
        policyProvider: () -> DevicePolicyBundle? = { null }
    ): SelfControlOptionLockHelper =
        SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            policyProvider = policyProvider
        )

    @Test
    fun unlockingOptionTarget_consumesOnlyVerifiedTargetAccessAndPreservesPageGrant() {
        val driver = FakeGuardDriver(store)
        val helper = createHelper(driver)

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))

        // Establish an active page-level verified grant (e.g., user unlocked page:web_filter)
        store.grantVerifiedAccessWindow(
            section = SelfControlSection.WEB_FILTER,
            durationMs = 60_000L,
            satisfiedLockTypes = setOf(SelfControlLockType.QR_CODE)
        )
        assertTrue(store.beginVerifiedActivitySession(SelfControlSection.WEB_FILTER))
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))

        // 1. Single option unlock: consumes WEB_DNS target access, preserves page grant
        var singleAllowed = 0
        helper.interceptWeakeningAction(
            targetId = LockTargetIds.WEB_DNS,
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_dns"
        ) { singleAllowed++ }

        driver.resolve("req_dns", granted = true)
        assertEquals(1, singleAllowed)
        assertFalse(
            "Target grant must be consumed immediately after option action completes",
            store.consumeVerifiedTargetAccess(LockTargetIds.WEB_DNS)
        )
        assertTrue(
            "Active page-level verifiedGrant must NOT be revoked when unlocking an option ([C-02])",
            store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER)
        )

        // 2. Multi-target save chain: consumes all option target grants, still preserves page grant
        var chainAllowed = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_save"
        ) { chainAllowed++ }

        driver.resolve("req_save_step_0", granted = true)
        driver.resolve("req_save_step_1", granted = true)
        assertEquals(1, chainAllowed)
        assertFalse(store.consumeVerifiedTargetAccess(LockTargetIds.WEB_DNS))
        assertFalse(store.consumeVerifiedTargetAccess(LockTargetIds.WEB_SITE_RULES))
        assertTrue(
            "Active page-level verifiedGrant must remain intact after multi-option save chain ([C-02])",
            store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER)
        )

        // 3. Denied option unlock also preserves active page grant
        helper.interceptWeakeningAction(
            targetId = LockTargetIds.WEB_DNS,
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_dns_denied"
        ) { singleAllowed++ }
        driver.resolve("req_dns_denied", granted = false)
        assertEquals(1, singleAllowed)
        assertTrue(store.hasVerifiedAccessWindow(SelfControlSection.WEB_FILTER))
    }

    @Test
    fun duplicateInterceptSaveWithWeakeningDiff_doesNotStackSecondChainWhileActive() {
        val driver = FakeGuardDriver(store)
        val helper = createHelper(driver)

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))

        var saveCount = 0
        val targets = linkedSetOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES)

        helper.interceptSaveWithWeakeningDiff(targets, SelfControlSection.WEB_FILTER, "req_save_web") { saveCount++ }
        // Rapid duplicate taps while step 0 is active must be ignored ([M-01])
        helper.interceptSaveWithWeakeningDiff(targets, SelfControlSection.WEB_FILTER, "req_save_web") { saveCount++ }
        helper.interceptSaveWithWeakeningDiff(targets, SelfControlSection.WEB_FILTER, "req_save_web") { saveCount++ }

        assertEquals(listOf("req_save_web_step_0"), driver.launchedRequestKeys)

        // Advance to step 1 and tap again -> still ignored
        driver.resolve("req_save_web_step_0", granted = true)
        helper.interceptSaveWithWeakeningDiff(targets, SelfControlSection.WEB_FILTER, "req_save_web") { saveCount++ }
        assertEquals(listOf("req_save_web_step_0", "req_save_web_step_1"), driver.launchedRequestKeys)

        // Complete step 1 -> callback executes exactly once and clears pending chain
        driver.resolve("req_save_web_step_1", granted = true)
        assertEquals(1, saveCount)

        // Subsequent tap after completion is allowed to start a fresh chain
        helper.interceptSaveWithWeakeningDiff(targets, SelfControlSection.WEB_FILTER, "req_save_web") { saveCount++ }
        assertEquals(3, driver.launchedRequestKeys.size)
        assertEquals("req_save_web_step_0", driver.launchedRequestKeys.last())
    }

    @Test
    fun exportAndReattachPendingUnlocks_preservesDurableSingleAndChainHandlersAcrossRecreation() {
        val driver = FakeGuardDriver(store)
        val helperBeforeRecreation = createHelper(driver)

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))

        // Start both a single unlock and a 2-step save chain on the initial helper
        var staleSingleCalls = 0
        var staleChainCalls = 0
        helperBeforeRecreation.interceptWeakeningAction(
            targetId = LockTargetIds.WEB_DNS,
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_single_dns"
        ) { staleSingleCalls++ }

        helperBeforeRecreation.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_save_chain"
        ) { staleChainCalls++ }

        // Export state as if onSaveInstanceState ran during configuration change
        val savedState = InMemoryPendingStateStore()
        helperBeforeRecreation.exportPendingUnlocksTo(savedState)

        // Simulate Activity recreation: fresh helper with durable handlers registered before reattach
        val helperAfterRecreation = createHelper(driver)
        var recreatedSingleCalls = 0
        var recreatedChainCalls = 0
        helperAfterRecreation.registerSingleUnlockHandler(
            requestKey = "req_single_dns",
            targetId = LockTargetIds.WEB_DNS
        ) { recreatedSingleCalls++ }
        helperAfterRecreation.registerSaveChainHandler(
            requestKey = "req_save_chain",
            section = SelfControlSection.WEB_FILTER
        ) { recreatedChainCalls++ }

        helperAfterRecreation.reattachPendingUnlocksFrom(savedState)

        // Completing the reattached single unlock must invoke the recreated durable handler ([C-10])
        driver.resolve("req_single_dns", granted = true)
        assertEquals(0, staleSingleCalls)
        assertEquals(1, recreatedSingleCalls)
        assertFalse(store.consumeVerifiedTargetAccess(LockTargetIds.WEB_DNS))

        // Completing the reattached chain step 0 advances to step 1 and invokes the recreated chain handler
        driver.resolve("req_save_chain_step_0", granted = true)
        assertTrue(driver.activeRequests.containsKey("req_save_chain_step_1"))
        driver.resolve("req_save_chain_step_1", granted = true)
        assertEquals(0, staleChainCalls)
        assertEquals(1, recreatedChainCalls)
        assertFalse(store.consumeVerifiedTargetAccess(LockTargetIds.WEB_DNS))
        assertFalse(store.consumeVerifiedTargetAccess(LockTargetIds.WEB_SITE_RULES))
    }

    @Test
    fun remoteOnlyGuardianLockedTarget_isInterceptedEvenWithEmptyLocalRule() {
        val driver = FakeGuardDriver(store)
        val remotePolicy = DevicePolicyBundle(
            isSupervised = true,
            guardianLockedTargets = mapOf(
                LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
                LockTargetIds.WEB_FORCE_GOOGLE to GuardianTargetLockMode.HARD_LOCKED.wireValue
            )
        )
        val helper = createHelper(driver) { remotePolicy }

        var singleAllowed = 0
        helper.interceptWeakeningAction(
            targetId = LockTargetIds.WEB_INCOGNITO,
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_guardian_single"
        ) { singleAllowed++ }
        assertEquals(0, singleAllowed)
        assertEquals(listOf("req_guardian_single"), driver.launchedRequestKeys)

        var chainAllowed = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_BLOCK_ADS, LockTargetIds.WEB_FORCE_GOOGLE),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_guardian_save"
        ) { chainAllowed++ }
        assertEquals(0, chainAllowed)
        assertEquals(listOf("req_guardian_single", "req_guardian_save_step_0"), driver.launchedRequestKeys)
        assertEquals(LockTargetIds.WEB_FORCE_GOOGLE, driver.activeRequests["req_guardian_save_step_0"]?.targetId)
    }
}
