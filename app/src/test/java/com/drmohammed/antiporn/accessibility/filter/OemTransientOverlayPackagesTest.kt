package com.drmohammed.antiporn.accessibility.filter

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executor

class OemTransientOverlayPackagesTest {

    private val dummyContext: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
    }

    @Before
    fun setUp() {
        OemTransientOverlayPackages.clearForTesting()
    }

    @After
    fun tearDown() {
        OemTransientOverlayPackages.clearForTesting()
    }

    @Test
    fun isOemTransientOverlay_acceptsSystemAndUpdatedSystemApps_rejectsSideloadedSpoofs() {
        OemTransientOverlayPackages.isMainThread = { false }
        OemTransientOverlayPackages.applicationFlagsProvider = { _, pkg ->
            when (pkg) {
                "com.transsion.smartpanel" -> ApplicationInfo.FLAG_SYSTEM
                "com.miui.freeform" -> ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                "com.oplus.smartsidebar" -> 0 // Sideloaded spoof
                else -> null
            }
        }

        assertTrue(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertTrue(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.miui.freeform"))
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.oplus.smartsidebar"))
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.coloros.smartsidebar"))
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.example.notoem"))
    }

    @Test
    fun isOemTransientOverlay_coldCacheOnMainThreadFailsClosedAndDeduplicatesAsyncRefresh() {
        val pending = mutableListOf<Runnable>()
        var lookups = 0
        OemTransientOverlayPackages.isMainThread = { true }
        OemTransientOverlayPackages.asyncExecutor = Executor { pending.add(it) }
        OemTransientOverlayPackages.applicationFlagsProvider = { _, _ ->
            lookups++
            ApplicationInfo.FLAG_SYSTEM
        }

        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertEquals(0, lookups)
        assertEquals(1, pending.size)

        pending.removeAt(0).run()
        assertEquals(1, lookups)
        assertTrue(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
    }

    @Test
    fun isOemTransientOverlay_refreshesAfterTtlExpires() {
        var now = 10_000L
        var flags = ApplicationInfo.FLAG_SYSTEM
        var lookups = 0
        OemTransientOverlayPackages.clockMs = { now }
        OemTransientOverlayPackages.isMainThread = { false }
        OemTransientOverlayPackages.applicationFlagsProvider = { _, _ ->
            lookups++
            flags
        }

        assertTrue(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertEquals(1, lookups)

        now += OemTransientOverlayPackages.CACHE_TTL_MS - 1L
        flags = 0
        assertTrue(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertEquals(1, lookups)

        now += 2L
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(dummyContext, "com.transsion.smartpanel"))
        assertEquals(2, lookups)
    }

    @Test
    fun isOemTransientOverlay_withNullContextAndColdCacheFailsClosed() {
        assertFalse(OemTransientOverlayPackages.isOemTransientOverlay(null, "com.transsion.smartpanel"))
    }
}
