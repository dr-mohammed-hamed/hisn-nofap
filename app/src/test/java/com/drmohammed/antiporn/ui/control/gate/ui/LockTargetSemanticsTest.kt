package com.drmohammed.antiporn.ui.control.gate.ui

import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LockTargetSemanticsTest {

    @Test
    fun resolveBehavior_classifiesAllFourTargetContextsAccurately() {
        assertEquals(
            LockTargetBehavior.PAGE_ENTRY,
            LockTargetSemantics.resolveBehavior(LockTargetIds.PAGE_WEB_FILTER)
        )
        assertEquals(
            LockTargetBehavior.POLICY_WEAKENING,
            LockTargetSemantics.resolveBehavior(LockTargetIds.WEB_DNS)
        )
        assertEquals(
            LockTargetBehavior.POLICY_WEAKENING,
            LockTargetSemantics.resolveBehavior(LockTargetIds.fortress("x"))
        )
        assertEquals(
            LockTargetBehavior.POLICY_WEAKENING,
            LockTargetSemantics.resolveBehavior(LockTargetIds.appGroup("g"))
        )
        assertEquals(
            LockTargetBehavior.POLICY_WEAKENING,
            LockTargetSemantics.resolveBehavior(LockTargetIds.appFreeze247("com.x"))
        )
        assertEquals(
            LockTargetBehavior.EARLY_UNLOCK_ACTION,
            LockTargetSemantics.resolveBehavior(LockTargetIds.FORTRESS_EARLY_UNLOCK)
        )
        assertEquals(
            LockTargetBehavior.EARLY_UNLOCK_ACTION,
            LockTargetSemantics.resolveBehavior(LockTargetIds.CURFEW_EARLY_UNLOCK)
        )
        assertEquals(
            LockTargetBehavior.APPROVAL_ACTION,
            LockTargetSemantics.resolveBehavior(LockTargetIds.APP_NEW_INSTALLS)
        )
        assertEquals(
            LockTargetBehavior.POLICY_WEAKENING,
            LockTargetSemantics.resolveBehavior(LockTargetIds.APP_UNFREEZE_GLOBAL)
        )
    }

    @Test
    fun standardLockOrder_matchesExactRequestedSequence_andExcludesTimeLock() {
        val expected = listOf(
            SelfControlLockType.QR_CODE,
            SelfControlLockType.GUARDIAN_APPROVAL,
            SelfControlLockType.NFC_TAG,
            SelfControlLockType.RANDOM_SECRET_CODE,
            SelfControlLockType.DELAYED_UNLOCK,
            SelfControlLockType.WILLPOWER_WINDOW,
            SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
            SelfControlLockType.CHARGER
        )
        assertEquals(expected, LockTargetSemantics.STANDARD_LOCK_ORDER)
        assertFalse(SelfControlLockType.TIME_LOCK_VAULT in LockTargetSemantics.STANDARD_LOCK_ORDER)
    }

    @Test
    fun outcomeLabelRes_coversEverySelfControlLockType() {
        for (type in SelfControlLockType.entries) {
            assertNotEquals(0, LockTargetSemantics.outcomeLabelRes(type))
        }
    }

    @Test
    fun guardianPromptRes_coversEveryLockTargetBehavior() {
        for (behavior in LockTargetBehavior.entries) {
            assertNotEquals(0, behavior.configurePromptRes)
            assertNotEquals(0, behavior.guardianPromptRes)
        }
    }
}
