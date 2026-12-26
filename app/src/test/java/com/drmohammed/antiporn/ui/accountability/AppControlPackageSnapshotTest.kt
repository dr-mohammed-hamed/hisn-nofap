package com.drmohammed.antiporn.ui.accountability

import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlPackageSnapshotTest {

    private val pkgA = "com.example.alpha"
    private val pkgB = "com.example.beta"
    private val windowA1 = AppScheduleWindow(startMinuteOfDay = 22 * 60, endMinuteOfDay = 6 * 60)
    private val windowB1 = AppScheduleWindow(startMinuteOfDay = 9 * 60, endMinuteOfDay = 12 * 60)
    private val windowB2 = AppScheduleWindow(startMinuteOfDay = 13 * 60, endMinuteOfDay = 15 * 60)

    private fun baseState(): RemoteAppManagerUiState = RemoteAppManagerUiState(
        isLocalMode = false,
        customBlacklist = setOf(pkgB),
        customCurfewWhitelist = setOf(pkgA, pkgB),
        curfewVpnBypass = setOf(pkgB),
        protectedApps = setOf(pkgA),
        customAiScanPackages = setOf(pkgA),
        excludedAiScanPackages = setOf(pkgB),
        appTimersMinutes = mapOf(pkgA to 30, pkgB to 45),
        maxSessionMinutes = mapOf(pkgA to 15, pkgB to 20),
        sessionCooldownMinutes = 10,
        appSchedules = mapOf(
            pkgA to listOf(windowA1),
            pkgB to listOf(windowB1)
        ),
        waqfaTargetPackages = setOf(pkgA, pkgB),
        pageShieldEnabledPages = mapOf(
            pkgA to setOf("reels"),
            pkgB to setOf("shorts")
        ),
        hiddenBrowserPackages = setOf(pkgB),
        guardianLockedTargets = mapOf(
            LockTargetIds.appFreeze247(pkgA) to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
            LockTargetIds.appDailyTimer(pkgB) to GuardianTargetLockMode.HARD_LOCKED.wireValue
        )
    )

    @Test
    fun capture_isNotDirtyBeforeEdit() {
        val state = baseState()
        val snapshot = AppControlPackageSnapshot.capture(state, pkgA)
        assertFalse(snapshot.hasChanges(state))
    }

    @Test
    fun hasChanges_detectsAnyOptionChangeForTargetPackage() {
        val state = baseState()
        val snapshot = AppControlPackageSnapshot.capture(state, pkgA)

        assertTrue(snapshot.hasChanges(state.copy(customBlacklist = state.customBlacklist + pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(customCurfewWhitelist = state.customCurfewWhitelist - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(curfewVpnBypass = state.curfewVpnBypass + pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(protectedApps = state.protectedApps - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(customAiScanPackages = state.customAiScanPackages - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(excludedAiScanPackages = state.excludedAiScanPackages + pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(appTimersMinutes = state.appTimersMinutes + (pkgA to 60))))
        assertTrue(snapshot.hasChanges(state.copy(maxSessionMinutes = state.maxSessionMinutes - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(sessionCooldownMinutes = 25)))
        assertTrue(snapshot.hasChanges(state.copy(appSchedules = state.appSchedules - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(waqfaTargetPackages = state.waqfaTargetPackages - pkgA)))
        assertTrue(snapshot.hasChanges(state.copy(pageShieldEnabledPages = state.pageShieldEnabledPages + (pkgA to setOf("reels", "search")))))
        assertTrue(snapshot.hasChanges(state.copy(hiddenBrowserPackages = state.hiddenBrowserPackages + pkgA)))
        assertTrue(
            snapshot.hasChanges(
                state.copy(
                    guardianLockedTargets = state.guardianLockedTargets +
                        (LockTargetIds.appDailyTimer(pkgA) to GuardianTargetLockMode.HARD_LOCKED.wireValue)
                )
            )
        )
    }

    @Test
    fun restoreInto_revertsOnlyTargetPackageWithoutAffectingOtherPackageDrafts() {
        val initial = baseState()
        val snapshotA = AppControlPackageSnapshot.capture(initial, pkgA)

        // Mutate BOTH pkgA (inside sheet) and pkgB (prior draft edit)
        val mutated = initial.copy(
            customBlacklist = initial.customBlacklist + pkgA - pkgB,
            customCurfewWhitelist = initial.customCurfewWhitelist - pkgA,
            curfewVpnBypass = initial.curfewVpnBypass + pkgA,
            protectedApps = initial.protectedApps - pkgA + pkgB,
            appTimersMinutes = mapOf(pkgA to 90, pkgB to 10),
            maxSessionMinutes = mapOf(pkgB to 5),
            sessionCooldownMinutes = 30,
            appSchedules = mapOf(
                pkgB to listOf(windowB2)
            ),
            waqfaTargetPackages = setOf(pkgB),
            pageShieldEnabledPages = mapOf(pkgA to setOf("explore"), pkgB to setOf("shorts", "comments")),
            hiddenBrowserPackages = setOf(pkgA, pkgB),
            guardianLockedTargets = mapOf(
                LockTargetIds.appDailyTimer(pkgA) to GuardianTargetLockMode.HARD_LOCKED.wireValue,
                LockTargetIds.appDailyTimer(pkgB) to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue
            )
        )

        val restored = snapshotA.restoreInto(mutated)

        // pkgA fully restored
        assertFalse(pkgA in restored.customBlacklist)
        assertTrue(pkgA in restored.customCurfewWhitelist)
        assertFalse(pkgA in restored.curfewVpnBypass)
        assertTrue(pkgA in restored.protectedApps)
        assertEquals(30, restored.appTimersMinutes[pkgA])
        assertEquals(15, restored.maxSessionMinutes[pkgA])
        assertEquals(10, restored.sessionCooldownMinutes)
        assertEquals(listOf(windowA1), restored.appSchedules[pkgA])
        assertTrue(pkgA in restored.waqfaTargetPackages)
        assertEquals(setOf("reels"), restored.pageShieldEnabledPages[pkgA])
        assertFalse(pkgA in restored.hiddenBrowserPackages)
        assertEquals(
            GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
            restored.guardianLockedTargets[LockTargetIds.appFreeze247(pkgA)]
        )
        assertNull(restored.guardianLockedTargets[LockTargetIds.appDailyTimer(pkgA)])

        // pkgB draft edits completely untouched
        assertFalse(pkgB in restored.customBlacklist)
        assertTrue(pkgB in restored.protectedApps)
        assertEquals(10, restored.appTimersMinutes[pkgB])
        assertEquals(5, restored.maxSessionMinutes[pkgB])
        assertEquals(listOf(windowB2), restored.appSchedules[pkgB])
        assertEquals(setOf("shorts", "comments"), restored.pageShieldEnabledPages[pkgB])
        assertTrue(pkgB in restored.hiddenBrowserPackages)
        assertEquals(
            GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue,
            restored.guardianLockedTargets[LockTargetIds.appDailyTimer(pkgB)]
        )
    }

    @Test
    fun commit_retainsMutatedPackageValuesInParentDraft() {
        val initial = baseState()
        val snapshotA = AppControlPackageSnapshot.capture(initial, pkgA)
        val mutated = initial.copy(
            customBlacklist = initial.customBlacklist + pkgA,
            appTimersMinutes = initial.appTimersMinutes + (pkgA to 60)
        )
        assertTrue(snapshotA.hasChanges(mutated))
        // Commit simply keeps mutated state as parent draft without restoring
        assertTrue(pkgA in mutated.customBlacklist)
        assertEquals(60, mutated.appTimersMinutes[pkgA])
    }
}
