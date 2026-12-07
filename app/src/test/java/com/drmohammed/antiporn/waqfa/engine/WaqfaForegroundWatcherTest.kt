package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import android.content.ContextWrapper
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
}
