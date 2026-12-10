package com.drmohammed.antiporn.appschedule

import com.drmohammed.antiporn.appmanager.domain.ManagedAppStateAggregator
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.AppSchedulePolicySanitizer
import com.drmohammed.antiporn.ui.accountability.AppScheduleUpdateOutcome
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerStateReducer
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSchedulePolicySanitizationTest {

    private val yt = "com.google.android.youtube"
    private val ig = "com.instagram.android"
    private val guardianWindow = AppScheduleWindow(20 * 60, 5 * 60)
    private val wardWindow = AppScheduleWindow(9 * 60, 12 * 60)

    @Test
    fun `sanitizeForWard reverts completely when selfControlAppsAllowed is false`() {
        val current = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = false,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val candidate = current.copy(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = false,
                appSchedules = mapOf(ig to listOf(wardWindow))
            )
        )

        val sanitized = AppSchedulePolicySanitizer.sanitizeForWard(candidate, current)
        assertEquals(current.appScheduleConfig.normalized(), sanitized)
    }

    @Test
    fun `sanitizeForWard prevents ward from removing or disabling guardian locked schedule`() {
        val current = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow)),
                guardianLockedSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        // Ward tries to disable config and replace yt schedule with disabled or empty
        val candidate = current.copy(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = false,
                appSchedules = mapOf(yt to listOf(guardianWindow.copy(isEnabled = false))),
                guardianLockedSchedules = emptyMap()
            )
        )

        val sanitized = AppSchedulePolicySanitizer.sanitizeForWard(candidate, current)
        assertTrue(sanitized.isEnabled)
        assertTrue(sanitized.appSchedules[yt]?.contains(guardianWindow) == true)
        assertEquals(current.appScheduleConfig.guardianLockedSchedules, sanitized.guardianLockedSchedules)
    }

    @Test
    fun `sanitizeForWard allows ward to add personal schedule on unlocked app`() {
        val current = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow)),
                guardianLockedSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val candidate = current.copy(
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(
                    yt to listOf(guardianWindow),
                    ig to listOf(wardWindow)
                )
            )
        )

        val sanitized = AppSchedulePolicySanitizer.sanitizeForWard(candidate, current)
        assertEquals(listOf(guardianWindow), sanitized.appSchedules[yt])
        assertEquals(listOf(wardWindow), sanitized.appSchedules[ig])
    }

    @Test
    fun `preserveWardSchedulesOnEqualVersion retains ward schedules while keeping guardian schedules`() {
        val current = DevicePolicyBundle(
            version = 5L,
            isSupervised = true,
            isSelfControlAllowed = true,
            selfControlAppsAllowed = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(
                    yt to listOf(guardianWindow),
                    ig to listOf(wardWindow)
                ),
                guardianLockedSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val cloud = current.copy(
            version = 5L,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow)),
                guardianLockedSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )

        val preserved = AppSchedulePolicySanitizer.preserveWardSchedulesOnEqualVersion(
            current = current,
            effectiveCloudPolicy = cloud,
            candidateCloudVersion = 5L,
            isFromGuardian = true
        )
        assertNotNull(preserved)
        assertEquals(listOf(guardianWindow), preserved?.appSchedules?.get(yt))
        assertEquals(listOf(wardWindow), preserved?.appSchedules?.get(ig))
    }

    @Test
    fun `sanitizeForWard ignores disabled guardianPolicySnapshot schedule config`() {
        val snapshotBundle = DevicePolicyBundle(
            isSupervised = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = false,
                appSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val current = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = true,
            guardianPolicySnapshot = snapshotBundle.toJson(),
            appScheduleConfig = AppScheduleConfig(isEnabled = false)
        )
        val candidate = current.copy(
            appScheduleConfig = AppScheduleConfig(isEnabled = false)
        )

        val sanitized = AppSchedulePolicySanitizer.sanitizeForWard(candidate, current)
        assertFalse(sanitized.isEnabled)
    }

    @Test
    fun `sanitizeForWard enforces enabled guardianPolicySnapshot schedule windows`() {
        val snapshotBundle = DevicePolicyBundle(
            isSupervised = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val current = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = true,
            guardianPolicySnapshot = snapshotBundle.toJson(),
            appScheduleConfig = snapshotBundle.appScheduleConfig
        )
        val candidate = current.copy(
            appScheduleConfig = AppScheduleConfig(isEnabled = false)
        )

        val sanitized = AppSchedulePolicySanitizer.sanitizeForWard(candidate, current)
        assertTrue(sanitized.isEnabled)
        assertEquals(listOf(guardianWindow), sanitized.appSchedules[yt])
    }

    @Test
    fun `updateAppScheduleWindows preserves up to 4 windows with custom daysOfWeekMask`() {
        val aggregator = ManagedAppStateAggregator()
        val state = RemoteAppManagerUiState(isLocalMode = true)
        val w1 = AppScheduleWindow(9 * 60, 12 * 60, daysOfWeekMask = 0x1F)
        val w2 = AppScheduleWindow(14 * 60, 16 * 60, daysOfWeekMask = 0x05)
        val w3 = AppScheduleWindow(20 * 60, 22 * 60, daysOfWeekMask = 0x7F)
        val w4 = AppScheduleWindow(23 * 60, 5 * 60, daysOfWeekMask = 0x60)

        val outcome = RemoteAppManagerStateReducer.updateAppScheduleWindows(
            state = state,
            packageName = ig,
            windows = listOf(w1, w2, w3, w4),
            aggregator = aggregator
        )
        assertTrue(outcome is AppScheduleUpdateOutcome.Applied)
        val applied = (outcome as AppScheduleUpdateOutcome.Applied).newState
        assertEquals(listOf(w1, w2, w3, w4), applied.appSchedules[ig])
    }

    @Test
    fun `updateAppScheduleWindows caps windows at MAX_WINDOWS_PER_APP`() {
        val aggregator = ManagedAppStateAggregator()
        val state = RemoteAppManagerUiState(isLocalMode = true)
        val fiveWindows = listOf(
            AppScheduleWindow(8 * 60, 9 * 60),
            AppScheduleWindow(10 * 60, 11 * 60),
            AppScheduleWindow(12 * 60, 13 * 60),
            AppScheduleWindow(14 * 60, 15 * 60),
            AppScheduleWindow(16 * 60, 17 * 60)
        )

        val outcome = RemoteAppManagerStateReducer.updateAppScheduleWindows(
            state = state,
            packageName = ig,
            windows = fiveWindows,
            aggregator = aggregator
        )
        assertTrue(outcome is AppScheduleUpdateOutcome.Applied)
        val applied = (outcome as AppScheduleUpdateOutcome.Applied).newState
        assertEquals(AppScheduleConfig.MAX_WINDOWS_PER_APP, applied.appSchedules[ig]?.size)
    }

    @Test
    fun `updateAppScheduleWindows protects guardian locked window while allowing extra window`() {
        val aggregator = ManagedAppStateAggregator()
        val lockedPolicy = DevicePolicyBundle(
            isSupervised = true,
            selfControlAppsAllowed = true,
            appScheduleConfig = AppScheduleConfig(
                isEnabled = true,
                appSchedules = mapOf(yt to listOf(guardianWindow)),
                guardianLockedSchedules = mapOf(yt to listOf(guardianWindow))
            )
        )
        val state = RemoteAppManagerUiState(
            isLocalMode = true,
            currentPolicy = lockedPolicy,
            appSchedules = mapOf(yt to listOf(guardianWindow))
        )

        val removeLockedOutcome = RemoteAppManagerStateReducer.updateAppScheduleWindows(
            state = state,
            packageName = yt,
            windows = listOf(wardWindow),
            aggregator = aggregator
        )
        assertTrue(removeLockedOutcome is AppScheduleUpdateOutcome.GuardianWindowProtected)

        val addExtraOutcome = RemoteAppManagerStateReducer.updateAppScheduleWindows(
            state = state,
            packageName = yt,
            windows = listOf(guardianWindow, wardWindow),
            aggregator = aggregator
        )
        assertTrue(addExtraOutcome is AppScheduleUpdateOutcome.Applied)
        val applied = (addExtraOutcome as AppScheduleUpdateOutcome.Applied).newState
        assertEquals(listOf(guardianWindow, wardWindow), applied.appSchedules[yt])
    }
}
