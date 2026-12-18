package com.drmohammed.antiporn.ai.core.pipeline

import android.content.Context
import android.content.ContextWrapper
import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
