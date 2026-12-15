package com.drmohammed.antiporn.accessibility.guard

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsLockGuardScannerTest {

    @Test
    fun scanEventHint_isClickEvent_respectsClickAndCarryoverFlags() {
        val clickHint = ScanEventHint(
            packageName = "com.miui.home",
            className = "android.widget.ImageView",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
            safeText = "",
            contentDesc = ""
        )
        assertTrue(clickHint.isClickEvent)

        val longClickHint = clickHint.copy(eventType = AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        assertTrue(longClickHint.isClickEvent)

        val windowHint = clickHint.copy(
            eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            isClickCarryover = false
        )
        assertFalse(windowHint.isClickEvent)

        val carryoverHint = windowHint.copy(isClickCarryover = true)
        assertTrue(carryoverHint.isClickEvent)

        val followUpHint = clickHint.copy(isFollowUpScan = true)
        assertFalse(followUpHint.isClickEvent)
    }

    @Test
    fun extractClickedNodeSnapshot_returnsNullForNullEvent() {
        assertNull(RecentsLockGuardScanner.extractClickedNodeSnapshot(null))
    }
}
