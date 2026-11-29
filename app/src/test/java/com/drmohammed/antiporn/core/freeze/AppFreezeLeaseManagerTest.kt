package com.drmohammed.antiporn.core.freeze

import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppFreezeLeaseManagerTest {

    private lateinit var context: FakeTestApplicationContext
    private var nowEpochMs = 1_790_000_000_000L
    private val dpmCalls = mutableListOf<Pair<String, Boolean>>()
    private val alarmCalls = mutableListOf<Pair<String, Long?>>()
    private var externalConstraint = false
    private val immunePackages = mutableSetOf("com.drmohammed.antiporn", "com.android.launcher3", "com.google.android.inputmethod.latin")

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        FreezeLeaseStore.resetMigrationFlagForTesting()
        dpmCalls.clear()
        alarmCalls.clear()
        externalConstraint = false
        nowEpochMs = 1_790_000_000_000L

        AppFreezeLeaseManager.nowEpochOverride = { nowEpochMs }
        AppFreezeLeaseManager.dpmSuspendOverride = { _, pkg, suspend ->
            dpmCalls.add(pkg to suspend)
            true
        }
        AppFreezeLeaseManager.externalConstraintOverride = { _, _ -> externalConstraint }
        AppFreezeLeaseManager.immuneCheckOverride = { _, pkg -> immunePackages.contains(pkg) }
        AppFreezeLeaseManager.alarmScheduleOverride = { _, pkg, trigger ->
            alarmCalls.add(pkg to trigger)
        }
    }

    @After
    fun tearDown() {
        AppFreezeLeaseManager.nowEpochOverride = null
        AppFreezeLeaseManager.dpmSuspendOverride = null
        AppFreezeLeaseManager.externalConstraintOverride = null
        AppFreezeLeaseManager.immuneCheckOverride = null
        AppFreezeLeaseManager.alarmScheduleOverride = null
        FreezeLeaseStore.clearAll(context)
        FreezeLeaseStore.resetMigrationFlagForTesting()
    }

    @Test
    fun multiShieldLeaseIsolation_preventsWaqfaFromPrematurelyUnfreezingPageShield() {
        val pkg = "com.google.android.youtube"

        val waqfaLease = AppFreezeLeaseManager.acquireFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
            packageName = pkg,
            appName = "YouTube",
            durationMinutes = 5
        )
        assertNotNull(waqfaLease)

        val pageShieldLease = AppFreezeLeaseManager.acquireFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
            packageName = pkg,
            appName = "YouTube",
            durationMinutes = 15
        )
        assertNotNull(pageShieldLease)
        assertTrue(AppFreezeLeaseManager.isTemporarilyFrozen(context, pkg))
        assertTrue(AppFreezeLeaseManager.isFrozenByShield(context, FreezeLeaseStore.SHIELD_WAQFA, pkg))
        assertTrue(AppFreezeLeaseManager.isFrozenByShield(context, FreezeLeaseStore.SHIELD_PAGE_SHIELD, pkg))

        // Advance 6 minutes: Waqfa expires, PageShield still has 9 minutes remaining.
        nowEpochMs += 6 * 60_000L
        var waqfaNotified = false
        val releasedFirst = AppFreezeLeaseManager.releaseFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
            packageName = pkg
        ) { waqfaNotified = true }

        assertFalse("Package must NOT be unsuspended while PageShield lease is still active", releasedFirst)
        assertFalse(waqfaNotified)
        assertFalse(dpmCalls.any { !it.second })
        assertTrue(AppFreezeLeaseManager.isTemporarilyFrozen(context, pkg))
        assertEquals(pageShieldLease?.freezeEndEpochMs, alarmCalls.last().second)

        // Advance another 10 minutes: PageShield expires and zero leases/constraints remain.
        nowEpochMs += 10 * 60_000L
        var pageShieldNotified = false
        val releasedSecond = AppFreezeLeaseManager.releaseFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
            packageName = pkg
        ) { pageShieldNotified = true }

        assertTrue("Package MUST be unsuspended once last lease is released", releasedSecond)
        assertTrue(pageShieldNotified)
        assertTrue(dpmCalls.any { it.first == pkg && !it.second })
        assertFalse(AppFreezeLeaseManager.isTemporarilyFrozen(context, pkg))
    }

    @Test
    fun acquireFreezeLease_rejectsSelfLauncherAndActiveIme() {
        assertNull(
            AppFreezeLeaseManager.acquireFreezeLease(
                context = context,
                ownerShieldId = FreezeLeaseStore.SHIELD_WAQFA,
                packageName = "com.drmohammed.antiporn",
                appName = "Hisn",
                durationMinutes = 5
            )
        )
        assertNull(
            AppFreezeLeaseManager.acquireFreezeLease(
                context = context,
                ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
                packageName = "com.android.launcher3",
                appName = "Launcher",
                durationMinutes = 5
            )
        )
        assertNull(
            AppFreezeLeaseManager.acquireFreezeLease(
                context = context,
                ownerShieldId = FreezeLeaseStore.SHIELD_WORD_SHIELD,
                packageName = "com.google.android.inputmethod.latin",
                appName = "Gboard",
                durationMinutes = 5
            )
        )
        assertTrue("No DPM suspend calls should be made for immune packages", dpmCalls.isEmpty())
    }

    @Test
    fun releaseFreezeLease_keepsPackageSuspendedWhenExternalConstraintActive() {
        val pkg = "com.instagram.android"
        externalConstraint = true

        AppFreezeLeaseManager.acquireFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
            packageName = pkg,
            appName = "Instagram",
            durationMinutes = 10
        )

        val unsuspended = AppFreezeLeaseManager.releaseFreezeLease(
            context = context,
            ownerShieldId = FreezeLeaseStore.SHIELD_PAGE_SHIELD,
            packageName = pkg
        )
        assertFalse(unsuspended)
        assertFalse(dpmCalls.any { !it.second })
    }
}
