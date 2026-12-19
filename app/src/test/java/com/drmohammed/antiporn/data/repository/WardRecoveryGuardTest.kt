package com.drmohammed.antiporn.data.repository

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WardRecoveryGuardTest {

    @Test
    fun shouldSkip_whenUnsupervised() {
        assertTrue(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = false,
                deactivationStatus = null,
                remoteTeardownRequestedAt = null,
                isPendingLocalTeardown = false,
                isTombstoned = false
            )
        )
    }

    @Test
    fun shouldSkip_whenRemoteTeardownRequested_evenIfDeactivationStillPending() {
        assertTrue(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                remoteTeardownRequestedAt = 1796934283618L,
                isPendingLocalTeardown = false,
                isTombstoned = false
            )
        )
    }

    @Test
    fun shouldSkip_whenDeactivationCompleted() {
        assertTrue(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED,
                remoteTeardownRequestedAt = null,
                isPendingLocalTeardown = false,
                isTombstoned = false
            )
        )
    }

    @Test
    fun shouldSkip_whenPendingLocalTeardownOrTombstoned() {
        assertTrue(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = null,
                remoteTeardownRequestedAt = null,
                isPendingLocalTeardown = true,
                isTombstoned = false
            )
        )
        assertTrue(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = null,
                remoteTeardownRequestedAt = null,
                isPendingLocalTeardown = false,
                isTombstoned = true
            )
        )
    }

    @Test
    fun shouldNotSkip_whenActiveSupervisedWardWith48hWardInitiatedDeactivation() {
        assertFalse(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = DevicePolicyBundle.DEACTIVATION_STATUS_PENDING,
                remoteTeardownRequestedAt = null,
                isPendingLocalTeardown = false,
                isTombstoned = false
            )
        )
    }

    @Test
    fun shouldNotSkip_whenHealthySupervisedWard() {
        assertFalse(
            shouldSkipAuthoritativeWardRecovery(
                isSupervised = true,
                deactivationStatus = null,
                remoteTeardownRequestedAt = 0L,
                isPendingLocalTeardown = false,
                isTombstoned = false
            )
        )
    }
}
