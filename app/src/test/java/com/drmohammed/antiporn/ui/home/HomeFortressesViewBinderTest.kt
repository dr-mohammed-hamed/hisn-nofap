package com.drmohammed.antiporn.ui.home

import com.drmohammed.antiporn.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
