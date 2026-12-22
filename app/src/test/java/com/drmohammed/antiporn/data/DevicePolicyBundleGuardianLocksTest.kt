package com.drmohammed.antiporn.data

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePolicyBundleGuardianLocksTest {

    @Test
    fun roundTripToMapAndJsonPreservesValidGuardianLocks() {
        val original = DevicePolicyBundle(
            isSupervised = true,
            guardianUid = "g-1",
            guardianLockedTargets = mapOf(
                LockTargetIds.WEB_INCOGNITO to "approval",
                LockTargetIds.WEB_DNS to "hard"
            )
        )

        val fromMap = DevicePolicyBundle.fromMap(original.toMap())
        assertEquals(original.guardianLockedTargets, fromMap.guardianLockedTargets)
        assertEquals(GuardianTargetLockMode.APPROVAL_REQUIRED, fromMap.guardianLockModeFor(LockTargetIds.WEB_INCOGNITO))
        assertEquals(GuardianTargetLockMode.HARD_LOCKED, fromMap.guardianLockModeFor(LockTargetIds.WEB_DNS))

        val fromJson = DevicePolicyBundle.fromJsonOrNull(original.toJson())
        assertEquals(original.guardianLockedTargets, fromJson?.guardianLockedTargets)
    }

    @Test
    fun absentFieldDefaultsToEmptyMapForBackwardCompatibility() {
        val map = DevicePolicyBundle.defaultPolicy().toMap().toMutableMap()
        map.remove("guardianLockedTargets")
        val fromMap = DevicePolicyBundle.fromMap(map)
        assertTrue(fromMap.guardianLockedTargets.isEmpty())

        val fromJson = DevicePolicyBundle.fromJsonOrNull("""{"isSupervised":true}""")
        assertEquals(emptyMap<String, String>(), fromJson?.guardianLockedTargets)
    }

    @Test
    fun codecDropsInvalidEntriesAndCapsAtMaxLockedTargets() {
        val oversized = mutableMapOf<String, String>()
        oversized["   "] = "approval"
        oversized["opt:bad_mode"] = "soft"
        oversized["opt:" + "x".repeat(200)] = "hard"
        for (i in 0 until GuardianApprovalBounds.MAX_LOCKED_TARGETS + 20) {
            oversized["opt:target_%03d".format(i)] = if (i % 2 == 0) "APPROVAL" else "Hard"
        }

        val normalized = GuardianTargetLocksCodec.normalize(oversized)
        assertEquals(GuardianApprovalBounds.MAX_LOCKED_TARGETS, normalized.size)
        assertNull(normalized[""])
        assertNull(normalized["opt:bad_mode"])
        assertEquals("approval", normalized["opt:target_000"])
        assertEquals("hard", normalized["opt:target_001"])
    }

    @Test
    fun guardianLockModeForReturnsNullWhenUnsupervised() {
        val policy = DevicePolicyBundle(
            isSupervised = false,
            guardianLockedTargets = mapOf(LockTargetIds.WEB_INCOGNITO to "hard")
        )
        assertNull(policy.guardianLockModeFor(LockTargetIds.WEB_INCOGNITO))
    }
}
