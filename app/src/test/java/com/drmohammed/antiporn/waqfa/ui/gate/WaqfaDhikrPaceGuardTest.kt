package com.drmohammed.antiporn.waqfa.ui.gate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaqfaDhikrPaceGuardTest {

    @Test
    fun `normal pace never triggers warning`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(0L))
        assertFalse(guard.onTap(500L))
        assertFalse(guard.onTap(1_000L))
        assertFalse(guard.onTap(1_380L))
        assertFalse(guard.onTap(1_900L))
    }

    @Test
    fun `single accidental quick tap does not trigger false positive`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(0L))
        assertFalse(guard.onTap(200L))
        assertFalse(guard.onTap(700L))
        assertFalse(guard.onTap(900L))
    }

    @Test
    fun `two or more consecutive rapid taps trigger warning and respect cooldown`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(0L))
        assertFalse(guard.onTap(200L))
        assertTrue(guard.onTap(400L))
        // Still within 1500ms cooldown from warning at 400ms
        assertFalse(guard.onTap(600L))
        assertFalse(guard.onTap(1_000L))
        assertFalse(guard.onTap(1_300L))
        assertFalse(guard.onTap(1_600L))
        // Cooldown elapsed (1900 - 400 >= 1500) while still tapping rapidly
        assertTrue(guard.onTap(1_900L))
    }

    @Test
    fun `slowing down resets rapid streak`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(0L))
        assertFalse(guard.onTap(200L))
        // Natural pause resets streak
        assertFalse(guard.onTap(700L))
        // Single quick tap after pause does not warn
        assertFalse(guard.onTap(850L))
        // Second consecutive quick tap warns
        assertTrue(guard.onTap(1_000L))
    }

    @Test
    fun `reset clears tracked state and cooldown`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(0L))
        assertFalse(guard.onTap(150L))
        assertTrue(guard.onTap(300L))

        guard.reset()

        assertFalse(guard.onTap(350L))
        assertFalse(guard.onTap(500L))
        assertTrue(guard.onTap(650L))
    }

    @Test
    fun `clock going backward is handled safely without warning`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.onTap(5_000L))
        assertFalse(guard.onTap(5_200L))
        assertFalse(guard.onTap(1_000L))
        assertFalse(guard.onTap(1_150L))
        assertTrue(guard.onTap(1_300L))
    }
}
