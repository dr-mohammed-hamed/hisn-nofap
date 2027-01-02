package com.drmohammed.antiporn.accessibility.control

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.pageshield.model.AppPageShieldPolicy
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnDemandA11yControllerTest {

    private companion object {
        const val LAUNCHER = "com.android.launcher3"
        const val BANKING = "com.egyptianbanks.instapay"
        const val WAQFA_TARGET = "com.youtube.app"
        const val HISN = "com.drmohammed.antiporn"
    }

    private class FakePrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<*>)?.mapNotNull { it as? String }?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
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
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeScheduler : OnDemandA11yController.StandbyScheduler {
        var pending: Runnable? = null
        var lastDelayMs: Long = -1L
        var removedCount: Int = 0
        override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
            pending = runnable
            lastDelayMs = delayMs
            return true
        }
        override fun removeCallbacks(runnable: Runnable) {
            if (pending === runnable) {
                pending = null
                removedCount++
            }
        }
        fun runPending() {
            val r = pending ?: return
            pending = null
            r.run()
        }
    }

    private val prefs = FakePrefs()
    private val scheduler = FakeScheduler()
    private var boot = 7
    private var policy = DevicePolicyBundle.defaultPolicy()
    private val context: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = HISN
    }

    @Before
    fun setUp() {
        OnDemandA11yController.resetForTesting()
        InstalledBrowsersCache.setInstalledBrowsersForTesting(setOf("com.android.chrome"))
        boot = 7
        policy = DevicePolicyBundle.defaultPolicy()
        OnDemandA11yController.deps = OnDemandDeps(
            canWriteSecure = { true },
            hasUsageStats = { true },
            sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            accessibilityRequired = { true },
            launcherCheck = { _, pkg -> pkg == LAUNCHER },
            bankingCheck = { pkg -> pkg == BANKING },
            policyProvider = { policy },
            prefsProvider = { prefs },
            bootCount = { boot },
            scheduler = scheduler,
            foregroundProvider = { LAUNCHER },
            disable = { true },
            enable = { true },
            wakeWatcher = { },
            recorder = { _, _, _, _ -> }
        )
    }

    @After
    fun tearDown() {
        InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
        OnDemandA11yController.resetForTesting()
    }

    private fun requires(pkg: String?): Boolean =
        OnDemandA11yController.requiresAccessibilityForPackage(context, policy, pkg)

    private fun enterStandby() {
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        scheduler.runPending()
    }

    @Test
    fun requiresAccessibilityForPackage_exemptsLauncherBankingHisnAndSystemPackages() {
        assertFalse(requires(null))
        assertFalse(requires(""))
        assertFalse(requires(LAUNCHER))
        assertFalse(requires(BANKING))
        assertFalse(requires(HISN))
        assertFalse(requires("com.android.systemui"))
        assertFalse(requires("android"))
        assertFalse(requires("com.android.chrome"))
    }

    @Test
    fun requiresAccessibilityForPackage_trueForWaqfaAndPageShieldTargets() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        assertTrue(requires(WAQFA_TARGET))
        assertFalse(requires("com.android.chrome"))

        policy = policy.copy(
            waqfaConfig = WaqfaConfig(),
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    WAQFA_TARGET to AppPageShieldPolicy(
                        packageName = WAQFA_TARGET,
                        enabledPageIds = setOf("shorts")
                    )
                )
            )
        )
        assertTrue(requires(WAQFA_TARGET))
        assertFalse(requires("com.android.chrome"))
    }

    @Test
    fun requiresAccessibilityForPackage_wordShieldAllApps_onlyExemptsHomeBankAndSystem() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.ALL_APPS
            )
        )
        assertFalse(requires(LAUNCHER))
        assertFalse(requires(BANKING))
        assertFalse(requires(HISN))
        assertFalse(requires("com.android.systemui"))
        assertTrue(requires("com.android.chrome"))
        assertTrue(requires(WAQFA_TARGET))
    }

    @Test
    fun requiresAccessibilityForPackage_wordShieldSmartAuto_targetsDetectedBrowserAndExemptsBankAndLauncher() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        assertTrue(requires("com.android.chrome"))
        assertTrue(requires("com.google.android.youtube"))
        assertFalse(requires(BANKING))
        assertFalse(requires(LAUNCHER))
        assertFalse(requires("com.android.calculator2"))
    }

    @Test
    fun requiresAccessibilityForPackage_hiddenBrowserShield_targetsHostAppsAndBrowsersOnlyWhenCustomTabsTargeted() {
        policy = policy.copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = mapOf(
                    "com.whatsapp" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.WEBVIEW_ONLY
                )
            )
        )
        assertTrue(requires("com.whatsapp"))
        assertFalse(requires("com.android.chrome"))
        assertFalse(requires("com.other.app"))

        policy = policy.copy(
            hiddenBrowserShieldConfig = com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig(
                isEnabled = true,
                appRules = mapOf(
                    "com.whatsapp" to com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
                )
            )
        )
        assertTrue(requires("com.whatsapp"))
        assertTrue(requires("com.android.chrome"))
        assertFalse(requires("com.other.app"))
    }

    @Test
    fun isStandbyDormant_clearedAutomaticallyWhenBootCountChanges() {
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        boot = 8
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_wakesOnlyForTargetPackage() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        var enableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(enable = {
            enableCalls++
            true
        })

        OnDemandA11yController.onForegroundObservedByUsageStats(context, BANKING)
        assertEquals(0, enableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.onForegroundObservedByUsageStats(context, WAQFA_TARGET)
        assertEquals(1, enableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_keepsStandbyWhenEnableFails() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(enable = { false })
        OnDemandA11yController.onForegroundObservedByUsageStats(context, WAQFA_TARGET)

        // A failed enable must keep the latch so a later usage event retries.
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun isStandbyDormant_clearedWhenUsageAccessIsRevoked() {
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(hasUsageStats = { false })
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun standby_entersSuccessfullyWhenPageShieldAndWordShieldSmartAutoActiveOnLauncherOrNonTargetedApp() {
        policy = policy.copy(
            pageShieldConfig = PageShieldConfig(
                isEnabled = true,
                appPolicies = mapOf(
                    WAQFA_TARGET to AppPageShieldPolicy(
                        packageName = WAQFA_TARGET,
                        enabledPageIds = setOf("shorts")
                    )
                )
            ),
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { LAUNCHER },
            disable = {
                disableCalls++
                true
            }
        )

        enterStandby()

        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        // Also allowed when user is on a non-targeted app like calculator
        OnDemandA11yController.clearStandbyState(context)
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { "com.android.calculator2" }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, "com.android.calculator2")
        scheduler.runPending()

        assertEquals(2, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_recordsAndConsumesLastWakeTriggerPackageOnce() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.onForegroundObservedByUsageStats(context, "com.android.chrome")

        assertEquals("com.android.chrome", OnDemandA11yController.consumeLastWakeTriggerPackage())
        assertNull(OnDemandA11yController.consumeLastWakeTriggerPackage())
    }

    @Test
    fun standbyIdleDelayPreventsQuickSwitchThrashing() {
        assertEquals(15_000L, OnDemandA11yController.STANDBY_IDLE_DELAY_MS)
        OnDemandA11yController.onForegroundObservedByA11y(context, "com.android.calculator2")
        assertEquals(15_000L, scheduler.lastDelayMs)
        val firstPending = scheduler.pending
        OnDemandA11yController.onForegroundObservedByA11y(context, "com.android.chrome")
        assertEquals(1, scheduler.removedCount)
        assertTrue(scheduler.pending !== firstPending)
    }

    @Test
    fun launcherUsesFastStandbyDelayForDirectBankingLaunch() {
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        assertEquals(600L, scheduler.lastDelayMs)

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(visionAiActive = { true })
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        assertEquals(1_500L, scheduler.lastDelayMs)
    }

    @Test
    fun standby_entersOnLauncherAndBankingEvenWhenVisionAiActive() {
        policy = policy.copy(isScreenAiEnabledGlobally = true)
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            visionAiActive = { true },
            foregroundProvider = { LAUNCHER },
            disable = {
                disableCalls++
                true
            }
        )

        enterStandby()

        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.clearStandbyState(context)
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()

        assertEquals(2, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun requiresAccessibilityForPackage_screenAiGlobal_targetsVisionAiPackagesAndExemptsSafeApps() {
        policy = policy.copy(
            isScreenAiEnabledGlobally = true,
            customAiScanPackages = setOf("com.custom.scanner")
        )

        assertFalse(requires(BANKING))
        assertFalse(requires(LAUNCHER))
        assertFalse(requires("com.android.calculator2"))
        assertFalse(requires(HISN))
        assertTrue(requires("com.android.chrome"))
        assertTrue(requires("com.google.android.youtube"))
        assertTrue(requires("com.custom.scanner"))
    }

    @Test
    fun bankingPackageTriggersImmediateStandbyDelay() {
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            disable = {
                disableCalls++
                true
            }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()
        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun ensureStandbyWatcherAlive_recoversWatcherWithoutCallingEnable() {
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        var watcherHealthy = false
        var ensureCalls = 0
        var enableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            watcherHealthy = { watcherHealthy },
            ensureWatcherAlive = {
                ensureCalls++
                watcherHealthy = true
            },
            enable = {
                enableCalls++
                true
            }
        )

        assertFalse(OnDemandA11yController.isStandbyHealthy(context))
        assertTrue(OnDemandA11yController.ensureStandbyWatcherAlive(context))
        assertEquals(1, ensureCalls)
        assertEquals(0, enableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun ensureStandbyWatcherAlive_returnsFalseWhenUsageAccessRevoked() {
        enterStandby()
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            hasUsageStats = { false },
            watcherHealthy = { true }
        )

        assertFalse(OnDemandA11yController.ensureStandbyWatcherAlive(context))
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun requiresAccessibilityForPackage_returnsTrueForLauncherAndSecurityCenterWhenRecentsLockGuardEnabled() {
        policy = policy.copy(isRecentsLockGuardEnabled = true)
        assertTrue(requires(LAUNCHER))
        assertTrue(requires("com.android.launcher"))
        assertTrue(requires("com.android.systemui"))
        assertTrue(requires("com.miui.securitycenter"))
        assertTrue(requires("com.oplus.athena"))
        assertTrue(requires("com.coloros.phonemanager"))
        assertTrue(requires("com.android.settings"))
        assertTrue(requires("com.samsung.android.lool"))
        assertFalse(requires("com.android.chrome"))
    }

    @Test
    fun enterIfIdle_skipsStandbyForNormalAppWhenRecentsLockGuardEnabled_butKeepsBankingImmediate() {
        policy = policy.copy(isRecentsLockGuardEnabled = true)
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { "com.android.chrome" }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, "com.android.chrome")
        scheduler.runPending()
        assertFalse(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun requiresAccessibilityForPackage_stillReturnsFalseForBankingAppsWhenRecentsLockGuardEnabled() {
        policy = policy.copy(isRecentsLockGuardEnabled = true)
        assertFalse(requires(BANKING))
    }

    @Test
    fun requiresAccessibilityForPackage_returnsFalseForLauncherWhenRecentsLockGuardDisabled() {
        policy = policy.copy(isRecentsLockGuardEnabled = false)
        assertFalse(requires(LAUNCHER))
        assertFalse(requires("com.android.systemui"))
        assertFalse(requires("com.miui.securitycenter"))
    }

    @Test
    fun requiresAccessibilityForPackage_includesAppTimerDailyMaxSessionAndGroups() {
        policy = policy.copy(
            appTimerConfig = com.drmohammed.antiporn.core.model.AppTimerConfig(
                isEnabled = true,
                dailyLimitsMinutes = mapOf("com.daily.app" to 30),
                maxSessionMinutes = mapOf("com.session.app" to 15),
                appGroups = listOf(
                    com.drmohammed.antiporn.core.model.AppTimerGroup(
                        id = "social",
                        name = "Social",
                        packages = setOf("com.group.app"),
                        dailyLimitMinutes = 45,
                        isEnabled = true
                    )
                )
            )
        )
        assertTrue(requires("com.daily.app"))
        assertTrue(requires("com.session.app"))
        assertTrue(requires("com.group.app"))
        assertFalse(requires("com.untracked.app"))
    }

    @Test
    fun onForegroundObservedByA11y_cancelsPendingStandbyWhenVisiblePipPackageRequiresA11y() {
        policy = policy.copy(
            isScreenAiEnabledGlobally = true,
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        // First schedule standby on launcher alone
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        assertTrue(scheduler.pending != null)

        // Now YouTube PiP appears alongside Launcher -> pending standby must be cancelled!
        OnDemandA11yController.onForegroundObservedByA11y(
            context = context,
            packageName = LAUNCHER,
            visiblePackages = setOf(LAUNCHER, WAQFA_TARGET)
        )
        assertNull(scheduler.pending)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByUsageStats_setsWakePendingUntilServiceReconnects() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        enterStandby()
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.onForegroundObservedByUsageStats(context, WAQFA_TARGET)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
        assertTrue(OnDemandA11yController.isWakePending())
        assertTrue(OnDemandA11yController.isStandbyOrWakePending(context))

        // Once service reconnects, wakePending and stale foreground are cleared
        OnDemandA11yController.onServiceReconnected(context)
        assertFalse(OnDemandA11yController.isWakePending())
        assertFalse(OnDemandA11yController.isStandbyOrWakePending(context))
        assertNull(OnDemandA11yController.lastObservedForegroundOrNull())
    }

    @Test
    fun scheduleBankingStandbyAsync_supersedesInFlightNonBankingObservationAndEntersStandbyImmediately() {
        policy = policy.copy(
            waqfaConfig = WaqfaConfig(
                isEnabled = true,
                useInstantAccessibilityMode = true,
                targetPackages = setOf(WAQFA_TARGET)
            )
        )
        var disableCalls = 0
        var policyReads = 0
        var bankingScheduledInsidePolicy = false
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            disable = {
                disableCalls++
                true
            },
            policyProvider = {
                policyReads++
                if (!bankingScheduledInsidePolicy) {
                    bankingScheduledInsidePolicy = true
                    OnDemandA11yController.scheduleBankingStandbyAsync(context, BANKING)
                    assertEquals(0L, scheduler.lastDelayMs)
                }
                policy
            }
        )

        // Start a non-banking observation that gets superseded mid-policy-read by banking.
        OnDemandA11yController.onForegroundObservedByA11y(context, WAQFA_TARGET, setOf(WAQFA_TARGET))

        // The stale non-banking observation must NOT have cancelled banking's pending standby or overwritten foreground.
        assertEquals(BANKING, OnDemandA11yController.lastObservedForegroundOrNull())
        assertTrue(scheduler.pending != null)

        // Run the scheduled banking runnable; standby must engage immediately.
        scheduler.runPending()
        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun onForegroundObservedByA11y_skipsPolicyLookupForBankingPackage() {
        var policyReads = 0
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            policyProvider = {
                policyReads++
                policy
            },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING, emptySet())
        assertEquals(0, policyReads)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()
        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun cancelPendingStandby_invalidatesQueuedBankingStandbyAsync() {
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.scheduleBankingStandbyAsync(context, BANKING)
        assertTrue(scheduler.pending != null)

        // Cancel before the 0ms banking runnable runs (e.g., onUnbind / onDestroy / cloak exit).
        OnDemandA11yController.cancelPendingStandby()
        scheduler.runPending()

        assertEquals(0, disableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun scheduleBankingStandbyAsync_doesNotFailWhenSchedulerRejectsPost() {
        var disableCalls = 0
        val rejectingScheduler = object : OnDemandA11yController.StandbyScheduler {
            override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean = false
            override fun removeCallbacks(runnable: Runnable) {}
        }
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            scheduler = rejectingScheduler,
            foregroundProvider = { BANKING },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.scheduleBankingStandbyAsync(context, BANKING)
        assertEquals(BANKING, OnDemandA11yController.lastObservedForegroundOrNull())
        assertEquals(0, disableCalls)
    }

    @Test
    fun wordShieldAllApps_onLauncher_cancelsPendingStandbyAndDoesNotEnterStandby() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.ALL_APPS
            )
        )
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { LAUNCHER },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        assertNull(scheduler.pending)
        scheduler.runPending()
        assertEquals(0, disableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun wordShieldAllApps_onBankingApp_stillEntersImmediateStandby() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.ALL_APPS
            )
        )
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()
        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun wordShieldSmartAuto_onLauncher_keeps600msStandbyDelay() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        assertEquals(600L, scheduler.lastDelayMs)
        assertTrue(scheduler.pending != null)
    }

    @Test
    fun wordShieldAllApps_onHisn_avoidsStandbyChurnAndLauncherReevaluateSchedulesWhenSwitchedToSmartAuto() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.ALL_APPS
            )
        )
        var disableCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { HISN },
            disable = {
                disableCalls++
                true
            }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, HISN)
        assertNull(scheduler.pending)
        scheduler.runPending()
        assertEquals(0, disableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))

        policy = policy.copy(
            wordShieldConfig = policy.wordShieldConfig.copy(scopeMode = WordShieldScopeMode.SMART_AUTO)
        )
        OnDemandA11yController.reevaluateStandbyIfIdleOnLauncher(context, LAUNCHER)
        assertEquals(600L, scheduler.lastDelayMs)
        assertTrue(scheduler.pending != null)
    }

    @Test
    fun enterIfIdle_abortsStandbyWhenNonLauncherOverlayMasksTargetedUsageActivity() {
        val overlayPkg = "com.vendor.unknownoverlay"
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        var disableCalls = 0
        var usageLookupCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { overlayPkg },
            latestUsageForeground = {
                usageLookupCalls++
                "com.android.chrome"
            },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.onForegroundObservedByA11y(context, overlayPkg)
        scheduler.runPending()

        assertEquals(1, usageLookupCalls)
        assertEquals(0, disableCalls)
        assertFalse(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun enterIfIdle_stillEntersStandbyImmediatelyForBankingAndLauncherEvenIfUsageLagsOnTarget() {
        policy = policy.copy(
            wordShieldConfig = WordShieldConfig(
                isEnabled = true,
                blockedWords = listOf("word"),
                scopeMode = WordShieldScopeMode.SMART_AUTO
            )
        )
        var disableCalls = 0
        var usageLookupCalls = 0
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { BANKING },
            latestUsageForeground = {
                usageLookupCalls++
                "com.android.chrome"
            },
            disable = {
                disableCalls++
                true
            }
        )

        OnDemandA11yController.onForegroundObservedByA11y(context, BANKING)
        assertEquals(0L, scheduler.lastDelayMs)
        scheduler.runPending()
        assertEquals(0, usageLookupCalls)
        assertEquals(1, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))

        OnDemandA11yController.clearStandbyState(context)
        OnDemandA11yController.deps = OnDemandA11yController.deps.copy(
            foregroundProvider = { LAUNCHER }
        )
        OnDemandA11yController.onForegroundObservedByA11y(context, LAUNCHER)
        scheduler.runPending()
        assertEquals(0, usageLookupCalls)
        assertEquals(2, disableCalls)
        assertTrue(OnDemandA11yController.isStandbyDormant(context))
    }

    @Test
    fun requiresAccessibilityForPackage_delegatesToExtraModulesWhileExemptingBankingLauncherAndSystem() {
        try {
            com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry.clearForTesting()
            com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry.register(
                object : com.drmohammed.antiporn.accessibility.core.HisnAccessibilityModule {
                    override val moduleId = "extra_scoped_test"
                    override val priority = 99
                    override val requirementReason =
                        com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason.CUSTOM_SHIELD
                    override fun isRequired(policy: DevicePolicyBundle, sdkInt: Int) = true
                    override fun requiresAccessibilityForPackage(
                        context: Context,
                        policy: DevicePolicyBundle,
                        packageName: String
                    ): Boolean? = packageName == "com.extra.target"
                }
            )

            assertTrue(requires("com.extra.target"))
            assertFalse(requires("com.other.unscoped"))
            assertFalse(requires(BANKING))
            assertFalse(requires(LAUNCHER))
            assertFalse(requires("com.android.systemui"))
            assertFalse(requires(context.packageName))
            assertFalse(requires("android"))
        } finally {
            com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry.clearForTesting()
        }
    }
}
