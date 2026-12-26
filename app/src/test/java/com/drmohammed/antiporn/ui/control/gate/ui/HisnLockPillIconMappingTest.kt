package com.drmohammed.antiporn.ui.control.gate.ui

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import org.junit.Assert.assertEquals
import org.junit.Test

class HisnLockPillIconMappingTest {

    @Test
    fun guardianStatesMapToFourDistinctIcons() {
        val states = listOf(
            LockBadgeState.GUARDIAN_HARD_LOCKED,
            LockBadgeState.GUARDIAN_APPROVAL_IDLE,
            LockBadgeState.GUARDIAN_APPROVAL_PENDING,
            LockBadgeState.GUARDIAN_APPROVAL_READY
        )
        val icons = states.map { HisnLockPillView.resolveGuardianIconRes(it) }

        assertEquals(4, icons.toSet().size)
        assertEquals(
            R.drawable.ic_lock_closed_rounded,
            HisnLockPillView.resolveGuardianIconRes(LockBadgeState.GUARDIAN_HARD_LOCKED)
        )
        assertEquals(
            R.drawable.ic_shield_device_owner,
            HisnLockPillView.resolveGuardianIconRes(LockBadgeState.GUARDIAN_APPROVAL_IDLE)
        )
        assertEquals(
            R.drawable.ic_lock_hourglass,
            HisnLockPillView.resolveGuardianIconRes(LockBadgeState.GUARDIAN_APPROVAL_PENDING)
        )
        assertEquals(
            R.drawable.ic_lock_open_rounded,
            HisnLockPillView.resolveGuardianIconRes(LockBadgeState.GUARDIAN_APPROVAL_READY)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonGuardianStateThrowsIllegalArgument() {
        HisnLockPillView.resolveGuardianIconRes(LockBadgeState.UNLOCKED)
    }
}
