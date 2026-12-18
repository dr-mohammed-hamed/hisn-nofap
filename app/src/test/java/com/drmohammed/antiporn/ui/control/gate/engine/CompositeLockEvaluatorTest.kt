package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.GateTestSharedPreferences
import com.drmohammed.antiporn.ui.control.gate.SelfControlLockPrefs
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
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
        store.setCombinationMode(LockCombinationMode.ALL_REQUIRED)
        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        store.setLockEnabled(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, true)

        charging = false
        val blocked = evaluator().evaluate()
        assertTrue(blocked is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        val failures = (blocked as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures
        assertEquals(listOf(CompositeLockEvaluator.ConditionFailure.ChargerNotConnected), failures)

        charging = true
        val interactive = evaluator().evaluate()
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
        store.setCombinationMode(LockCombinationMode.ANY_ONE)
        store.setLockEnabled(SelfControlLockType.WILLPOWER_WINDOW, true)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)

        isTrusted = false
        val untrustedPlan = evaluator().evaluate()
        assertTrue(untrustedPlan is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive)
        val failures = (untrustedPlan as CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive).unsatisfiedConditions
        assertEquals(listOf(CompositeLockEvaluator.ConditionFailure.TrustedTimeRequired), failures)

        isTrusted = true
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluate())
    }

    @Test
    fun anyOneModeWithOnlyNonInteractiveFailingBlocksAndAllRequiredPassingGrants() {
        store.setCombinationMode(LockCombinationMode.ANY_ONE)
        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        store.activateOrExtendTimeLock(nowTrustedMs + 3_600_000L, 3_600_000L)
        charging = false

        val blocked = evaluator().evaluate()
        assertTrue(blocked is CompositeLockEvaluator.EvaluationPlan.BlockedByConditions)
        assertEquals(2, (blocked as CompositeLockEvaluator.EvaluationPlan.BlockedByConditions).failures.size)

        store.setCombinationMode(LockCombinationMode.ALL_REQUIRED)
        charging = true
        nowTrustedMs += 3_600_000L
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluate())
    }

    @Test
    fun anyOneModeGrantsImmediatelyWhenChargerPluggedAndOffersChoiceWhenUnplugged() {
        store.setCombinationMode(LockCombinationMode.ANY_ONE)
        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        store.setLockEnabled(SelfControlLockType.MOTIVATIONAL_PARAGRAPH, true)
        store.setLockEnabled(SelfControlLockType.NFC_TAG, true)

        charging = true
        assertEquals(CompositeLockEvaluator.EvaluationPlan.GrantImmediately, evaluator().evaluate())

        charging = false
        val choice = evaluator().evaluate()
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
        store.setCombinationMode(LockCombinationMode.ANY_ONE)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)

        val plan = evaluator().evaluate()
        assertEquals(
            CompositeLockEvaluator.EvaluationPlan.RequireAllInteractive(listOf(SelfControlLockType.QR_CODE)),
            plan
        )
    }

    @Test
    fun anyOneModeWithSingleInteractiveAndUnsatisfiedConditionStillShowsChooseDialog() {
        store.setCombinationMode(LockCombinationMode.ANY_ONE)
        store.setLockEnabled(SelfControlLockType.CHARGER, true)
        store.setLockEnabled(SelfControlLockType.QR_CODE, true)
        charging = false

        val plan = evaluator().evaluate()
        assertTrue(plan is CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive)
        val choosePlan = plan as CompositeLockEvaluator.EvaluationPlan.ChooseOneInteractive
        assertEquals(listOf(SelfControlLockType.QR_CODE), choosePlan.interactiveLocks)
        assertEquals(
            listOf(CompositeLockEvaluator.ConditionFailure.ChargerNotConnected),
            choosePlan.unsatisfiedConditions
        )
    }
}
