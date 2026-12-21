package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CompositeLockEvaluatorTest {

    private lateinit var store: SelfControlLockStore
    private var charging = false
    private var nowTrustedMs = 1_000_000_000L
    private var isTrusted = true
    private var nowElapsedMs = 10_000L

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
        store = SelfControlLockStore(
            prefs = prefs,
            qrManagerProvider = { null },
            legacyPrefs = legacy,
            legacyRawPrefsProvider = { legacyRaw },
            trustedTimeProvider = { nowTrustedMs },
            isTrustedTimeProvider = { isTrusted },
            elapsedRealtimeProvider = { nowElapsedMs }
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
        timeZoneProvider = { TimeZone.getTimeZone("UTC") }
    )

    @Test
    fun noActiveLocksGrantsImmediately() {
        val plan = evaluator().evaluate()
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, plan)
    }

    @Test
    fun allRequiredModeBlocksWhenChargerUnpluggedAndRequiresOrderedInteractiveWhenPlugged() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(
                    SelfControlLockType.CHARGER,
                    SelfControlLockType.QR_CODE,
                    SelfControlLockType.MOTIVATIONAL_PARAGRAPH
                ),
                combinationMode = LockCombinationMode.ALL_REQUIRED
            )
        )

        charging = false
        val blocked = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(blocked is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (blocked as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertEquals(listOf(CompositeLockEvaluator.ConditionFailure.ChargerNotConnected), failures)

        charging = true
        val interactive = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(
                listOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, SelfControlLockType.QR_CODE)
            ),
            interactive
        )
    }

    @Test
    fun willpowerWindowFailsClosedWhenClockIsUntrustedEvenInAnyOneMode() {
        // Set Monday 2026-12-14 08:30 UTC (inside 08:00-09:00 window)
        nowTrustedMs = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.DECEMBER, 14, 8, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        store.saveWillpowerWindowConfig(
            WillpowerWindowConfig(allowedDays = setOf(Calendar.MONDAY), startMinuteOfDay = 8 * 60, endMinuteOfDay = 9 * 60)
        )
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.WILLPOWER_WINDOW, SelfControlLockType.QR_CODE),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )

        isTrusted = false
        val untrustedPlan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(untrustedPlan is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive)
        val failures = (untrustedPlan as CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive).unsatisfiedConditions
        assertEquals(listOf(CompositeLockEvaluator.ConditionFailure.TrustedTimeRequired), failures)

        isTrusted = true
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluateForTarget(LockTargetIds.WEB_DNS))
    }

    @Test
    fun anyOneModeWithOnlyNonInteractiveFailingBlocksAndAllRequiredPassingGrants() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.CHARGER, SelfControlLockType.TIME_LOCK_VAULT),
                combinationMode = LockCombinationMode.ANY_ONE,
                timeLockConfig = TimeLockVaultConfig(
                    unlockAtTrustedMs = nowTrustedMs + 3_600_000L,
                    durationMs = 3_600_000L
                )
            )
        )
        charging = false

        val blocked = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(blocked is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        assertEquals(2, (blocked as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures.size)

        charging = true
        nowTrustedMs += 3_600_000L
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluateForTarget(LockTargetIds.WEB_DNS))
    }

    @Test
    fun anyOneModeGrantsImmediatelyWhenChargerPluggedAndOffersChoiceWhenUnplugged() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(
                    SelfControlLockType.CHARGER,
                    SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
                    SelfControlLockType.NFC_TAG
                ),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )

        charging = true
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluateForTarget(LockTargetIds.WEB_DNS))

        charging = false
        val choice = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(choice is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive)
        val choosePlan = choice as CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive
        assertEquals(
            listOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, SelfControlLockType.NFC_TAG),
            choosePlan.interactiveLocks
        )
        assertEquals(
            listOf(CompositeLockEvaluator.ConditionFailure.ChargerNotConnected),
            choosePlan.unsatisfiedConditions
        )
    }

    @Test
    fun anyOneModeWithSingleInteractiveAndNoConditionsSkipsChooseDialog() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.QR_CODE),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(listOf(SelfControlLockType.QR_CODE)),
            plan
        )
    }

    @Test
    fun anyOneModeWithSingleInteractiveAndUnsatisfiedConditionStillShowsChooseDialog() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.CHARGER, SelfControlLockType.QR_CODE),
                combinationMode = LockCombinationMode.ANY_ONE
            )
        )
        charging = false

        val plan = evaluator().evaluateForTarget(LockTargetIds.WEB_DNS)
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive)
        val choosePlan = plan as CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive
        assertEquals(listOf(SelfControlLockType.QR_CODE), choosePlan.interactiveLocks)
        assertEquals(
            listOf(CompositeLockEvaluator.ConditionFailure.ChargerNotConnected),
            choosePlan.unsatisfiedConditions
        )
    }

    @Test
    fun expiredTimeLockDoesNotSatisfyAnyOneModeBypassingCompanionInteractiveLock() {
        val rule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT, SelfControlLockType.QR_CODE),
            combinationMode = LockCombinationMode.ANY_ONE,
            timeLockConfig = TimeLockVaultConfig(
                unlockAtTrustedMs = nowTrustedMs - 1_000L,
                durationMs = 3_600_000L
            )
        )
        val plan = evaluator().evaluateRule(
            rule = rule,
            targetId = LockTargetIds.WEB_DNS,
            nowTrustedMs = nowTrustedMs,
            isTrusted = true,
            nowElapsedMs = nowElapsedMs
        )
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(listOf(SelfControlLockType.QR_CODE)),
            plan
        )
    }

    @Test
    fun activeTimeLockActsAsHardOverrideEvenInAnyOneModeWithInteractiveLocks() {
        val twoHours = TimeUnit.HOURS.toMillis(2)
        val rule = TargetLockRule(
            activeLocks = setOf(SelfControlLockType.TIME_LOCK_VAULT, SelfControlLockType.QR_CODE),
            combinationMode = LockCombinationMode.ANY_ONE,
            timeLockConfig = TimeLockVaultConfig(
                unlockAtTrustedMs = nowTrustedMs + twoHours,
                durationMs = twoHours
            )
        )
        store.setRuleFor(LockTargetIds.WEB_DNS, rule)

        val plan = evaluator().evaluateForTarget(
            targetId = LockTargetIds.WEB_DNS,
            alreadySatisfiedLocks = setOf(SelfControlLockType.QR_CODE)
        )
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (plan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertTrue(failures.any { it is CompositeLockEvaluator.ConditionFailure.TimeLockActive })
    }

    @Test
    fun sessionDeductionSkipsAlreadySatisfiedInteractiveLocks() {
        store.setRuleFor(
            LockTargetIds.WEB_DNS,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.QR_CODE, SelfControlLockType.MOTIVATIONAL_PARAGRAPH),
                combinationMode = LockCombinationMode.ALL_REQUIRED
            )
        )

        val plan = evaluator().evaluateForTarget(
            targetId = LockTargetIds.WEB_DNS,
            alreadySatisfiedLocks = setOf(SelfControlLockType.QR_CODE)
        )
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(
                listOf(SelfControlLockType.MOTIVATIONAL_PARAGRAPH)
            ),
            plan
        )

        val allSatisfied = evaluator().evaluateForTarget(
            targetId = LockTargetIds.WEB_DNS,
            alreadySatisfiedLocks = setOf(SelfControlLockType.QR_CODE, SelfControlLockType.MOTIVATIONAL_PARAGRAPH)
        )
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, allSatisfied)
    }

    @Test
    fun delayedUnlockTransitionsFromBlockedIdleToBlockedPendingToGrantReady() {
        val target = LockTargetIds.WEB_EXTERNAL_VPN
        store.setRuleFor(
            target,
            TargetLockRule(
                activeLocks = setOf(SelfControlLockType.DELAYED_UNLOCK),
                delayedUnlockConfig = DelayedUnlockConfig(delayHours = 2)
            )
        )

        val idlePlan = evaluator().evaluateForTarget(target)
        assertTrue(idlePlan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val idleFailure = (idlePlan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures.single()
        assertTrue(idleFailure is CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired)
        assertTrue((idleFailure as CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired).status is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle)

        store.requestDelayedUnlock(target)
        val pendingPlan = evaluator().evaluateForTarget(target)
        assertTrue(pendingPlan is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val pendingFailure = (pendingPlan as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures.single()
        assertTrue((pendingFailure as CompositeLockEvaluator.ConditionFailure.DelayedUnlockRequired).status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending)

        nowTrustedMs += TimeUnit.HOURS.toMillis(2)
        val readyPlan = evaluator().evaluateForTarget(target)
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, readyPlan)
    }
}
