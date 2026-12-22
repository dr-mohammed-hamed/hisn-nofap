package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.provisioning.coach.overlay.CoachKeypadLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachKeypadLogicTest {

    @Test
    fun appendDigit_acceptsUpToSixAsciiDigitsOnly() {
        val logic = CoachKeypadLogic()
        assertFalse(logic.appendDigit('a'))
        assertFalse(logic.appendDigit('٥'))
        assertFalse(logic.appendDigit('-'))
        assertEquals(0, logic.length())

        "123456".forEach { assertTrue(logic.appendDigit(it)) }
        assertFalse(logic.appendDigit('7'))
        assertEquals("123456", logic.digits())
        assertEquals("1", logic.digitAt(0))
        assertEquals("6", logic.digitAt(5))
        assertEquals("", logic.digitAt(6))
    }

    @Test
    fun backspaceAndClear_behaveCorrectly() {
        val logic = CoachKeypadLogic()
        assertFalse(logic.backspace())

        "429".forEach { logic.appendDigit(it) }
        assertTrue(logic.backspace())
        assertEquals("42", logic.digits())

        logic.clear()
        assertEquals("", logic.digits())
        assertEquals(0, logic.length())
    }

    @Test
    fun canSubmit_validatesLengthPortAndPromotingFlag() {
        val logic = CoachKeypadLogic()
        "12345".forEach { logic.appendDigit(it) }
        assertFalse(logic.canSubmit(pairingPort = 41234, isPromoting = false))

        logic.appendDigit('6')
        assertFalse(logic.canSubmit(pairingPort = 0, isPromoting = false))
        assertFalse(logic.canSubmit(pairingPort = -1, isPromoting = false))
        assertFalse(logic.canSubmit(pairingPort = 70000, isPromoting = false))
        assertFalse(logic.canSubmit(pairingPort = 41234, isPromoting = true))
        assertTrue(logic.canSubmit(pairingPort = 41234, isPromoting = false))
    }
}
