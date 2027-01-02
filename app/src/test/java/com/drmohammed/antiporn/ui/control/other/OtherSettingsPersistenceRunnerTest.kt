package com.drmohammed.antiporn.ui.control.other

import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherSettingsPersistenceRunnerTest {

    @Test
    fun resolveNeedsA11yOnboarding_localTurnedOnAndEnabledSilently_returnsFalse() {
        var reconcileCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            wasProtectedBeforeSave = false,
            reconcileAction = {
                reconcileCalls++
                AccessibilityReconcileResult.EnabledSilently
            }
        )
        assertEquals(1, reconcileCalls)
        assertFalse(result)
    }

    @Test
    fun resolveNeedsA11yOnboarding_localTurnedOnAndNeedsManualActivation_returnsTrue() {
        var reconcileCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            wasProtectedBeforeSave = false,
            reconcileAction = {
                reconcileCalls++
                AccessibilityReconcileResult.NeedsManualActivation(
                    setOf(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
                )
            }
        )
        assertEquals(1, reconcileCalls)
        assertTrue(result)
    }

    @Test
    fun resolveNeedsA11yOnboarding_localTurnedOff_reconcilesAndReturnsFalse() {
        var reconcileCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = false,
            prevRecentsLockGuard = true,
            newRecentsLockGuard = false,
            wasProtectedBeforeSave = true,
            reconcileAction = {
                reconcileCalls++
                AccessibilityReconcileResult.DisabledCleanly
            }
        )
        assertEquals(1, reconcileCalls)
        assertFalse(result)
    }

    @Test
    fun resolveNeedsA11yOnboarding_remoteOrUnchangedSetting_skipsReconcileAndReturnsFalse() {
        var reconcileCalls = 0
        val remoteResult = OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = true,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            wasProtectedBeforeSave = false,
            reconcileAction = {
                reconcileCalls++
                AccessibilityReconcileResult.NeedsManualActivation(
                    setOf(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
                )
            }
        )
        val unchangedResult = OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = false,
            prevRecentsLockGuard = true,
            newRecentsLockGuard = true,
            wasProtectedBeforeSave = true,
            reconcileAction = {
                reconcileCalls++
                AccessibilityReconcileResult.NeedsManualActivation(
                    setOf(AccessibilityRequirementReason.RECENTS_LOCK_GUARD)
                )
            }
        )
        assertEquals(0, reconcileCalls)
        assertFalse(remoteResult)
        assertFalse(unchangedResult)
    }

    @Test
    fun resolveNeedsA11yOnboarding_skippedCloakedAndAlreadyActive_returnFalse() {
        assertFalse(
            OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
                isRemote = false,
                prevRecentsLockGuard = false,
                newRecentsLockGuard = true,
                wasProtectedBeforeSave = false,
                reconcileAction = { AccessibilityReconcileResult.SkippedCloaked }
            )
        )
        assertFalse(
            OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
                isRemote = false,
                prevRecentsLockGuard = false,
                newRecentsLockGuard = true,
                wasProtectedBeforeSave = true,
                reconcileAction = { AccessibilityReconcileResult.AlreadyActive }
            )
        )
    }

    @Test
    fun resolveNeedsA11yOnboarding_nonCancellationExceptionRespectsWasProtectedBeforeSave() {
        assertFalse(
            OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
                isRemote = false,
                prevRecentsLockGuard = false,
                newRecentsLockGuard = true,
                wasProtectedBeforeSave = true,
                reconcileAction = { throw IllegalStateException("reconcile failed") }
            )
        )
        assertTrue(
            OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
                isRemote = false,
                prevRecentsLockGuard = false,
                newRecentsLockGuard = true,
                wasProtectedBeforeSave = false,
                reconcileAction = { throw IllegalStateException("reconcile failed") }
            )
        )
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun resolveNeedsA11yOnboarding_rethrowsCancellationException() {
        OtherSettingsPersistenceRunner.resolveNeedsA11yOnboardingForRecentsChange(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            wasProtectedBeforeSave = false,
            reconcileAction = { throw kotlinx.coroutines.CancellationException("cancelled") }
        )
    }

    @Test
    fun resolveShowRecentsBankingHint_localNewlyEnabledWithBankingApps_returnsTrue() {
        var checkCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            hasInstalledBankingApps = {
                checkCalls++
                true
            }
        )
        assertEquals(1, checkCalls)
        assertTrue(result)
    }

    @Test
    fun resolveShowRecentsBankingHint_localNewlyEnabledWithoutBankingApps_returnsFalse() {
        var checkCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            hasInstalledBankingApps = {
                checkCalls++
                false
            }
        )
        assertEquals(1, checkCalls)
        assertFalse(result)
    }

    @Test
    fun resolveShowRecentsBankingHint_localNewlyEnabledAndLookupThrows_failsSafelyFalse() {
        var checkCalls = 0
        val result = OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
            isRemote = false,
            prevRecentsLockGuard = false,
            newRecentsLockGuard = true,
            hasInstalledBankingApps = {
                checkCalls++
                throw IllegalStateException("pm unavailable")
            }
        )
        assertEquals(1, checkCalls)
        assertFalse(result)
    }

    @Test
    fun resolveShowRecentsBankingHint_remoteOrAlreadyEnabledOrTurnedOff_skipsLookupAndReturnsFalse() {
        var checkCalls = 0
        val lookup = {
            checkCalls++
            true
        }
        assertFalse(
            OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
                isRemote = true,
                prevRecentsLockGuard = false,
                newRecentsLockGuard = true,
                hasInstalledBankingApps = lookup
            )
        )
        assertFalse(
            OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
                isRemote = false,
                prevRecentsLockGuard = true,
                newRecentsLockGuard = true,
                hasInstalledBankingApps = lookup
            )
        )
        assertFalse(
            OtherSettingsPersistenceRunner.resolveShowRecentsBankingHint(
                isRemote = false,
                prevRecentsLockGuard = true,
                newRecentsLockGuard = false,
                hasInstalledBankingApps = lookup
            )
        )
        assertEquals(0, checkCalls)
    }
}
