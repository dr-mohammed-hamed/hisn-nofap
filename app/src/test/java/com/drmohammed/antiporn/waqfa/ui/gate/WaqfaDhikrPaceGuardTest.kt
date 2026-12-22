package com.drmohammed.antiporn.waqfa.ui.gate

import org.junit.Assert.assertEquals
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

    @Test
    fun `evaluateTap keeps isRapid true during warning cooldown so ignored taps stay blocked`() {
        val guard = WaqfaDhikrPaceGuard()
        assertFalse(guard.evaluateTap(0L).isRapid)
        assertFalse(guard.evaluateTap(200L).isRapid)

        val firstRapid = guard.evaluateTap(400L)
        assertTrue(firstRapid.isRapid)
        assertTrue(firstRapid.shouldWarn)

        val duringCooldown = guard.evaluateTap(600L)
        assertTrue(duringCooldown.isRapid)
        assertFalse(duringCooldown.shouldWarn)

        val afterCooldown = guard.evaluateTap(1_900L)
        // delta from 600 to 1900 is 1300ms >= 380ms, so slowing down clears streak
        assertFalse(afterCooldown.isRapid)
        assertFalse(afterCooldown.shouldWarn)
    }

    @Test
    fun `recommendedMinIntervalMs scales with phrase word count`() {
        assertEquals(380L, WaqfaDhikrPaceGuard.recommendedMinIntervalMs("سبحان الله"))
        assertEquals(380L, WaqfaDhikrPaceGuard.recommendedMinIntervalMs("الحمد لله"))
        assertEquals(520L, WaqfaDhikrPaceGuard.recommendedMinIntervalMs("لا إله إلا الله"))
        assertEquals(520L, WaqfaDhikrPaceGuard.recommendedMinIntervalMs("اللهم صل على النبي"))
        assertEquals(680L, WaqfaDhikrPaceGuard.recommendedMinIntervalMs("لا حول ولا قوة إلا بالله العلي العظيم"))
    }
}
