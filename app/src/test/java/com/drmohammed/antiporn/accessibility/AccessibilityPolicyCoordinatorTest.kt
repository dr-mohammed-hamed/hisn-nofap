package com.drmohammed.antiporn.accessibility

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.SystemClock
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccessibilityPolicyCoordinatorTest {

    private lateinit var dummyContext: Context
    private var fakeElapsedMs = 10_000L

    @Before
    fun setUp() {
        fakeElapsedMs = 10_000L
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { fakeElapsedMs }
        dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = null
        AccessibilityPolicyCoordinator.policyResolverOverride = null
        AccessibilitySelfActivator.clearCloakState(dummyContext)
        AccessibilitySelfActivator.clearIntentionalDisable()
    }

    @After
    fun tearDown() {
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = null
        AccessibilityPolicyCoordinator.policyResolverOverride = null
        AccessibilitySelfActivator.clearCloakState(dummyContext)
        AccessibilitySelfActivator.clearIntentionalDisable()
        TrustedTimeProvider.resetForTesting()
        TrustedTimeProvider.elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
    }

    private fun activePageShieldConfig(): PageShieldConfig = PageShieldConfig(
        isEnabled = true,
        appPolicies = mapOf(
            PageShieldRegistry.PACKAGE_YOUTUBE to AppPageShieldPolicy(
                packageName = PageShieldRegistry.PACKAGE_YOUTUBE,
                enabledPageIds = setOf(PageShieldRegistry.PAGE_YOUTUBE_SHORTS)
            )
        )
    )

    private fun standardWaqfaConfig(): WaqfaConfig = WaqfaConfig(
        isEnabled = true,
        targetPackages = setOf("com.instagram.android"),
        useInstantAccessibilityMode = false
    )

    private fun instantWaqfaConfig(): WaqfaConfig = WaqfaConfig(
        isEnabled = true,
        targetPackages = setOf("com.instagram.android"),
        useInstantAccessibilityMode = true
    )

    // =========================================================================
    // 1. Default Policy (Zero-Accessibility-When-Unused)
    // =========================================================================

    @Test
    fun defaultPolicy_requiresNeitherAccessibilityNorUsageAccess() {
        val policy = DevicePolicyBundle.defaultPolicy()

        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 34).isEmpty())
        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 33).isEmpty())
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 33))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 33))
    }

    // =========================================================================
    // 2. Waqfa: Bank-Compatible Default vs Instant Accessibility Mode
    // =========================================================================

    @Test
    fun waqfaStandardMode_doesNotRequireAccessibility_requiresUsageAccessWhenA11yOff() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = standardWaqfaConfig()
        )

        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 34).isEmpty())
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 34))
        assertTrue(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))
        // If A11y is already active, Usage Access is not required
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = true, sdkInt = 34))
    }

    @Test
    fun waqfaInstantMode_requiresAccessibility_doesNotRequireUsageAccess() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = instantWaqfaConfig()
        )

        assertEquals(
            setOf(AccessibilityRequirementReason.WAQFA_INSTANT),
            AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 34)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 33))
    }

    // =========================================================================
    // 3. PageShield + Waqfa Auto-Upgrade & Revert
    // =========================================================================

    @Test
    fun pageShieldPlusStandardWaqfa_autoUpgradesAndRevertsCleanly() {
        // Both enabled -> PageShield requires A11y, so Waqfa auto-upgrades (Usage Access not needed)
        val combinedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig(),
            waqfaConfig = standardWaqfaConfig()
        )

        assertEquals(
            setOf(AccessibilityRequirementReason.PAGE_SHIELD),
            AccessibilityPolicyCoordinator.getRequiredReasons(combinedPolicy, sdkInt = 34)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(combinedPolicy, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(combinedPolicy, isA11yActive = false, sdkInt = 34))

        // Turn off PageShield -> reverts to bank-compatible Waqfa (A11y no longer required, Usage Access required)
        val revertedPolicy = combinedPolicy.copy(
            pageShieldConfig = combinedPolicy.pageShieldConfig.copy(isEnabled = false)
        )

        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(revertedPolicy, sdkInt = 34).isEmpty())
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(revertedPolicy, sdkInt = 34))
        assertTrue(AccessibilityPolicyCoordinator.isUsageAccessRequired(revertedPolicy, isA11yActive = false, sdkInt = 34))
    }

    // =========================================================================
    // 4. Vision AI: API 34+ vs API 33
    // =========================================================================

    @Test
    fun visionAi_api34Plus_requiresAccessibilityNotUsageAccess() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
        )

        assertEquals(
            setOf(AccessibilityRequirementReason.VISION_AI),
            AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 34))
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 35))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))
    }

    @Test
    fun visionAi_api33AndBelow_doesNotRequireAccessibility_requiresUsageAccessWhenA11yOff() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            screenAiSchemaVersion = DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
        )

        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 33).isEmpty())
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 33))
        assertTrue(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 33))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = true, sdkInt = 33))
    }

    @Test
    fun visionAiApi34Plus_withStandardWaqfa_autoUpgradesWaqfaWithoutUsageAccess() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isScreenAiEnabledGlobally = true,
            waqfaConfig = standardWaqfaConfig()
        )

        assertEquals(
            setOf(AccessibilityRequirementReason.VISION_AI),
            AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 34)
        )
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))

        // On API 33, neither Vision AI nor standard Waqfa requires A11y -> Usage Access required
        assertTrue(AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 33).isEmpty())
        assertTrue(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 33))
    }

    @Test
    fun allThreeReasonsActiveOnApi34_reportsCompleteReasonSet() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig(),
            waqfaConfig = instantWaqfaConfig(),
            isScreenAiEnabledGlobally = true
        )

        assertEquals(
            setOf(
                AccessibilityRequirementReason.PAGE_SHIELD,
                AccessibilityRequirementReason.WAQFA_INSTANT,
                AccessibilityRequirementReason.VISION_AI
            ),
            AccessibilityPolicyCoordinator.getRequiredReasons(policy, sdkInt = 34)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(policy, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(policy, isA11yActive = false, sdkInt = 34))
    }

    // =========================================================================
    // 5. Empty Target Packages Edge Cases
    // =========================================================================

    @Test
    fun emptyTargetPackages_neverRequireAccessibilityOrUsageAccess() {
        val emptyPageShieldNoApps = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = PageShieldConfig(isEnabled = true, appPolicies = emptyMap())
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(emptyPageShieldNoApps, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(emptyPageShieldNoApps, isA11yActive = false, sdkInt = 34))

        val emptyPageShieldNoPages = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    PageShieldRegistry.PACKAGE_YOUTUBE to AppPageShieldPolicy(
                        packageName = PageShieldRegistry.PACKAGE_YOUTUBE,
                        enabledPageIds = emptySet()
                    )
                )
            )
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(emptyPageShieldNoPages, sdkInt = 34))

        val emptyWaqfaStandard = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                targetPackages = emptySet(),
                useInstantAccessibilityMode = false
            )
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(emptyWaqfaStandard, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(emptyWaqfaStandard, isA11yActive = false, sdkInt = 34))

        val emptyWaqfaInstant = DevicePolicyBundle.defaultPolicy().copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                targetPackages = emptySet(),
                useInstantAccessibilityMode = true
            )
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(emptyWaqfaInstant, sdkInt = 34))
        assertFalse(AccessibilityPolicyCoordinator.isUsageAccessRequired(emptyWaqfaInstant, isA11yActive = false, sdkInt = 34))
    }

    // =========================================================================
    // 6. Reconcile: Cloak Skipping vs forceUncloak & Policy-Driven Behavior
    // =========================================================================

    @Test
    fun reconcile_whenCloakedAndNotForceUncloak_returnsSkippedCloakedAndPreservesCloak() {
        AccessibilitySelfActivator.disableCleanly(dummyContext, isTemporaryCloak = true)
        assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))

        val requiredPolicy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig()
        )
        val result = AccessibilityPolicyCoordinator.reconcile(
            context = dummyContext,
            policy = requiredPolicy,
            forceUncloak = false
        )

        assertTrue(result is AccessibilityReconcileResult.SkippedCloaked)
        assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))
    }

    @Test
    fun reconcile_whenCloakedAndForceUncloakWithPolicyNotRequiringA11y_clearsCloakWithoutEnabling() {
        AccessibilitySelfActivator.disableCleanly(dummyContext, isTemporaryCloak = true)
        assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))

        val defaultPolicy = DevicePolicyBundle.defaultPolicy()
        val result = AccessibilityPolicyCoordinator.reconcile(
            context = dummyContext,
            policy = defaultPolicy,
            forceUncloak = true
        )

        assertFalse(AccessibilitySelfActivator.isCloaked(dummyContext))
        assertTrue(result is AccessibilityReconcileResult.NotRequiredAlreadyOff)
    }

    @Test
    fun reconcile_whenCloakedAndForceUncloakWithPolicyRequiringA11y_clearsCloakAndReportsManualActivationInHeadless() {
        AccessibilitySelfActivator.disableCleanly(dummyContext, isTemporaryCloak = true)
        assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))

        val requiredPolicy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig(),
            waqfaConfig = instantWaqfaConfig()
        )
        val result = AccessibilityPolicyCoordinator.reconcile(
            context = dummyContext,
            policy = requiredPolicy,
            forceUncloak = true
        )

        assertFalse(AccessibilitySelfActivator.isCloaked(dummyContext))
        assertTrue(result is AccessibilityReconcileResult.NeedsManualActivation)
        val manual = result as AccessibilityReconcileResult.NeedsManualActivation
        assertEquals(
            setOf(
                AccessibilityRequirementReason.PAGE_SHIELD,
                AccessibilityRequirementReason.WAQFA_INSTANT
            ),
            manual.reasons
        )
    }

    @Test
    fun reconcile_whenNotCloakedAndNotRequired_returnsNotRequiredAlreadyOff() {
        val result = AccessibilityPolicyCoordinator.reconcile(
            context = dummyContext,
            policy = DevicePolicyBundle.defaultPolicy(),
            forceUncloak = false
        )

        assertTrue(result is AccessibilityReconcileResult.NotRequiredAlreadyOff)
    }

    @Test
    fun reconcile_withImplicitPolicyAndIntentionalDisableActive_skipsEnableSilently() {
        AccessibilityPolicyCoordinator.policyResolverOverride = {
            DevicePolicyBundle.defaultPolicy().copy(
                pageShieldConfig = activePageShieldConfig()
            )
        }
        AccessibilitySelfActivator.markIntentionalDisable()

        val result = AccessibilityPolicyCoordinator.reconcile(
            context = dummyContext,
            policy = null,
            forceUncloak = false
        )

        assertTrue(result is AccessibilityReconcileResult.NotRequiredAlreadyOff)
    }

    // =========================================================================
    // 7. onServiceDisconnected: Supervised Tamper Detection vs Intentional/Cloak
    // =========================================================================

    @Test
    fun onServiceDisconnected_whenSupervisedAndRequiredAndUnexpected_recordsTamperTrue() {
        val recordedTamperFlags = mutableListOf<Boolean>()
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { _, recordTamper ->
            recordedTamperFlags.add(recordTamper)
        }
        AccessibilityPolicyCoordinator.policyResolverOverride = {
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                pageShieldConfig = activePageShieldConfig()
            )
        }

        AccessibilityPolicyCoordinator.onServiceDisconnected(dummyContext)

        assertEquals(listOf(true), recordedTamperFlags)
    }

    @Test
    fun onServiceDisconnected_whenIntentionalDisableActive_recordsTamperFalse() {
        val recordedTamperFlags = mutableListOf<Boolean>()
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { _, recordTamper ->
            recordedTamperFlags.add(recordTamper)
        }
        AccessibilityPolicyCoordinator.policyResolverOverride = {
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                pageShieldConfig = activePageShieldConfig()
            )
        }
        AccessibilitySelfActivator.markIntentionalDisable()

        AccessibilityPolicyCoordinator.onServiceDisconnected(dummyContext)

        assertEquals(listOf(false), recordedTamperFlags)
    }

    @Test
    fun onServiceDisconnected_whenBankingCloakActive_recordsTamperFalse() {
        val recordedTamperFlags = mutableListOf<Boolean>()
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { _, recordTamper ->
            recordedTamperFlags.add(recordTamper)
        }
        AccessibilityPolicyCoordinator.policyResolverOverride = {
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = true,
                pageShieldConfig = activePageShieldConfig()
            )
        }
        AccessibilitySelfActivator.disableCleanly(dummyContext, isTemporaryCloak = true)
        AccessibilitySelfActivator.clearIntentionalDisable()
        assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))

        AccessibilityPolicyCoordinator.onServiceDisconnected(dummyContext)

        assertEquals(listOf(false), recordedTamperFlags)
    }

    @Test
    fun onServiceDisconnected_whenNotSupervised_recordsTamperFalse() {
        val recordedTamperFlags = mutableListOf<Boolean>()
        AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { _, recordTamper ->
            recordedTamperFlags.add(recordTamper)
        }
        AccessibilityPolicyCoordinator.policyResolverOverride = {
            DevicePolicyBundle.defaultPolicy().copy(
                isSupervised = false,
                pageShieldConfig = activePageShieldConfig()
            )
        }

        AccessibilityPolicyCoordinator.onServiceDisconnected(dummyContext)

        assertEquals(listOf(false), recordedTamperFlags)
    }

    @Test
    fun wordShield_requiresAccessibilityOnlyWhenEffectivelyActive() {
        val disabled = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = com.drmohammed.antiporn.wordshield.model.WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("   ", "")
            )
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(disabled, sdkInt = 34))

        val active = DevicePolicyBundle.defaultPolicy().copy(
            wordShieldConfig = com.drmohammed.antiporn.wordshield.model.WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("testword")
            )
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(active, sdkInt = 34))
        assertTrue(
            AccessibilityPolicyCoordinator.getRequiredReasons(active, sdkInt = 34)
                .contains(AccessibilityRequirementReason.WORD_SHIELD)
        )
    }

    @Test
    fun appTimer_requiresAccessibilityOnlyWhenEffectivelyActive() {
        val inactive = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = com.drmohammed.antiporn.core.model.AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = emptyMap()
            )
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(inactive, sdkInt = 34))

        val active = DevicePolicyBundle.defaultPolicy().copy(
            appTimerConfig = com.drmohammed.antiporn.core.model.AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.google.android.youtube" to 30)
            )
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(active, sdkInt = 34))
        assertTrue(
            AccessibilityPolicyCoordinator.getRequiredReasons(active, sdkInt = 34)
                .contains(AccessibilityRequirementReason.APP_TIMER)
        )
    }

    @Test
    fun getRequiredReasons_includesRecentsLockGuardWhenEnabled() {
        val disabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false)
        assertFalse(
            AccessibilityPolicyCoordinator.getRequiredReasons(disabled, sdkInt = 34)
                .contains(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(disabled, sdkInt = 34))

        val enabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true)
        assertTrue(
            AccessibilityPolicyCoordinator.getRequiredReasons(enabled, sdkInt = 34)
                .contains(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(enabled, sdkInt = 34))
    }

    @Test
    fun getRequiredReasons_includesHiddenBrowserShieldOnlyWhenEffectivelyActive() {
        val enabledEmpty = DevicePolicyBundle.defaultPolicy().copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = emptyMap()
            )
        )
        assertFalse(
            AccessibilityPolicyCoordinator.getRequiredReasons(enabledEmpty, sdkInt = 34)
                .contains(AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD)
        )
        assertFalse(AccessibilityPolicyCoordinator.isAccessibilityRequired(enabledEmpty, sdkInt = 34))

        val active = DevicePolicyBundle.defaultPolicy().copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = mapOf(
                    "com.whatsapp" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.BOTH
                )
            )
        )
        assertTrue(
            AccessibilityPolicyCoordinator.getRequiredReasons(active, sdkInt = 34)
                .contains(AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD)
        )
        assertTrue(AccessibilityPolicyCoordinator.isAccessibilityRequired(active, sdkInt = 34))
    }

    @Test
    fun reconcile_wakesOnDemandStandbyWhenPolicyRequiresA11yForCurrentForeground_andSkipsOtherwise() {
        val prefs = object : android.content.SharedPreferences {
            private val values = mutableMapOf<String, Any?>()
            override fun getAll(): MutableMap<String, *> = HashMap(values)
            override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = values.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = also { key?.let { k -> values[k] = value } }
                override fun putStringSet(key: String?, value: MutableSet<String>?) = also { key?.let { k -> values[k] = value } }
                override fun putInt(key: String?, value: Int) = also { key?.let { k -> values[k] = value } }
                override fun putLong(key: String?, value: Long) = also { key?.let { k -> values[k] = value } }
                override fun putFloat(key: String?, value: Float) = also { key?.let { k -> values[k] = value } }
                override fun putBoolean(key: String?, value: Boolean) = also { key?.let { k -> values[k] = value } }
                override fun remove(key: String?) = also { key?.let { k -> values.remove(k) } }
                override fun clear() = also { values.clear() }
                override fun commit(): Boolean = true
                override fun apply() {}
            }
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val scheduler = object : com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.StandbyScheduler {
            var pending: Runnable? = null
            override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
                pending = runnable
                return true
            }
            override fun removeCallbacks(runnable: Runnable) {
                if (pending === runnable) pending = null
            }
        }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig()
        )
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.deps =
            com.drmohammed.antiporn.accessibility.control.OnDemandDeps(
                canWriteSecure = { true },
                hasUsageStats = { true },
                sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                accessibilityRequired = { true },
                launcherCheck = { _, _ -> false },
                bankingCheck = { false },
                policyProvider = { policy },
                prefsProvider = { prefs },
                bootCount = { 1 },
                scheduler = scheduler,
                foregroundProvider = { "com.android.calculator2" },
                watcherHealthy = { true },
                disable = { true },
                enable = { true },
                wakeWatcher = { },
                recorder = { _, _, _, _ -> }
            )
        try {
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.onForegroundObservedByA11y(
                dummyContext,
                "com.android.calculator2"
            )
            scheduler.pending?.run()
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))

            // On calculator (not targeted by PageShield), reconcile keeps standby active
            val skipped = AccessibilityPolicyCoordinator.reconcile(dummyContext, policy = policy)
            assertTrue(skipped is AccessibilityReconcileResult.SkippedCloaked)
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))

            // Now foreground is YouTube (targeted by PageShield) -> reconcile must wake standby!
            com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus.getInstance(dummyContext)
                .emitFromAccessibility(PageShieldRegistry.PACKAGE_YOUTUBE)
            val wokeResult = AccessibilityPolicyCoordinator.reconcile(dummyContext, policy = policy)
            assertFalse(wokeResult is AccessibilityReconcileResult.SkippedCloaked)
            assertFalse(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))
        } finally {
            com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus.setInstance(null)
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        }
    }

    @Test
    fun unmanagedBrowserGuard_wakesA11yOnlyForViaBrowserNotForChromeOrBanking() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.deps =
            com.drmohammed.antiporn.accessibility.control.OnDemandDeps(
                sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                launcherCheck = { _, _ -> false },
                bankingCheck = { pkg -> pkg == "com.egyptianbanks.instapay" }
            )
        try {
            assertTrue(
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(dummyContext, policy, "mark.via.gp")
            )
            assertFalse(
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(dummyContext, policy, "com.android.chrome")
            )
            assertFalse(
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(dummyContext, policy, "com.egyptianbanks.instapay")
            )
            assertFalse(
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(dummyContext, policy, "com.whatsapp")
            )
            assertFalse(
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(dummyContext, policy, "com.android.settings")
            )
        } finally {
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        }
    }

    @Test
    fun unmanagedBrowserGuard_notRequiredWhenLocalVpnEnabledOrNoUnmanagedBrowsersInstalled() {
        val module = com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserUrlGuardModule()
        val vpnOnPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = true,
            customBlockedUrls = setOf("reddit.com")
        )
        val vpnOffPolicy = DevicePolicyBundle.defaultPolicy().copy(
            isFullSystemFilteringEnabled = false,
            customBlockedUrls = setOf("reddit.com")
        )
        module.setInstalledUnmanagedPackagesForTesting(emptySet())
        assertFalse(module.isRequired(vpnOffPolicy))

        module.setInstalledUnmanagedPackagesForTesting(setOf("mark.via.gp"))
        assertFalse(module.isRequired(vpnOnPolicy))
        assertTrue(module.isRequired(vpnOffPolicy))
    }

    @Test
    fun reconcileResult_exposesStableR8SafeLogTagsAndToString() {
        assertEquals("NOT_REQUIRED_ALREADY_OFF", AccessibilityReconcileResult.NotRequiredAlreadyOff.logTag)
        assertEquals("NOT_REQUIRED_ALREADY_OFF", AccessibilityReconcileResult.NotRequiredAlreadyOff.toString())
        assertEquals("DISABLED_CLEANLY", AccessibilityReconcileResult.DisabledCleanly.logTag)
        assertEquals("DISABLED_CLEANLY", AccessibilityReconcileResult.DisabledCleanly.toString())
        assertEquals("ALREADY_ACTIVE", AccessibilityReconcileResult.AlreadyActive.logTag)
        assertEquals("ALREADY_ACTIVE", AccessibilityReconcileResult.AlreadyActive.toString())
        assertEquals("ENABLED_SILENTLY", AccessibilityReconcileResult.EnabledSilently.logTag)
        assertEquals("ENABLED_SILENTLY", AccessibilityReconcileResult.EnabledSilently.toString())
        assertEquals("SKIPPED_CLOAKED", AccessibilityReconcileResult.SkippedCloaked.logTag)
        assertEquals("SKIPPED_CLOAKED", AccessibilityReconcileResult.SkippedCloaked.toString())

        val manual = AccessibilityReconcileResult.NeedsManualActivation(
            setOf(AccessibilityRequirementReason.PAGE_SHIELD, AccessibilityRequirementReason.WAQFA_INSTANT)
        )
        assertEquals("NEEDS_MANUAL_ACTIVATION", manual.logTag)
        assertEquals("NEEDS_MANUAL_ACTIVATION(reasons=PAGE_SHIELD,WAQFA_INSTANT)", manual.toString())
    }

    @Test
    fun reconcileAfterPolicyChange_clearsStandbyAndNormalizesAlreadyActiveWhenNewlyProtected() {
        val prefs = object : android.content.SharedPreferences {
            private val values = mutableMapOf<String, Any?>()
            override fun getAll(): MutableMap<String, *> = HashMap(values)
            override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = values.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = also { key?.let { k -> values[k] = value } }
                override fun putStringSet(key: String?, value: MutableSet<String>?) = also { key?.let { k -> values[k] = value } }
                override fun putInt(key: String?, value: Int) = also { key?.let { k -> values[k] = value } }
                override fun putLong(key: String?, value: Long) = also { key?.let { k -> values[k] = value } }
                override fun putFloat(key: String?, value: Float) = also { key?.let { k -> values[k] = value } }
                override fun putBoolean(key: String?, value: Boolean) = also { key?.let { k -> values[k] = value } }
                override fun remove(key: String?) = also { key?.let { k -> values.remove(k) } }
                override fun clear() = also { values.clear() }
                override fun commit(): Boolean = true
                override fun apply() {}
            }
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
        val scheduler = object : com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.StandbyScheduler {
            var pending: Runnable? = null
            override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
                pending = runnable
                return true
            }
            override fun removeCallbacks(runnable: Runnable) {
                if (pending === runnable) pending = null
            }
        }
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            pageShieldConfig = activePageShieldConfig()
        )
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.deps =
            com.drmohammed.antiporn.accessibility.control.OnDemandDeps(
                canWriteSecure = { true },
                hasUsageStats = { true },
                sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                accessibilityRequired = { true },
                launcherCheck = { _, _ -> false },
                bankingCheck = { false },
                policyProvider = { policy },
                prefsProvider = { prefs },
                bootCount = { 1 },
                scheduler = scheduler,
                foregroundProvider = { "com.android.calculator2" },
                watcherHealthy = { true },
                disable = { true },
                enable = { true },
                wakeWatcher = { },
                recorder = { _, _, _, _ -> }
            )
        try {
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.onForegroundObservedByA11y(
                dummyContext,
                "com.android.calculator2"
            )
            scheduler.pending?.run()
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))

            AccessibilityPolicyCoordinator.reconcileOverride = { _, _ -> AccessibilityReconcileResult.AlreadyActive }
            val resultWhenNewlyProtected = AccessibilityPolicyCoordinator.reconcileAfterPolicyChange(
                context = dummyContext,
                policy = policy,
                wasProtectedBeforeChange = false
            )
            assertFalse(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))
            assertEquals(AccessibilityReconcileResult.EnabledSilently, resultWhenNewlyProtected)

            val resultWhenAlreadyProtected = AccessibilityPolicyCoordinator.reconcileAfterPolicyChange(
                context = dummyContext,
                policy = policy,
                wasProtectedBeforeChange = true
            )
            assertEquals(AccessibilityReconcileResult.AlreadyActive, resultWhenAlreadyProtected)

            // Guard: when teardown is in progress, standby must NOT be cleared.
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.onForegroundObservedByA11y(
                dummyContext,
                "com.android.calculator2"
            )
            scheduler.pending?.run()
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))
            com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress = true
            try {
                AccessibilityPolicyCoordinator.reconcileAfterPolicyChange(dummyContext, policy, wasProtectedBeforeChange = false)
                assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))
            } finally {
                com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress = false
            }

            // Guard: when banking cloak is active, standby must NOT be cleared.
            AccessibilitySelfActivator.disableCleanly(dummyContext, isTemporaryCloak = true)
            assertTrue(AccessibilitySelfActivator.isCloaked(dummyContext))
            AccessibilityPolicyCoordinator.reconcileAfterPolicyChange(dummyContext, policy, wasProtectedBeforeChange = false)
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyDormant(dummyContext))
        } finally {
            AccessibilityPolicyCoordinator.reconcileOverride = null
            AccessibilitySelfActivator.clearCloakState(dummyContext)
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        }
    }
}
