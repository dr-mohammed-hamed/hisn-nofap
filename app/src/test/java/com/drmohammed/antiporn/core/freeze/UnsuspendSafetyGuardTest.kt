package com.drmohammed.antiporn.core.freeze

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.testing.FakeTestApplicationContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UnsuspendSafetyGuardTest {

    private lateinit var context: FakeTestApplicationContext

    @Before
    fun setUp() {
        context = FakeTestApplicationContext()
        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, _ -> emptyList() }
        UnsuspendSafetyGuard.curfewBlockingOverride = { _, _ -> false }
        UnsuspendSafetyGuard.approvalsProviderOverride = { emptyList() }
    }

    @After
    fun tearDown() {
        UnsuspendSafetyGuard.activeLeasesProviderOverride = null
        UnsuspendSafetyGuard.curfewBlockingOverride = null
        UnsuspendSafetyGuard.approvalsProviderOverride = null
    }

    @Test
    fun evaluateUnsuspend_blocksBlacklistedAndAppTimerFrozenApps() {
        val policy = DevicePolicyBundle.defaultPolicy().copy(
            customBlacklistPackages = setOf("com.blocked.app")
        )
        assertEquals(
            UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.BLACKLISTED_247),
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.blocked.app", policy)
        )

        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, pkg ->
            if (pkg == "com.social.timer") {
                listOf(
                    FreezeLeaseStore.FreezeLease(
                        packageName = pkg,
                        ownerShieldId = FreezeLeaseStore.SHIELD_APP_TIMER,
                        appName = "Timer App",
                        freezeStartEpochMs = 1_000L,
                        freezeEndEpochMs = 50_000L,
                        durationMinutes = 1
                    )
                )
            } else {
                emptyList()
            }
        }

        val timerDecision = UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.social.timer", policy)
        assertEquals(
            UnsuspendDecision.Blocked(
                UnsuspendDecision.BlockReason.ACTIVE_FREEZE_LEASE,
                FreezeLeaseStore.SHIELD_APP_TIMER
            ),
            timerDecision
        )
    }

    @Test
    fun evaluateUnsuspend_allowsExplicitIgnoredOwner_whenOnlyThatShieldHoldsLease() {
        UnsuspendSafetyGuard.activeLeasesProviderOverride = { _, pkg ->
            listOf(
                FreezeLeaseStore.FreezeLease(
                    packageName = pkg,
                    ownerShieldId = FreezeLeaseStore.SHIELD_APP_TIMER,
                    appName = "Quota App",
                    freezeStartEpochMs = 1_000L,
                    freezeEndEpochMs = 50_000L,
                    durationMinutes = 1
                )
            )
        }

        val policy = DevicePolicyBundle.defaultPolicy()
        val blocked = UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.example.app", policy)
        assertTrue(blocked is UnsuspendDecision.Blocked)

        val allowedWhenIgnoringTimer = UnsuspendSafetyGuard.evaluateUnsuspend(
            context = context,
            packageName = "com.example.app",
            policy = policy,
            ignoredFreezeOwners = setOf(FreezeLeaseStore.SHIELD_APP_TIMER)
        )
        assertEquals(UnsuspendDecision.Allowed, allowedWhenIgnoringTimer)
    }

    @Test
    fun evaluateUnsuspend_blocksRejectedEvenWhenZeroTrustLockDisabled() {
        val unlockedPolicy = DevicePolicyBundle.defaultPolicy().copy(
            lockNewInstallsUntilApproved = false
        )
        UnsuspendSafetyGuard.approvalsProviderOverride = {
            listOf(
                PendingApprovalEntity(
                    packageName = "com.rejected.app",
                    appName = "Rejected",
                    requestedAt = 100L,
                    status = PendingApprovalEntity.STATUS_REJECTED,
                    decidedBy = "GUARDIAN",
                    decidedAt = 200L
                ),
                PendingApprovalEntity(
                    packageName = "com.pending.app",
                    appName = "Pending",
                    requestedAt = 100L,
                    status = PendingApprovalEntity.STATUS_PENDING
                )
            )
        }

        assertEquals(
            UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNAPPROVED_OR_REJECTED_INSTALL),
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.rejected.app", unlockedPolicy)
        )
        assertEquals(
            UnsuspendDecision.Allowed,
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.pending.app", unlockedPolicy)
        )

        val lockedPolicy = unlockedPolicy.copy(lockNewInstallsUntilApproved = true)
        assertEquals(
            UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNAPPROVED_OR_REJECTED_INSTALL),
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.pending.app", lockedPolicy)
        )

        val filtered = UnsuspendSafetyGuard.filterSafeToUnsuspend(
            context,
            listOf("com.rejected.app", "com.pending.app", "com.clean.app"),
            lockedPolicy
        )
        assertFalse(filtered.contains("com.rejected.app"))
        assertFalse(filtered.contains("com.pending.app"))
        assertTrue(filtered.contains("com.clean.app"))
    }

    @Test
    fun evaluateUnsuspend_blocksPendingOnlyForTargetedPackageInCustomMode() {
        val context = FakeTestApplicationContext()
        val customPolicy = DevicePolicyBundle.defaultPolicy().copy(
            lockNewInstallsUntilApproved = false,
            newInstallFreezeConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM,
                frozenCategories = setOf(com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog.CAT_PROXY_BROWSERS)
            )
        )
        UnsuspendSafetyGuard.approvalsProviderOverride = {
            listOf(
                PendingApprovalEntity(
                    packageName = "org.mozilla.firefox",
                    appName = "Firefox",
                    requestedAt = 100L,
                    status = PendingApprovalEntity.STATUS_PENDING
                ),
                PendingApprovalEntity(
                    packageName = "com.unrelated.pending",
                    appName = "Unrelated",
                    requestedAt = 100L,
                    status = PendingApprovalEntity.STATUS_PENDING
                )
            )
        }

        assertEquals(
            UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNAPPROVED_OR_REJECTED_INSTALL),
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "org.mozilla.firefox", customPolicy)
        )
        assertEquals(
            UnsuspendDecision.Allowed,
            UnsuspendSafetyGuard.evaluateUnsuspend(context, "com.unrelated.pending", customPolicy)
        )
    }
}
