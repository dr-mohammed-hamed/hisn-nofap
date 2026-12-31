package com.drmohammed.antiporn.accessibility

import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppEventBusTest {

    private fun createDummyContext() = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    @Test
    fun testEventBusAccessibilityStateTransitions() {
        val bus = ForegroundAppEventBus(createDummyContext())

        assertFalse(bus.isAccessibilityActive.value)
        assertNull(bus.activePackage.value)

        bus.setAccessibilityActive(true)
        assertTrue(bus.isAccessibilityActive.value)

        bus.setAccessibilityActive(false)
        assertFalse(bus.isAccessibilityActive.value)
    }

    @Test
    fun testEmitUpdatesActivePackageStateFlow() {
        val bus = ForegroundAppEventBus(createDummyContext())

        bus.emitFromAccessibility("com.google.android.youtube", "HomeActivity")
        assertEquals("com.google.android.youtube", bus.activePackage.value)

        bus.emitFromFallbackWatcher("com.android.chrome")
        assertEquals("com.android.chrome", bus.activePackage.value)
    }

    @Test
    fun testFallbackEventsDroppedWhenAccessibilityActive() {
        val bus = ForegroundAppEventBus(createDummyContext())

        bus.setAccessibilityActive(true)
        bus.emitFromAccessibility("com.google.android.youtube", "HomeActivity")
        assertEquals("com.google.android.youtube", bus.activePackage.value)

        // Stale event from fallback watcher must be dropped
        bus.emitFromFallbackWatcher("com.instagram.android")
        assertEquals("com.google.android.youtube", bus.activePackage.value)
    }

    @Test
    fun nonTargetedWaqfaHousekeeping_isNotDroppedBySamePackageOrOwnPackageEvents() {
        val bus = ForegroundAppEventBus(createDummyContext())
        val pendingTasks = mutableListOf<Runnable>()
        val evaluated = mutableListOf<Pair<String, Boolean>>()

        bus.waqfaConfigProviderForTesting = {
            WaqfaConfig(isEnabled = true, targetPackages = setOf("com.instagram.android"))
        }
        bus.waqfaHousekeepingExecutorOverride = java.util.concurrent.Executor { pendingTasks.add(it) }
        bus.waqfaEvaluatorForTesting = { pkg, isChanged, _, _ -> evaluated.add(pkg to isChanged) }

        // 1. Targeted app runs synchronously (0ms)
        bus.emitFromAccessibility("com.instagram.android", "MainActivity")
        assertEquals(listOf("com.instagram.android" to true), evaluated)
        assertTrue(pendingTasks.isEmpty())

        // 2. Leave to non-targeted app -> queued onto background housekeeping executor
        bus.emitFromAccessibility("com.whatsapp", "HomeActivity")
        assertEquals(1, pendingTasks.size)

        // 3. Same-package duplicate (!isChanged) and own-package transition arrive before housekeeping runs
        bus.emitFromAccessibility("com.whatsapp", "ChatActivity")
        bus.emitFromAccessibility("com.drmohammed.antiporn", "MainActivity")
        assertEquals(1, pendingTasks.size)

        // 4. Queued housekeeping MUST still execute so Waqfa session pauses / starts exit grace
        pendingTasks.removeAt(0).run()
        assertEquals(
            listOf("com.instagram.android" to true, "com.whatsapp" to true),
            evaluated
        )
    }

    @Test
    fun queuedNonTargetedHousekeeping_isDroppedWhenUserReturnsToTargetedApp() {
        val bus = ForegroundAppEventBus(createDummyContext())
        val pendingTasks = mutableListOf<Runnable>()
        val evaluated = mutableListOf<String>()

        bus.waqfaConfigProviderForTesting = {
            WaqfaConfig(isEnabled = true, targetPackages = setOf("com.instagram.android"))
        }
        bus.waqfaHousekeepingExecutorOverride = java.util.concurrent.Executor { pendingTasks.add(it) }
        bus.waqfaEvaluatorForTesting = { pkg, _, _, _ -> evaluated.add(pkg) }

        bus.emitFromAccessibility("com.whatsapp", "HomeActivity")
        assertEquals(1, pendingTasks.size)

        // User immediately switches back to targeted app before WhatsApp housekeeping starts
        bus.emitFromAccessibility("com.instagram.android", "MainActivity")
        assertEquals(listOf("com.instagram.android"), evaluated)

        // Stale WhatsApp housekeeping must be dropped cleanly
        pendingTasks.removeAt(0).run()
        assertEquals(listOf("com.instagram.android"), evaluated)
    }

    @Test
    fun syncTargetedEvaluation_reconcilesIfNewerForegroundArrivesMidEvaluation() {
        val bus = ForegroundAppEventBus(createDummyContext())
        val reconciled = mutableListOf<String>()
        var injectedNestedTransition = false

        bus.waqfaConfigProviderForTesting = {
            WaqfaConfig(isEnabled = true, targetPackages = setOf("com.instagram.android"))
        }
        bus.waqfaHousekeepingExecutorOverride = java.util.concurrent.Executor { /* hold */ }
        bus.waqfaEvaluatorForTesting = { pkg, _, _, _ ->
            if (pkg == "com.instagram.android" && !injectedNestedTransition) {
                injectedNestedTransition = true
                // Simulate concurrent transition to non-targeted app mid-evaluation
                bus.emitFromAccessibility("com.whatsapp", "HomeActivity")
            }
        }
        bus.waqfaReconcilerForTesting = { pkg, _ -> reconciled.add(pkg) }

        bus.emitFromAccessibility("com.instagram.android", "MainActivity")
        assertEquals(listOf("com.whatsapp"), reconciled)
    }

    @Test
    fun waqfaReconciliation_runsInFinallyWhenEvaluatorThrows_andIgnoresTrailingOwnPackageEvent() {
        val bus = ForegroundAppEventBus(createDummyContext())
        val pendingTasks = mutableListOf<Runnable>()
        val reconciled = mutableListOf<String>()
        var injected = false

        bus.waqfaConfigProviderForTesting = {
            WaqfaConfig(isEnabled = true, targetPackages = setOf("com.instagram.android"))
        }
        bus.waqfaHousekeepingExecutorOverride = java.util.concurrent.Executor { pendingTasks.add(it) }
        bus.waqfaReconcilerForTesting = { pkg, _ -> reconciled.add(pkg) }
        bus.waqfaEvaluatorForTesting = { pkg, _, _, _ ->
            if (pkg == "com.whatsapp" && !injected) {
                injected = true
                // Newer targeted app arrives, followed immediately by ownPkg overlay
                bus.emitFromAccessibility("com.instagram.android", "MainActivity")
                bus.emitFromAccessibility("com.drmohammed.antiporn", "OverlayActivity")
                throw IllegalStateException("Simulated Waqfa failure mid-housekeeping")
            }
        }

        bus.emitFromAccessibility("com.whatsapp", "HomeActivity")
        assertEquals(1, pendingTasks.size)

        // Even though evaluator throws and latest raw snapshot is ownPkg, finally must reconcile to Instagram
        pendingTasks.removeAt(0).run()
        assertEquals(listOf("com.instagram.android"), reconciled)
    }
}
