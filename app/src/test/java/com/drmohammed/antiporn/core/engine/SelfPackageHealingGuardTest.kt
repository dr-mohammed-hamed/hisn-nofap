package com.drmohammed.antiporn.core.engine

import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SelfPackageHealingGuardTest {

    private data class RecordedDiagnostic(
        val action: String,
        val isSuccess: Boolean,
        val details: String,
        val error: String?
    )

    private open class FakeHealingOperations(
        var deviceOwner: Boolean = true,
        var dpmSuspended: Boolean? = false,
        var flagSuspended: Boolean? = false,
        var unsuspendResult: SelfPackageHealingGuard.UnsuspendCallResult =
            SelfPackageHealingGuard.UnsuspendCallResult(callSucceeded = true),
        var clearSuspensionOnUnsuspend: Boolean = true,
        var throwOnUnsuspend: Boolean = false,
        var hidden: Boolean? = false,
        var unhideCallOk: Boolean = true,
        var clearHiddenOnUnhide: Boolean = true,
        var mainActivityState: Int? = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        var restoreMainOk: Boolean = true,
        var clearMainOnRestore: Boolean = true,
        var appEnabledState: Int? = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        var restoreAppOk: Boolean = true,
        var clearAppOnRestore: Boolean = true,
        var activeRestrictions: MutableSet<String>? = mutableSetOf(),
        var clearRestrictionResult: Boolean = true
    ) : SelfPackageHealingGuard.HealingOperations {
        var unsuspendCalled = false
        var unhideCalled = false
        var restoreMainCalled = false
        val clearedRestrictions = mutableListOf<String>()
        var brandingCalled = false
        val diagnostics = mutableListOf<RecordedDiagnostic>()

        override fun isDeviceOwner(): Boolean = deviceOwner
        override fun isSelfDpmSuspended(): Boolean? = dpmSuspended
        override fun hasSelfSuspendedFlag(): Boolean? = flagSuspended

        override fun unsuspendSelf(): SelfPackageHealingGuard.UnsuspendCallResult {
            unsuspendCalled = true
            if (throwOnUnsuspend) throw SecurityException("OEM blocked unsuspend")
            if (clearSuspensionOnUnsuspend && unsuspendResult.callSucceeded && unsuspendResult.failedPackages.isEmpty()) {
                dpmSuspended = false
                flagSuspended = false
            }
            return unsuspendResult
        }

        override fun isSelfHidden(): Boolean? = hidden
        override fun unhideSelf(): Boolean {
            unhideCalled = true
            if (clearHiddenOnUnhide && unhideCallOk) hidden = false
            return unhideCallOk
        }

        override fun getMainActivityEnabledState(): Int? = mainActivityState
        override fun restoreMainActivityEnabled(): Boolean {
            restoreMainCalled = true
            if (restoreMainOk && clearMainOnRestore) mainActivityState = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            return restoreMainOk
        }

        override fun getSelfApplicationEnabledState(): Int? = appEnabledState
        override fun restoreSelfApplicationEnabled(): Boolean {
            if (restoreAppOk && clearAppOnRestore) appEnabledState = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            return restoreAppOk
        }

        override fun getActiveUserRestrictions(): Set<String>? = activeRestrictions?.toSet()
        override fun clearUserRestriction(restrictionKey: String): Boolean {
            clearedRestrictions.add(restrictionKey)
            if (clearRestrictionResult) activeRestrictions?.remove(restrictionKey)
            return clearRestrictionResult
        }

        override fun applyBranding() {
            brandingCalled = true
        }

        override fun recordDiagnostic(action: String, isSuccess: Boolean, details: String, error: String?) {
            diagnostics.add(RecordedDiagnostic(action, isSuccess, details, error))
        }
    }

    @Before
    fun setUp() {
        SelfPackageHealingGuard.resetThrottleStateForTesting()
    }

    @Test
    fun healthyDeviceOwner_performsZeroMutationWritesAndRefreshesBranding() {
        val ops = FakeHealingOperations(
            activeRestrictions = mutableSetOf(UserManager.DISALLOW_SAFE_BOOT, UserManager.DISALLOW_APPS_CONTROL)
        )
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "test_healthy")
        assertTrue(outcome.isDeviceOwner)
        assertFalse(outcome.hadAnomaly)
        assertFalse(ops.unsuspendCalled)
        assertFalse(ops.unhideCalled)
        assertFalse(ops.restoreMainCalled)
        assertTrue(ops.clearedRestrictions.isEmpty())
        assertTrue(ops.brandingCalled)
        assertTrue(ops.diagnostics.isEmpty())
    }

    @Test
    fun nonDeviceOwner_isCompleteNoOp() {
        val ops = FakeHealingOperations(deviceOwner = false, dpmSuspended = true, hidden = true)
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "test_non_do")
        assertFalse(outcome.isDeviceOwner)
        assertFalse(ops.unsuspendCalled)
        assertFalse(ops.brandingCalled)
        assertTrue(ops.diagnostics.isEmpty())
    }

    @Test
    fun suspendedHostPackage_unsuspendsAndRecordsDiagnostic() {
        val ops = FakeHealingOperations(dpmSuspended = false, flagSuspended = true)
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "service_create")
        assertTrue(ops.unsuspendCalled && outcome.wasSuspended && outcome.unsuspendedSuccessfully && outcome.hadAnomaly)
        assertEquals("SELF_SUSPENSION_HEALED", ops.diagnostics.single().action)
        assertTrue(ops.diagnostics.single().isSuccess)
    }

    @Test
    fun postHealReadbackFailure_recordsFailureInsteadOfFalseSuccess() {
        var readCount = 0
        val ops = object : FakeHealingOperations(dpmSuspended = true, flagSuspended = true, hidden = true) {
            override fun isSelfDpmSuspended(): Boolean? {
                readCount++
                return if (readCount == 1) true else null
            }
            override fun isSelfHidden(): Boolean? = if (unhideCalled) null else true
        }
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "readback_null")
        assertTrue(outcome.wasSuspended && outcome.wasHidden)
        assertFalse(outcome.unsuspendedSuccessfully)
        assertFalse(outcome.unhiddenSuccessfully)
        assertEquals(listOf("SELF_SUSPENSION_HEAL_FAILED", "SELF_HIDDEN_HEAL_FAILED"), ops.diagnostics.map { it.action })
    }

    @Test
    fun failedUnsuspendCall_recordsFailureAndDeduplicatesWithinCooldown() {
        val ops = FakeHealingOperations(
            dpmSuspended = true,
            unsuspendResult = SelfPackageHealingGuard.UnsuspendCallResult(callSucceeded = false),
            clearSuspensionOnUnsuspend = false
        )
        SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "s1", nowMs = 1_000L)
        SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "s2", nowMs = 5_000L)
        assertEquals(1, ops.diagnostics.size)
        SelfPackageHealingGuard.healSelfInternal(
            ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "s3",
            nowMs = 1_000L + SelfPackageHealingGuard.FAILURE_DIAGNOSTIC_COOLDOWN_MS + 1L
        )
        assertEquals(2, ops.diagnostics.size)
        assertEquals("SELF_SUSPENSION_HEAL_FAILED", ops.diagnostics.first().action)
    }

    @Test
    fun launcherAndAppEnabledStates_verifyReadbackAndHandleAllDisabledConstants() {
        val failOps = FakeHealingOperations(
            mainActivityState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            restoreMainOk = false,
            clearMainOnRestore = false,
            appEnabledState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        )
        val failOutcome = SelfPackageHealingGuard.healSelfInternal(failOps, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "f", nowMs = 10_000L)
        assertFalse(failOutcome.launcherRestored)
        assertTrue(failOutcome.appEnabledRestored)
        assertEquals(listOf("SELF_LAUNCHER_HEAL_FAILED", "SELF_APP_ENABLED_HEALED"), failOps.diagnostics.map { it.action })

        val okOps = FakeHealingOperations(mainActivityState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)
        val okOutcome = SelfPackageHealingGuard.healSelfInternal(okOps, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "ok", nowMs = 11_000L)
        assertTrue(okOutcome.launcherRestored)
        assertEquals("SELF_LAUNCHER_HEALED", okOps.diagnostics.single().action)
    }

    @Test
    fun hiddenHostAndDisabledLauncherAndOrphanInstallRestrictions_allHealedSafely() {
        val ops = FakeHealingOperations(
            hidden = true,
            mainActivityState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            activeRestrictions = mutableSetOf(
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_APPS_CONTROL,
                UserManager.DISALLOW_INSTALL_APPS,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
            )
        )
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "admin_enforce")
        assertTrue(ops.unhideCalled && outcome.unhiddenSuccessfully && ops.restoreMainCalled && outcome.launcherRestored)
        assertEquals(
            listOf(
                UserManager.DISALLOW_INSTALL_APPS,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
            ),
            outcome.clearedInstallRestrictions
        )
        assertTrue(UserManager.DISALLOW_SAFE_BOOT in ops.activeRestrictions.orEmpty())
        assertTrue(UserManager.DISALLOW_APPS_CONTROL in ops.activeRestrictions.orEmpty())
    }

    @Test
    fun unreadableRestrictions_recordsDedicatedReadFailureDiagnostic() {
        val ops = FakeHealingOperations(activeRestrictions = null)
        var incomplete = false
        SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "null_restr", onIncomplete = { incomplete = true })
        assertTrue(incomplete)
        assertEquals("SELF_RESTRICTIONS_READ_FAILED", ops.diagnostics.single().action)
    }

    @Test
    fun shouldAbortMidSweep_stopsBeforeMutationsAndBranding() {
        var abort = false
        val ops = object : FakeHealingOperations(dpmSuspended = true, hidden = true) {
            override fun isSelfDpmSuspended(): Boolean? {
                abort = true
                return true
            }
        }
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "abort", shouldAbort = { abort })
        assertFalse(ops.unsuspendCalled || ops.unhideCalled || ops.brandingCalled || outcome.brandingRefreshed)
    }

    @Test
    fun api28_doesNotQueryOrClearGlobalUnknownSourcesRestriction() {
        assertEquals(
            listOf(UserManager.DISALLOW_INSTALL_APPS, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES),
            SelfPackageHealingGuard.resolveDisallowedInstallRestrictions(Build.VERSION_CODES.P)
        )
    }

    @Test
    fun unsuspendException_doesNotBlockUnhideOrRestrictionCleanupOrBranding() {
        val ops = FakeHealingOperations(
            dpmSuspended = true,
            throwOnUnsuspend = true,
            hidden = true,
            activeRestrictions = mutableSetOf(UserManager.DISALLOW_INSTALL_APPS)
        )
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "iso")
        assertTrue(ops.unsuspendCalled && ops.unhideCalled && outcome.unhiddenSuccessfully && ops.brandingCalled)
        assertEquals(listOf(UserManager.DISALLOW_INSTALL_APPS), outcome.clearedInstallRestrictions)
    }

    @Test
    fun refreshBrandingFalse_skipsBrandingStep() {
        val ops = FakeHealingOperations()
        val outcome = SelfPackageHealingGuard.healSelfInternal(ops, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, "pe", refreshBranding = false)
        assertFalse(ops.brandingCalled || outcome.brandingRefreshed)
    }
}
