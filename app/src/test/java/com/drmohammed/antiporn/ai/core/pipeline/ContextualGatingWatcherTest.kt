package com.drmohammed.antiporn.ai.core.pipeline

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ContextualGatingWatcherTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    @Test
    fun evaluatePackageDirectly_clearsStickyTargetWhenPipClosesOnSameForegroundPackage() {
        val bus = ForegroundAppEventBus(dummyContext)
        val transitions = mutableListOf<Pair<Boolean, String>>()
        val watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = { isTarget, pkg -> transitions.add(isTarget to pkg) },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg == "com.google.android.youtube" }
        )

        // Launcher with YouTube PiP visible -> target = true
        watcher.evaluatePackageDirectly(
            pkg = "com.oppo.launcher",
            visiblePackages = setOf("com.oppo.launcher", "com.google.android.youtube")
        )
        assertTrue(watcher.isTargetAppForeground)
        assertEquals(listOf(true to "com.oppo.launcher"), transitions)

        // YouTube PiP closed while foreground package remains Launcher -> target must clear to false!
        watcher.evaluatePackageDirectly(
            pkg = "com.oppo.launcher",
            visiblePackages = setOf("com.oppo.launcher")
        )
        assertFalse(watcher.isTargetAppForeground)
        assertEquals(
            listOf(true to "com.oppo.launcher", false to "com.oppo.launcher"),
            transitions
        )
    }

    @Test
    fun evaluatePackageDirectly_bankingAppAlwaysDisablesTargetEvenIfVisiblePackagesNonEmpty() {
        val bus = ForegroundAppEventBus(dummyContext)
        val watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = null,
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg == "com.google.android.youtube" }
        )

        watcher.evaluatePackageDirectly(
            pkg = "com.google.android.youtube",
            visiblePackages = setOf("com.google.android.youtube")
        )
        assertTrue(watcher.isTargetAppForeground)

        watcher.evaluatePackageDirectly(
            pkg = "com.egyptianbanks.instapay",
            visiblePackages = setOf("com.google.android.youtube")
        )
        assertFalse(watcher.isTargetAppForeground)
    }

    @Test
    fun evaluatePackageDirectly_windowIdChangeAndNoiseFilteringAndUnlockedCallback() {
        val bus = ForegroundAppEventBus(dummyContext)
        val notifications = mutableListOf<Triple<Boolean, String, Boolean>>()
        lateinit var watcher: ContextualGatingWatcher
        watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = { isTarget, pkg ->
                // Listener must run outside the watcher monitor lock.
                notifications.add(Triple(isTarget, pkg, !Thread.holdsLock(watcher)))
            },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg == "com.browser.first" }
        )

        watcher.evaluatePackageDirectly("com.browser.first", setOf("com.browser.first"), windowId = 1)
        // IME and soft keyboard noise must not change state or notify.
        watcher.evaluatePackageDirectly("com.google.android.inputmethod.latin", emptySet(), windowId = 99)
        watcher.evaluatePackageDirectly("com.other.ime", emptySet(), windowId = 100, isImeWindow = true)
        // Same package with a new windowId while targeted MUST notify.
        watcher.evaluatePackageDirectly("com.browser.first", setOf("com.browser.first"), windowId = 2)

        assertEquals(
            listOf(
                Triple(true, "com.browser.first", true),
                Triple(true, "com.browser.first", true)
            ),
            notifications
        )
        assertEquals(2, watcher.currentForegroundWindowId)
    }

    @Test
    fun reevaluateCurrentForeground_updatesTargetStateWhenCheckerFlipsForSamePackage() {
        val bus = ForegroundAppEventBus(dummyContext)
        bus.setAccessibilityActive(true)
        var targetEnabled = false
        val transitions = mutableListOf<Pair<Boolean, String>>()
        val watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = { isTarget, pkg -> transitions.add(isTarget to pkg) },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg == "com.browser.first" && targetEnabled }
        )

        watcher.start()
        try {
            watcher.evaluatePackageDirectly("com.browser.first", setOf("com.browser.first"), windowId = 11)
            assertFalse(watcher.isTargetAppForeground)
            assertTrue(transitions.isEmpty())

            targetEnabled = true
            watcher.reevaluateCurrentForeground()
            assertTrue(watcher.isTargetAppForeground)
            assertEquals(listOf(true to "com.browser.first"), transitions)

            targetEnabled = false
            watcher.reevaluateCurrentForeground()
            assertFalse(watcher.isTargetAppForeground)
            assertEquals(
                listOf(true to "com.browser.first", false to "com.browser.first"),
                transitions
            )
        } finally {
            watcher.stop()
        }
    }

    @Test
    fun windowId_propagatesFromForegroundAppEventBusToWatcher() {
        val bus = ForegroundAppEventBus(dummyContext)
        bus.setAccessibilityActive(true)
        val notifications = CopyOnWriteArrayList<Pair<Boolean, String>>()
        val firstNotification = CountDownLatch(1)
        val secondNotification = CountDownLatch(2)
        val watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = { isTarget, pkg ->
                notifications.add(isTarget to pkg)
                firstNotification.countDown()
                secondNotification.countDown()
            },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg == "com.browser.first" }
        )

        watcher.start()
        try {
            bus.emitFromAccessibility(
                packageName = "com.browser.first",
                className = "MainActivity",
                visiblePackages = setOf("com.browser.first"),
                windowId = 42
            )
            assertEquals(42, bus.activeWindowId.value)
            assertTrue("Timed out waiting for first event-bus callback", firstNotification.await(2, TimeUnit.SECONDS))
            assertTrue(watcher.isTargetAppForeground)
            assertEquals("com.browser.first", watcher.currentForegroundPackage)
            assertEquals(42, watcher.currentForegroundWindowId)

            bus.emitFromAccessibility(
                packageName = "com.browser.first",
                className = "DetailActivity",
                visiblePackages = setOf("com.browser.first"),
                windowId = 77
            )
            assertEquals(77, bus.activeWindowId.value)
            assertTrue("Timed out waiting for second windowId callback", secondNotification.await(2, TimeUnit.SECONDS))
            assertEquals(77, watcher.currentForegroundWindowId)
            assertEquals(
                listOf(true to "com.browser.first", true to "com.browser.first"),
                notifications.toList()
            )
        } finally {
            watcher.stop()
        }
    }

    @Test
    fun stop_preventsAnySubsequentCallbacks() {
        val bus = ForegroundAppEventBus(dummyContext)
        bus.setAccessibilityActive(true)
        val callbackCount = AtomicInteger(0)
        val watcher = ContextualGatingWatcher(
            context = dummyContext,
            checkIntervalMs = 1000L,
            onStateChanged = { _, _ -> callbackCount.incrementAndGet() },
            injectedUsageStatsManager = null,
            injectedEventBus = bus,
            targetCheckerOverride = { pkg -> pkg.startsWith("com.browser.") }
        )

        watcher.start()
        watcher.evaluatePackageDirectly("com.browser.first", setOf("com.browser.first"), windowId = 10)
        assertEquals(1, callbackCount.get())

        watcher.stop()
        watcher.evaluatePackageDirectly("com.browser.second", setOf("com.browser.second"), windowId = 20)
        watcher.reevaluateCurrentForeground()
        bus.emitFromAccessibility(
            packageName = "com.browser.third",
            className = "MainActivity",
            visiblePackages = setOf("com.browser.third"),
            windowId = 30
        )

        assertEquals(1, callbackCount.get())
        assertFalse(watcher.isTargetAppForeground)
        assertEquals("", watcher.currentForegroundPackage)
        assertEquals(-1, watcher.currentForegroundWindowId)
    }
}
