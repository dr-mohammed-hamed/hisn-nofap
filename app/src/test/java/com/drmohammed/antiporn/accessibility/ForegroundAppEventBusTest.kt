package com.drmohammed.antiporn.accessibility

import com.drmohammed.antiporn.accessibility.bus.ForegroundAppEventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppEventBusTest {

    @Test
    fun testEventBusAccessibilityStateTransitions() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        val bus = ForegroundAppEventBus(dummyContext)

        assertFalse(bus.isAccessibilityActive.value)
        assertNull(bus.activePackage.value)

        bus.setAccessibilityActive(true)
        assertTrue(bus.isAccessibilityActive.value)

        bus.setAccessibilityActive(false)
        assertFalse(bus.isAccessibilityActive.value)
    }

    @Test
    fun testEmitUpdatesActivePackageStateFlow() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        val bus = ForegroundAppEventBus(dummyContext)

        bus.emitFromAccessibility("com.google.android.youtube", "HomeActivity")
        assertEquals("com.google.android.youtube", bus.activePackage.value)

        bus.emitFromFallbackWatcher("com.android.chrome")
        assertEquals("com.android.chrome", bus.activePackage.value)
    }

    @Test
    fun testFallbackEventsDroppedWhenAccessibilityActive() {
        val dummyContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
        }
        val bus = ForegroundAppEventBus(dummyContext)

        bus.setAccessibilityActive(true)
        bus.emitFromAccessibility("com.google.android.youtube", "HomeActivity")
        assertEquals("com.google.android.youtube", bus.activePackage.value)

        // Stale event from fallback watcher must be dropped
        bus.emitFromFallbackWatcher("com.instagram.android")
        assertEquals("com.google.android.youtube", bus.activePackage.value)
    }
}
