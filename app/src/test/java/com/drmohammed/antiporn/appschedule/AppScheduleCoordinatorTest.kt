package com.drmohammed.antiporn.appschedule

import com.drmohammed.antiporn.appschedule.engine.AppScheduleAlarmScheduler
import com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class AppScheduleCoordinatorTest {

    private lateinit var context: FakeTestApplicationContext
    private val utc = ZoneId.of("UTC")
    private val yt = "com.google.android.youtube"

    private var scheduledAlarmEpoch: Long? = null
    private var alarmCancelled = false

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, min: Int): Long =
        LocalDateTime.of(year, month, day, hour, min).atZone(utc).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        scheduledAlarmEpoch = null
        alarmCancelled = false
        AppScheduleAlarmScheduler.scheduleOverride = { trigger -> scheduledAlarmEpoch = trigger }
        AppScheduleAlarmScheduler.cancelOverride = { alarmCancelled = true }
    }

    @After
    fun tearDown() {
        AppScheduleAlarmScheduler.scheduleOverride = null
        AppScheduleAlarmScheduler.cancelOverride = null
    }

    private fun newCoordinator(
        nowEpoch: Long,
        frozenSet: MutableSet<String> = mutableSetOf(),
        acquiredMap: MutableMap<String, Long> = mutableMapOf(),
        releasedList: MutableList<String> = mutableListOf(),
        immunePackages: Set<String> = emptySet()
    ): AppScheduleCoordinator {
        return AppScheduleCoordinator(context).apply {
            nowEpochProvider = { nowEpoch }
            zoneIdProvider = { utc }
            immunePackageChecker = { pkg -> pkg in immunePackages }
            appLabelProvider = { pkg -> pkg }
            activeScheduleFrozenQuery = { frozenSet.toList() }
            activeScheduleLeaseEndProvider = { pkg -> acquiredMap[pkg] }
            freezeAcquireProvider = { pkg, _, untilEpoch ->
                acquiredMap[pkg] = untilEpoch
                frozenSet.add(pkg)
                true
            }
            freezeReleaseProvider = { pkg ->
                releasedList.add(pkg)
                frozenSet.remove(pkg)
                true
            }
            inventorySyncProvider = {}
        }
    }

    @Test
    fun `reconcileSync freezes app inside 20-00 to 05-00 window and schedules next alarm for 05-00`() {
        val now = epoch(2026, 6, 15, 21, 0)
        val expectedEnd = epoch(2026, 6, 16, 5, 0)
        val acquired = mutableMapOf<String, Long>()
        val coordinator = newCoordinator(nowEpoch = now, acquiredMap = acquired)

        val policy = DevicePolicyBundle(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
            )
        )
        coordinator.reconcileSync(policy)

        assertEquals(expectedEnd, acquired[yt])
        assertEquals(expectedEnd, scheduledAlarmEpoch)
    }

    @Test
    fun `reconcileSync releases app outside window and schedules next alarm for 20-00`() {
        val now = epoch(2026, 6, 15, 12, 0)
        val expectedNextStart = epoch(2026, 6, 15, 20, 0)
        val frozen = mutableSetOf(yt)
        val released = mutableListOf<String>()
        val coordinator = newCoordinator(nowEpoch = now, frozenSet = frozen, releasedList = released)

        val policy = DevicePolicyBundle(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
            )
        )
        coordinator.reconcileSync(policy)

        assertTrue(yt in released)
        assertFalse(yt in frozen)
        assertEquals(expectedNextStart, scheduledAlarmEpoch)
    }

    @Test
    fun `reconcileSync skips immune packages even if present in schedule config`() {
        val now = epoch(2026, 6, 15, 21, 0)
        val acquired = mutableMapOf<String, Long>()
        val coordinator = newCoordinator(
            nowEpoch = now,
            acquiredMap = acquired,
            immunePackages = setOf(yt)
        )

        val policy = DevicePolicyBundle(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
            )
        )
        coordinator.reconcileSync(policy)

        assertTrue(acquired.isEmpty())
    }

    @Test
    fun `reconcileSync releases previously frozen app when schedule is removed from policy`() {
        val now = epoch(2026, 6, 15, 21, 0)
        val frozen = mutableSetOf(yt)
        val released = mutableListOf<String>()
        val coordinator = newCoordinator(nowEpoch = now, frozenSet = frozen, releasedList = released)

        coordinator.reconcileSync(DevicePolicyBundle(appScheduleConfig = AppScheduleConfig()))

        assertTrue(yt in released)
        assertTrue(alarmCancelled)
    }

    @Test
    fun `teardownAll cancels scheduled transition alarm`() {
        val coordinator = newCoordinator(nowEpoch = epoch(2026, 6, 15, 21, 0))
        coordinator.teardownAll()
        assertTrue(alarmCancelled)
    }

    @Test
    fun `onPackageRemovedSync releases package without re-acquiring schedule lease`() {
        val now = epoch(2026, 6, 15, 21, 0)
        val frozen = mutableSetOf(yt)
        val acquired = mutableMapOf<String, Long>()
        val released = mutableListOf<String>()
        val coordinator = newCoordinator(nowEpoch = now, frozenSet = frozen, acquiredMap = acquired, releasedList = released).apply {
            policyProvider = {
                DevicePolicyBundle(
                    appScheduleConfig = AppScheduleConfig(
                        isEnabled = true,
                        appSchedules = mapOf(yt to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
                    )
                )
            }
        }

        coordinator.onPackageRemovedSync(yt)

        assertTrue(yt in released)
        assertFalse(yt in frozen)
        assertTrue(acquired.isEmpty())
    }

    @Test
    fun `reconcileSync skips redundant freezeAcquire and inventorySync when already frozen with same endEpoch`() {
        val now = epoch(2026, 6, 15, 21, 0)
        val expectedEnd = epoch(2026, 6, 16, 5, 0)
        val frozen = mutableSetOf(yt)
        var acquireCalls = 0
        var inventorySyncCalls = 0
        val coordinator = newCoordinator(nowEpoch = now, frozenSet = frozen).apply {
            activeScheduleLeaseEndProvider = { pkg -> if (pkg == yt) expectedEnd else null }
            freezeAcquireProvider = { _, _, _ ->
                acquireCalls++
                true
            }
            inventorySyncProvider = { inventorySyncCalls++ }
        }

        val policy = DevicePolicyBundle(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(AppScheduleWindow(20 * 60, 5 * 60)))
            )
        )
        coordinator.reconcileSync(policy)

        assertEquals(0, acquireCalls)
        assertEquals(0, inventorySyncCalls)
    }
}
