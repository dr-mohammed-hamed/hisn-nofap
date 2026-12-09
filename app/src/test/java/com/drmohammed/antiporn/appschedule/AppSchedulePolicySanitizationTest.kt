package com.drmohammed.antiporn.appschedule

import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.AppSchedulePolicySanitizer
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
}
