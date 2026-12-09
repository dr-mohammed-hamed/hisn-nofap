package com.drmohammed.antiporn.ui.home

import com.drmohammed.antiporn.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeFortressesViewBinderTest {

    @Test
    fun `solo emergency fortress resolves to legacy hero size spec`() {
        val spec = HomeFortressesViewBinder.resolveFortressButtonSizeSpec(hasCustomFortresses = false)

        assertEquals(R.dimen.hisn_fortress_hero_height, spec.minHeightRes)
        assertEquals(R.dimen.hisn_fortress_hero_corner_radius, spec.cornerRadiusRes)
        assertEquals(R.dimen.hisn_fortress_hero_text_size, spec.textSizeRes)
    }

    @Test
    fun `multiple fortresses resolve to uniform intermediate size spec`() {
        val soloSpec = HomeFortressesViewBinder.resolveFortressButtonSizeSpec(hasCustomFortresses = false)
        val multiSpec = HomeFortressesViewBinder.resolveFortressButtonSizeSpec(hasCustomFortresses = true)

        assertEquals(R.dimen.hisn_fortress_multi_height, multiSpec.minHeightRes)
        assertEquals(R.dimen.hisn_fortress_multi_corner_radius, multiSpec.cornerRadiusRes)
        assertEquals(R.dimen.hisn_fortress_multi_text_size, multiSpec.textSizeRes)
        assertNotEquals(soloSpec, multiSpec)
    }

    @Test
    fun `formatCountdown formats hours and minutes only without seconds`() {
        val formatHm: (Long, Long) -> String = { h, m -> "$h س $m د" }
        val formatM: (Long) -> String = { m -> "$m د" }

        assertEquals("45 د", HomeFortressesViewBinder.formatCountdown(44 * 60_000L + 15_000L, formatHm, formatM))
        assertEquals("1 س 30 د", HomeFortressesViewBinder.formatCountdown(90 * 60_000L, formatHm, formatM))
        assertEquals("0 د", HomeFortressesViewBinder.formatCountdown(0L, formatHm, formatM))
    }

    @Test
    fun `resolveBlockedFeedbackMessageRes returns curfew message when curfew is active`() {
        val msgRes = HomeFortressesViewBinder.resolveBlockedFeedbackMessageRes(
            isCurfewActive = true,
            isAnyFortressActive = true
        )
        assertEquals(R.string.toast_curfew_blocks_fortress, msgRes)
    }

    @Test
    fun `resolveBlockedFeedbackMessageRes returns another fortress message when another fortress is active`() {
        val msgRes = HomeFortressesViewBinder.resolveBlockedFeedbackMessageRes(
            isCurfewActive = false,
            isAnyFortressActive = true
        )
        assertEquals(R.string.toast_fortress_another_active, msgRes)
    }

    @Test
    fun `resolveBlockedFeedbackMessageRes returns null when unblocked`() {
        val msgRes = HomeFortressesViewBinder.resolveBlockedFeedbackMessageRes(
            isCurfewActive = false,
            isAnyFortressActive = false
        )
        assertNull(msgRes)
    }
}
