package com.drmohammed.antiporn.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class HisnChipBarExtTest {

    @Test
    fun computeCenterScrollX_centersChipInMiddleOfContent() {
        val scrollX = HisnChipBarMath.computeCenterScrollX(
            chipLeft = 400,
            chipWidth = 100,
            viewportWidth = 300,
            contentWidth = 1000
        )
        assertEquals(300, scrollX)
    }

    @Test
    fun computeCenterScrollX_clampsToZeroNearStart() {
        val scrollX = HisnChipBarMath.computeCenterScrollX(
            chipLeft = 20,
            chipWidth = 80,
            viewportWidth = 300,
            contentWidth = 1000
        )
        assertEquals(0, scrollX)
    }

    @Test
    fun computeCenterScrollX_clampsToMaxScrollNearEnd() {
        val scrollX = HisnChipBarMath.computeCenterScrollX(
            chipLeft = 900,
            chipWidth = 100,
            viewportWidth = 300,
            contentWidth = 1000
        )
        assertEquals(700, scrollX)
    }

    @Test
    fun computeCenterScrollX_returnsZeroWhenContentFitsViewport() {
        val scrollX = HisnChipBarMath.computeCenterScrollX(
            chipLeft = 50,
            chipWidth = 80,
            viewportWidth = 400,
            contentWidth = 300
        )
        assertEquals(0, scrollX)
    }

    @Test
    fun filterChipAlpha_dimsOnlyUncheckedEmptyNonAllChips() {
        assertEquals(0.80f, HisnChipBarMath.filterChipAlpha(count = 0, isChecked = false, isAllFilter = false))
        assertEquals(1.0f, HisnChipBarMath.filterChipAlpha(count = 0, isChecked = true, isAllFilter = false))
        assertEquals(1.0f, HisnChipBarMath.filterChipAlpha(count = 0, isChecked = false, isAllFilter = true))
        assertEquals(1.0f, HisnChipBarMath.filterChipAlpha(count = 4, isChecked = false, isAllFilter = false))
    }
}
