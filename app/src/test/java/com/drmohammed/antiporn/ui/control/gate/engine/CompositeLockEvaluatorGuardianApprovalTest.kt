package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.TimeZone

class CompositeLockEvaluatorGuardianApprovalTest {

    private lateinit var store: SelfControlLockStore
    private lateinit var grantStore: GuardianApprovalGrantStore
    private var charging = true
    private var nowTrustedMs = 1_766_400_000_000L
    private var isTrusted = true
    private var nowElapsedMs = 100_000L
    private var policy = DevicePolicyBundle(isSupervised = true)

    @Before
    fun setUp() {
        val prefs = GateTestSharedPreferences()
        val legacyRaw = GateTestSharedPreferences()
        val legacy = SelfControlLockPrefs(
            prefs = legacyRaw,
            qrLockEnabledProvider = { false },
            elapsedRealtimeProvider = { nowElapsedMs },
            defaultPhraseProvider = { "default phrase long enough for tests" },
            trustedTimeProvider = { nowTrustedMs }
        )
        grantStore = GuardianApprovalGrantStore(
            prefs = GateTestSharedPreferences(),
            signer = NoOpLockPayloadSigner,
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { nowElapsedMs }
        )
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { nowElapsedMs },
            guardianApprovalGrantStore = grantStore
        )
    }

    private fun evaluator() = CompositeLockEvaluator(
        lockStore = store,
        chargerProvider = object : ChargerStatusProvider {
            override fun isCharging(): Boolean = charging
        },
        trustedTimeProvider = { nowTrustedMs },
        isTrustedTimeProvider = { isTrusted },
        elapsedRealtimeProvider = { nowElapsedMs },
        timeZoneProvider = { TimeZone.getTimeZone("UTC") },
        guardianApprovalGrantStore = grantStore,
        policyProvider = { policy }
    )

    @Test
    fun hardLockOverridesAnyOneModeEvenWhenChargerConnectedAndGrantReady() {
        policy = DevicePolicyBundle(
            isSupervised = true,
            guardianLockedTargets = mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED.wireValue)
        )
        assertTrue(grantStore.recordApprovedGrant(LockTargetIds.WEB_INCOGNITO, "nonce_hard_0123456789"))
        store.setRuleFor(
            LockTargetIds.WEB_INCOGNITO,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.CHARGER),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )
        charging = true

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_INCOGNITO)
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (plan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertTrue(failures.any { it is CompositeLockEvaluator.ConditionFailure.GuardianHardLocked })
    }

    @Test
    fun approvalRequiredOverridesAnyOneModeEvenWhenLocalChargerSatisfied() {
        policy = DevicePolicyBundle(
            isSupervised = true,
            guardianLockedTargets = mapOf(LockTargetIds.WEB_DNS to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue)
        )
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.CHARGER, SelfControlLockType.QR_CODE),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )
        charging = true

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (plan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertTrue(failures.any {
            it is CompositeLockEvaluator.ConditionFailure.GuardianApprovalRequired &&
                it.status == GuardianApprovalEvaluator.GuardianApprovalStatus.Idle
        })
    }

    @Test
    fun localGuardianApprovalLockAlsoCannotBeBypassedInAnyOneMode() {
        policy = DevicePolicyBundle(isSupervised = true)
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL, SelfControlLockType.CHARGER),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )
        charging = true

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (plan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertTrue(failures.any { it is CompositeLockEvaluator.ConditionFailure.GuardianApprovalRequired })
    }

    @Test
    fun readyGrantSatisfiesGuardianLayerWhilePreservingTimeLockAndQrCode() {
        policy = DevicePolicyBundle(
            isSupervised = true,
            guardianLockedTargets = mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.APPROVAL_REQUIRED.wireValue)
        )
        store.setRuleFor(
            LockTargetIds.WEB_INCOGNITO,
            TargetLockRule(
                activeLocks = setOf(
                    SelfControlLockType.GUARDIAN_APPROVAL,
                    SelfControlLockType.TIME_LOCK_VAULT,
                    SelfControlLockType.QR_CODE
                ),
                combinationMode = LockCombinationMode.ALL_REQUIRED,
                timeLockConfig = TimeLockVaultConfig(
                    unlockAtTrustedMs = nowTrustedMs + 3_600_000L,
                    startedAtElapsedMs = nowElapsedMs,
                    durationMs = 3_600_000L,
                    isOfflineMonotonic = false
                )
            )
        )
        assertTrue(
            grantStore.recordApprovedGrant(
                targetId = LockTargetIds.WEB_INCOGNITO,
                grantNonce = "nonce_ready_0123456789",
                grantDurationMs = GuardianApprovalBounds.READY_WINDOW_MS
            )
        )

        // Time-Lock still active -> still blocked by TimeLockActive, NOT GuardianApprovalRequired
        val blockedByTimeLock = evaluator().evaluateForTarget(LockTargetIds.WEB_INCOGNITO)
        assertTrue(blockedByTimeLock is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (blockedByTimeLock as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertEquals(1, failures.size)
        assertTrue(failures.first() is CompositeLockEvaluator.ConditionFailure.TimeLockActive)

        // Advance past 1h Time-Lock (still inside 2h Ready window) -> QR_CODE still required!
        nowTrustedMs += 3_600_001L
        nowElapsedMs += 3_600_001L
        val requiresQr = evaluator().evaluateForTarget(LockTargetIds.WEB_INCOGNITO)
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(listOf(SelfControlLockType.QR_CODE)),
            requiresQr
        )

        // If QR_CODE is already satisfied -> GrantImmediately!
        val granted = evaluator().evaluateForTarget(
            targetId = LockTargetIds.WEB_INCOGNITO,
            alreadySatisfiedLocks = setOf(SelfControlLockType.QR_CODE)
        )
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, granted)
    }

    @Test
    fun unsupervisedDeviceAutomaticallyDisablesGuardianLayer() {
        policy = DevicePolicyBundle(
            isSupervised = false,
            guardianLockedTargets = mapOf(LockTargetIds.WEB_INCOGNITO to GuardianTargetLockMode.HARD_LOCKED.wireValue)
        )
        store.setRuleFor(
            LockTargetIds.WEB_INCOGNITO,
            TargetLockRule(activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL))
        )

        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.GrantImmediately,
            evaluator().evaluateForTarget(LockTargetIds.WEB_INCOGNITO)
        )
    }

    @Test
    fun evaluateRule_treatsNonBlankGuardianUidAsSupervised_evenWhenIsSupervisedFlagFalse() {
        policy = DevicePolicyBundle(
            isSupervised = false,
            guardianUid = "guardian_123"
        )
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(activeLocks = setOf(SelfControlLockType.GUARDIAN_APPROVAL))
        )

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (plan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertTrue(failures.any {
            it is CompositeLockEvaluator.ConditionFailure.GuardianApprovalRequired &&
                it.status == GuardianApprovalEvaluator.GuardianApprovalStatus.Idle
        })
    }
}
