package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WaqfaForegroundWatcherTest {

    private lateinit var dummyContext: DummyWatcherContext
    private lateinit var testScheduler: TestWatcherScheduler
    private lateinit var testBus: ForegroundAppEventBus

    private class TestWatcherScheduler : WatcherScheduler {
        val postedRunnables = mutableListOf<Runnable>()
        val delayedRunnables = mutableListOf<Pair<Runnable, Long>>()
        var removedCount = 0

        override fun post(runnable: Runnable) {
            postedRunnables.add(runnable)
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayedRunnables.add(runnable to delayMs)
        }

        override fun removeCallbacks(runnable: Runnable) {
            postedRunnables.removeAll { it == runnable }
            delayedRunnables.removeAll { it.first == runnable }
            removedCount++
        }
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

    private class DummyWatcherContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    @Before
    fun setUp() {
        dummyContext = DummyWatcherContext()
        testScheduler = TestWatcherScheduler()
        testBus = ForegroundAppEventBus(dummyContext)
        ForegroundAppEventBus.setInstance(testBus)
        AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = true)
    }

    @After
    fun tearDown() {
        AccessibilitySelfActivator.enableSilently(dummyContext, forceUncloak = true)
        ForegroundAppEventBus.setInstance(null)
        WaqfaForegroundWatcher.setInstance(null)
    }

    private fun createWatcher(config: WaqfaConfig = WaqfaConfig(isEnabled = true, targetPackages = setOf("com.youtube.app"))): WaqfaForegroundWatcher {
        return WaqfaForegroundWatcher(
            context = dummyContext,
            checkIntervalMs = 400L,
            injectedUsageStatsManager = null,
            injectedEventBus = testBus,
            injectedScheduler = testScheduler,
            sessionManagerProvider = null,
            configProvider = { config }
        )
    }

    @Test
    fun computeOnDemandPollDelayMs_returnsFastIntervalWithinWakeWindowAndSteadyAfterStop() {
        val watcher = createWatcher()
        watcher.start()
        watcher.onScreenStateChanged(true)

        assertEquals(
            WaqfaForegroundWatcher.ON_DEMAND_FAST_POLL_INTERVAL_MS,
            watcher.computeOnDemandPollDelayMs()
        )

        watcher.stop()
        assertEquals(
            WaqfaForegroundWatcher.ON_DEMAND_STEADY_POLL_INTERVAL_MS,
            watcher.computeOnDemandPollDelayMs()
        )
    }

    @Test
    fun evaluateForegroundPackage_ignoresStaleGenerationOrStoppedWatcher() {
        val watcher = createWatcher()
        watcher.start()
        watcher.onScreenStateChanged(true)
        watcher.stop()

        // Should be a safe no-op when stopped
        watcher.evaluateForegroundPackage(WaqfaConfig(isEnabled = true, targetPackages = setOf("com.youtube.app")))
        assertFalse(watcher.isRunning)
        assertEquals("", watcher.lastForegroundPackage)
    }

    @Test
    fun onScreenStateChanged_postsImmediateCheckRunnableWhenScreenTurnsOn() {
        val watcher = createWatcher()
        watcher.start()
        testScheduler.postedRunnables.clear()

        watcher.onScreenStateChanged(true)

        assertTrue(watcher.isScreenOn)
        assertEquals(1, testScheduler.postedRunnables.size)
    }

    @Test
    fun isPollLoopHealthy_reflectsRunningScreenAndStaleness_andEnsureRunningRecovers() {
        val watcher = createWatcher()
        assertFalse(watcher.isPollLoopHealthy())

        watcher.start()
        watcher.onScreenStateChanged(false)
        assertTrue(watcher.isPollLoopHealthy())

        watcher.onScreenStateChanged(true)
        assertTrue(watcher.isPollLoopHealthy())

        // Simulate a stalled poll loop
        watcher.lastPollMonoMs = 1L
        assertFalse(watcher.isPollLoopHealthy(maxStaleMs = 12_000L))

        testScheduler.postedRunnables.clear()
        watcher.ensureRunningAndSyncScreenState()
        assertTrue(watcher.isPollLoopHealthy(maxStaleMs = 12_000L))
        assertEquals(1, testScheduler.postedRunnables.size)
    }

    @Test
    fun ensureRunningAndSyncScreenState_startsStoppedWatcher() {
        val watcher = createWatcher()
        assertFalse(watcher.isRunning)

        watcher.ensureRunningAndSyncScreenState()
        assertTrue(watcher.isRunning)
    }

    @Test
    fun notifyConfigChanged_restartsFastPollingWhenWakePending() {
        val watcher = createWatcher(WaqfaConfig(isEnabled = false, targetPackages = emptySet()))
        testBus.setAccessibilityActive(false)
        watcher.start()
        watcher.onScreenStateChanged(true)
        testScheduler.postedRunnables.clear()

        val fakePrefs = FakePrefs()
        val standbyScheduler = object : com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.StandbyScheduler {
            var r: Runnable? = null
            override fun postDelayed(runnable: Runnable, delayMs: Long): Boolean {
                r = runnable
                return true
            }
            override fun removeCallbacks(runnable: Runnable) {
                if (r === runnable) r = null
            }
        }
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.deps =
            com.drmohammed.antiporn.accessibility.control.OnDemandDeps(
                canWriteSecure = { true },
                hasUsageStats = { true },
                sdkInt = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
                accessibilityRequired = { true },
                launcherCheck = { _, _ -> false },
                bankingCheck = { false },
                cloaked = { false },
                policyProvider = {
                    com.drmohammed.antiporn.core.model.DevicePolicyBundle.defaultPolicy().copy(
                        waqfaConfig = WaqfaConfig(
                            isEnabled = true,
                            useInstantAccessibilityMode = true,
                            targetPackages = setOf("com.youtube.app")
                        )
                    )
                },
                prefsProvider = { fakePrefs },
                bootCount = { 1 },
                scheduler = standbyScheduler,
                foregroundProvider = { "com.android.calculator2" },
                disable = { true },
                enable = { true },
                wakeWatcher = { },
                recorder = { _, _, _, _ -> }
            )
        try {
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                .onForegroundObservedByA11y(dummyContext, "com.android.calculator2")
            standbyScheduler.r?.run()
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                .onForegroundObservedByUsageStats(dummyContext, "com.youtube.app")
            assertTrue(com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isWakePending())

            testScheduler.postedRunnables.clear()
            watcher.notifyConfigChanged()
            assertEquals(1, testScheduler.postedRunnables.size)
            assertEquals(
                WaqfaForegroundWatcher.ON_DEMAND_FAST_POLL_INTERVAL_MS,
                watcher.computeOnDemandPollDelayMs()
            )
        } finally {
            com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.resetForTesting()
        }
    }
}
