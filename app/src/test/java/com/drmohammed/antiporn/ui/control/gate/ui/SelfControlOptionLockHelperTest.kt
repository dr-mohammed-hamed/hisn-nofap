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

        fun resolve(requestKey: String, granted: Boolean, exitScreenRequested: Boolean = false) {
            val req = requireNotNull(activeRequests.remove(requestKey)) {
                "No active unlock request for key=$requestKey"
            }
            exportedFlowPayloads.remove(requestKey)
            if (granted) {
                store.grantVerifiedTargetAccess(req.targetId, setOf(SelfControlLockType.QR_CODE))
            }
            req.onResult(
                SelfControlGuard.UnlockResult(
                    granted = granted,
                    exitScreenRequested = exitScreenRequested
                )
            )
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

        override fun putInt(key: String, value: Int) {
            map[key] = value
        }

        override fun getInt(key: String, defaultValue: Int): Int = (map[key] as? Int) ?: defaultValue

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

    @Test
    fun interceptWeakeningAction_invokesOnDeniedOnCancelAndSectionDenied() {
        val driver = FakeGuardDriver(store)
        assertTrue(store.setRuleFor(LockTargetIds.WS_WORDS, TargetLockRule(setOf(SelfControlLockType.DELAYED_UNLOCK))))
        var deniedCount = 0
        var allowedCount = 0
        val helper = createHelper(driver)

        helper.interceptWeakeningAction(
            targetId = LockTargetIds.WS_WORDS,
            section = SelfControlSection.WORD_SHIELD,
            requestKey = "req_ws_remove_cancel",
            onDenied = { deniedCount++ }
        ) { allowedCount++ }
        driver.resolve("req_ws_remove_cancel", granted = false)
        assertEquals(0, allowedCount)
        assertEquals(1, deniedCount)

        val deniedSectionHelper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { false },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            policyProvider = { null }
        )
        deniedSectionHelper.interceptWeakeningAction(
            targetId = LockTargetIds.WS_WORDS,
            section = SelfControlSection.WORD_SHIELD,
            requestKey = "req_ws_remove_section",
            onDenied = { deniedCount++ }
        ) { allowedCount++ }
        assertEquals(0, allowedCount)
        assertEquals(2, deniedCount)

        // Also verify durable denied handler fires when reattached unlock is denied after recreation
        val saved = InMemoryPendingStateStore()
        helper.interceptWeakeningAction(
            targetId = LockTargetIds.WS_WORDS,
            section = SelfControlSection.WORD_SHIELD,
            requestKey = "req_ws_remove_reattach",
            onDenied = { deniedCount++ }
        ) { allowedCount++ }
        helper.exportPendingUnlocksTo(saved)
        val recreatedDriver = FakeGuardDriver(store)
        val recreatedHelper = createHelper(recreatedDriver)
        var recreatedDenied = 0
        recreatedHelper.registerSingleUnlockHandler("req_ws_remove_reattach", LockTargetIds.WS_WORDS) { allowedCount++ }
        recreatedHelper.registerSingleUnlockDeniedHandler("req_ws_remove_reattach") { recreatedDenied++ }
        recreatedHelper.reattachPendingUnlocksFrom(saved)
        recreatedDriver.resolve("req_ws_remove_reattach", granted = false)
        assertEquals(0, allowedCount)
        assertEquals(1, recreatedDenied)
    }

    @Test
    fun resolveUnlockedPresentation_hideWhenUnlocked_hidesCapsuleAndKeepsToolbarVisible() {
        val unlockedHidden = HisnLockPillView.resolveUnlockedPresentation(
            hideWhenUnlocked = true,
            showUnlockedLabel = false,
            isCompactIconOnly = false
        )
        assertFalse(unlockedHidden.isVisible)

        val toolbarUnlocked = HisnLockPillView.resolveUnlockedPresentation(
            hideWhenUnlocked = false,
            showUnlockedLabel = true,
            isCompactIconOnly = false
        )
        assertTrue(toolbarUnlocked.isVisible)
        assertTrue(toolbarUnlocked.showBorder)
        assertEquals(HisnLockPillView.LOCKED_ICON_SIZE_DP, toolbarUnlocked.iconSizeDp)
        assertTrue(toolbarUnlocked.showLabel)
    }

    @Test
    fun resolveUnlockedPresentation_subScreenUnlocked_usesSubtleBorderAndHigherAlphaWithoutLabel() {
        val subScreenUnlocked = HisnLockPillView.resolveUnlockedPresentation(
            hideWhenUnlocked = false,
            showUnlockedLabel = false,
            isCompactIconOnly = false
        )
        assertTrue(subScreenUnlocked.isVisible)
        assertTrue(subScreenUnlocked.showBorder)
        assertEquals(HisnLockPillView.UNLOCKED_ICON_SIZE_DP, subScreenUnlocked.iconSizeDp)
        assertEquals(0.78f, subScreenUnlocked.iconAlpha, 0.001f)
        assertFalse(subScreenUnlocked.showLabel)
    }

    @Test
    fun interceptSaveWithWeakeningDiff_multipleLockedTargets_emitsStepProgressInOrder() {
        val driver = FakeGuardDriver(store)
        val emittedSteps = mutableListOf<Pair<String, String?>>()
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
                emittedSteps.add(targetId to stepBadgeText)
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeTextProvider = { step, total -> "قفل $step من $total" }
        )

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_INCOGNITO, TargetLockRule(setOf(SelfControlLockType.RANDOM_SECRET_CODE))))

        var saveAllowed = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(
                LockTargetIds.WEB_DNS,
                LockTargetIds.WEB_SITE_RULES,
                LockTargetIds.WEB_INCOGNITO
            ),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_save_3"
        ) { saveAllowed++ }

        assertEquals(listOf(LockTargetIds.WEB_DNS to "قفل 1 من 3"), emittedSteps)

        driver.resolve("req_save_3_step_0", granted = true)
        assertEquals(
            listOf(
                LockTargetIds.WEB_DNS to "قفل 1 من 3",
                LockTargetIds.WEB_SITE_RULES to "قفل 2 من 3"
            ),
            emittedSteps
        )

        driver.resolve("req_save_3_step_1", granted = true)
        assertEquals(
            listOf(
                LockTargetIds.WEB_DNS to "قفل 1 من 3",
                LockTargetIds.WEB_SITE_RULES to "قفل 2 من 3",
                LockTargetIds.WEB_INCOGNITO to "قفل 3 من 3"
            ),
            emittedSteps
        )

        driver.resolve("req_save_3_step_2", granted = true)
        assertEquals(1, saveAllowed)
    }

    @Test
    fun interceptSaveWithWeakeningDiff_singleLockedTarget_omitsStepBadge() {
        val driver = FakeGuardDriver(store)
        val emittedSteps = mutableListOf<Pair<String, String?>>()
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
                emittedSteps.add(targetId to stepBadgeText)
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeTextProvider = { step, total -> "قفل $step من $total" }
        )

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))

        var saveAllowed = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_DNS),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_save_1"
        ) { saveAllowed++ }

        assertEquals(listOf(LockTargetIds.WEB_DNS to null), emittedSteps)
        driver.resolve("req_save_1_step_0", granted = true)
        assertEquals(1, saveAllowed)
    }

    @Test
    fun exportAndReattachPendingUnlocks_preservesStepIndexAndTotalSteps() {
        val driver = FakeGuardDriver(store)
        val helperBefore = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, _, onResult ->
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeTextProvider = { step, total -> "قفل $step من $total" }
        )

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))

        helperBefore.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_chain_rot"
        ) {}

        val savedState = InMemoryPendingStateStore()
        helperBefore.exportPendingUnlocksTo(savedState)
        assertEquals(0, savedState.getInt("hisn_opt_lock_chain_step_index_req_chain_rot", -1))

        val emittedAfter = mutableListOf<String?>()
        val helperAfter = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
                emittedAfter.add(stepBadgeText)
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeTextProvider = { step, total -> "قفل $step من $total" }
        )
        var completed = 0
        helperAfter.registerSaveChainHandler("req_chain_rot", SelfControlSection.WEB_FILTER) { completed++ }
        helperAfter.reattachPendingUnlocksFrom(savedState)

        driver.resolve("req_chain_rot_step_0", granted = true)
        assertEquals(listOf("قفل 2 من 2"), emittedAfter)
        driver.resolve("req_chain_rot_step_1", granted = true)
        assertEquals(1, completed)
    }

    @Test
    fun reattachPendingUnlocks_withoutStepSuffix_fallsBackToSavedStepIndex() {
        val driver = FakeGuardDriver(store)
        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_INCOGNITO, TargetLockRule(setOf(SelfControlLockType.RANDOM_SECRET_CODE))))

        val savedState = InMemoryPendingStateStore().apply {
            // Legacy/malformed key without "_step_<idx>" suffix must fall back to KEY_CHAIN_STEP_INDEX_PREFIX
            putFlow("hisn_opt_lock_chain_req_fallback", "flow:req_fallback:${LockTargetIds.WEB_SITE_RULES}")
            putStringList(
                "hisn_opt_lock_chain_targets_req_fallback",
                listOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES, LockTargetIds.WEB_INCOGNITO)
            )
            putString("hisn_opt_lock_chain_section_req_fallback", SelfControlSection.WEB_FILTER.name)
            putInt("hisn_opt_lock_chain_step_index_req_fallback", 1)
        }

        val emittedSteps = mutableListOf<Pair<String, String?>>()
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
                emittedSteps.add(targetId to stepBadgeText)
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeTextProvider = { step, total -> "قفل $step من $total" }
        )
        var completed = 0
        helper.registerSaveChainHandler("req_fallback", SelfControlSection.WEB_FILTER) { completed++ }
        helper.reattachPendingUnlocksFrom(savedState)

        // Resolving the reattached step (index 1 from fallback) must advance directly to index 2 ("قفل 3 من 3")
        driver.resolve("req_fallback", granted = true)
        assertEquals(listOf(LockTargetIds.WEB_INCOGNITO to "قفل 3 من 3"), emittedSteps)
        driver.resolve("req_fallback_step_2", granted = true)
        assertEquals(1, completed)
    }

    @Test
    fun interceptSaveWithWeakeningDiff_includesTargetLabelAndSummary_andCancelStopsSave() {
        val driver = FakeGuardDriver(store)
        val emittedSteps = mutableListOf<Pair<String, String?>>()
        val labels = mapOf(
            LockTargetIds.WEB_DNS to "DNS الآمن",
            LockTargetIds.WEB_SITE_RULES to "قواعد المواقع"
        )
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStep = { requestKey, targetId, section, stepBadgeText, onResult ->
                emittedSteps.add(targetId to stepBadgeText)
                driver.requestUnlock(requestKey, targetId, section, onResult)
            },
            stepBadgeWithTargetProvider = { step, total, targetId, summary ->
                val base = "قفل $step من $total · ${labels[targetId] ?: targetId}"
                if (!summary.isNullOrBlank()) "$base\n$summary" else base
            }
        )

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))
        assertTrue(store.setRuleFor(LockTargetIds.WEB_SITE_RULES, TargetLockRule(setOf(SelfControlLockType.NFC_TAG))))

        var saveAllowed = 0
        var deniedCount = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = linkedSetOf(LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_RULES),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_save_summary",
            targetChangeSummaries = mapOf(
                LockTargetIds.WEB_DNS to "family.cloudflare-dns.com → dns.quad9.net",
                LockTargetIds.WEB_SITE_RULES to "5 → 3"
            ),
            onDenied = { deniedCount++ }
        ) { saveAllowed++ }

        assertEquals(
            listOf(
                LockTargetIds.WEB_DNS to "قفل 1 من 2 · DNS الآمن\nfamily.cloudflare-dns.com → dns.quad9.net"
            ),
            emittedSteps
        )

        driver.resolve("req_save_summary_step_0", granted = true)
        assertEquals(
            listOf(
                LockTargetIds.WEB_DNS to "قفل 1 من 2 · DNS الآمن\nfamily.cloudflare-dns.com → dns.quad9.net",
                LockTargetIds.WEB_SITE_RULES to "قفل 2 من 2 · قواعد المواقع\n5 → 3"
            ),
            emittedSteps
        )

        // Cancel step 2 -> save must NOT proceed and onDenied runs
        driver.resolve("req_save_summary_step_1", granted = false)
        assertEquals(0, saveAllowed)
        assertEquals(1, deniedCount)
    }

    @Test
    fun strengthenedUnlockedTargetSavesImmediatelyWithoutPrompt() {
        val driver = FakeGuardDriver(store)
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = { key, target, section, cb ->
                driver.requestUnlock(key, target, section, cb)
            },
            exportGuardPendingFlow = { driver.exportPendingFlow(it) },
            reattachGuardPendingUnlock = { key, flow, cb -> driver.reattachPendingUnlock(key, flow, cb) }
        )

        var saveAllowed = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = emptySet(),
            section = SelfControlSection.FORTRESSES,
            requestKey = "req_strengthen_unlocked",
            strengthenedTargetIds = setOf(LockTargetIds.FORTRESS_EMERGENCY)
        ) { saveAllowed++ }

        assertEquals(1, saveAllowed)
        assertTrue(driver.launchedRequestKeys.isEmpty())
    }

    @Test
    fun exitScreenRequestedPropagatesAcrossRotationViaDurableExitHandler() {
        val target = LockTargetIds.FORTRESS_EMERGENCY
        assertTrue(store.setRuleFor(target, TargetLockRule(activeLocks = setOf(SelfControlLockType.QR_CODE))))

        val driver = FakeGuardDriver(store)
        val firstHelper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = { key, t, section, cb -> driver.requestUnlock(key, t, section, cb) },
            exportGuardPendingFlow = { driver.exportPendingFlow(it) },
            reattachGuardPendingUnlock = { key, flow, cb -> driver.reattachPendingUnlock(key, flow, cb) }
        )

        var exitCalls = 0
        var deniedCalls = 0
        firstHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = setOf(target),
            section = SelfControlSection.FORTRESSES,
            requestKey = "req_exit_chain",
            onDenied = { deniedCalls++ },
            onExitRequested = { exitCalls++ }
        ) {}

        val saved = InMemoryPendingStateStore()
        firstHelper.exportPendingUnlocksTo(saved)

        val recreatedHelper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = { key, t, section, cb -> driver.requestUnlock(key, t, section, cb) },
            exportGuardPendingFlow = { driver.exportPendingFlow(it) },
            reattachGuardPendingUnlock = { key, flow, cb -> driver.reattachPendingUnlock(key, flow, cb) }
        )
        recreatedHelper.registerSaveChainHandler("req_exit_chain", SelfControlSection.FORTRESSES) {}
        recreatedHelper.registerSaveChainDeniedHandler("req_exit_chain") { deniedCalls++ }
        recreatedHelper.registerSaveChainExitHandler("req_exit_chain") { exitCalls++ }
        recreatedHelper.reattachPendingUnlocksFrom(saved)

        driver.resolve("req_exit_chain_step_0", granted = false, exitScreenRequested = true)
        assertEquals(1, exitCalls)
        assertEquals(0, deniedCalls)
    }

    @Test
    fun interceptStrengtheningAction_unlockedTarget_allowsImmediatelyWithoutUnlock() {
        val driver = FakeGuardDriver(store)
        val helper = createHelper(driver)

        var allowedCount = 0
        var deniedCount = 0
        helper.interceptStrengtheningAction(
            targetId = LockTargetIds.OTHER_DATETIME,
            section = SelfControlSection.OTHER_SETTINGS,
            requestKey = "req_strengthen_unlocked_single",
            onDenied = { deniedCount++ }
        ) { allowedCount++ }

        assertEquals(1, allowedCount)
        assertEquals(0, deniedCount)
        assertTrue(driver.launchedRequestKeys.isEmpty())
    }

    @Test
    fun interceptStrengtheningAction_sectionDenied_invokesOnDeniedAndBlocksAction() {
        val driver = FakeGuardDriver(store)
        var sectionDeniedCount = 0
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { false },
            onSectionDenied = { sectionDeniedCount++ },
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock
        )

        var allowedCount = 0
        var deniedCount = 0
        helper.interceptStrengtheningAction(
            targetId = LockTargetIds.OTHER_DATETIME,
            section = SelfControlSection.OTHER_SETTINGS,
            requestKey = "req_strengthen_denied_section",
            onDenied = { deniedCount++ }
        ) { allowedCount++ }

        assertEquals(0, allowedCount)
        assertEquals(1, deniedCount)
        assertEquals(1, sectionDeniedCount)
        assertTrue(driver.launchedRequestKeys.isEmpty())
    }

    @Test
    fun interceptSaveWithWeakeningDiff_withExitHandler_propagatesAllowExitDiscardFlag() {
        val driver = FakeGuardDriver(store)
        val recordedAllowExit = mutableListOf<Boolean>()
        val helper = SelfControlOptionLockHelper(
            activity = null,
            fragmentManager = null,
            lifecycleOwner = null,
            lockStore = store,
            isSectionPermittedCheck = { true },
            onSectionDenied = {},
            requestTargetUnlock = driver::requestUnlock,
            exportGuardPendingFlow = driver::exportPendingFlow,
            reattachGuardPendingUnlock = driver::reattachPendingUnlock,
            requestTargetUnlockWithStepAndExit = { key, target, section, _, allowExitDiscard, cb ->
                recordedAllowExit.add(allowExitDiscard)
                driver.requestUnlock(key, target, section, cb)
            }
        )

        assertTrue(store.setRuleFor(LockTargetIds.WEB_DNS, TargetLockRule(setOf(SelfControlLockType.QR_CODE))))

        var exitCalls = 0
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = setOf(LockTargetIds.WEB_DNS),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_exit_flag",
            onExitRequested = { exitCalls++ }
        ) {}

        assertEquals(listOf(true), recordedAllowExit)
        driver.resolve("req_exit_flag_step_0", granted = false, exitScreenRequested = true)
        assertEquals(1, exitCalls)

        recordedAllowExit.clear()
        helper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = setOf(LockTargetIds.WEB_DNS),
            section = SelfControlSection.WEB_FILTER,
            requestKey = "req_no_exit_flag"
        ) {}

        assertEquals(listOf(false), recordedAllowExit)
        driver.resolve("req_no_exit_flag_step_0", granted = false, exitScreenRequested = true)
        assertEquals(1, exitCalls)
    }
}
