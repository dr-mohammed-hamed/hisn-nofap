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

    @Test
    fun resolveMaxTreeNodes_expandsBudgetOnlyForOemSecurityPackages() {
        assertTrue(
            RecentsLockGuardScanner.resolveMaxTreeNodes("com.miui.securitycenter") >
                RecentsLockGuardScanner.resolveMaxTreeNodes("com.android.launcher")
        )
        assertTrue(
            RecentsLockGuardScanner.resolveMaxTreeNodes("com.coloros.phonemanager") >
                RecentsLockGuardScanner.resolveMaxTreeNodes(RecentsLockGuardPackages.SYSTEM_UI_PACKAGE)
        )
    }

    @Test
    fun shouldFallbackToBackgroundWindows_runsOnlyWhenUnlockSignalPresentAndNoCenteredAnchor() {
        val popupOnly = listOf(GuardNodeSnapshot(text = "إلغاء التأمين", isInActiveWindow = true))
        assertTrue(RecentsLockGuardScanner.shouldFallbackToBackgroundWindows(isOwnHint = false, popupOnly, screenWidthPx = 1080))
        assertFalse(RecentsLockGuardScanner.shouldFallbackToBackgroundWindows(isOwnHint = true, popupOnly, screenWidthPx = 1080))

        val popupWithCenteredAnchor = popupOnly + GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 540)
        assertFalse(RecentsLockGuardScanner.shouldFallbackToBackgroundWindows(isOwnHint = false, popupWithCenteredAnchor, screenWidthPx = 1080))

        val noSignal = listOf(GuardNodeSnapshot(text = "WhatsApp", isInActiveWindow = true))
        assertFalse(RecentsLockGuardScanner.shouldFallbackToBackgroundWindows(isOwnHint = false, noSignal, screenWidthPx = 1080))
    }

    @Test
    fun isBackgroundAnchorAccepted_acceptsCenteredHisnAndRejectsPeekingSideCard() {
        assertTrue(
            RecentsLockGuardScanner.isBackgroundAnchorAccepted(
                text = "حصن",
                contentDescription = "",
                centerX = 540,
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardScanner.isBackgroundAnchorAccepted(
                text = "حصن",
                contentDescription = "",
                centerX = 1010,
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardScanner.isBackgroundAnchorAccepted(
                text = "حصن",
                contentDescription = "",
                centerX = -1,
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardScanner.isBackgroundAnchorAccepted(
                text = "WhatsApp",
                contentDescription = "",
                centerX = 540,
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardScanner.isBackgroundAnchorAccepted(
                text = "حصن",
                contentDescription = "",
                centerX = 540,
                screenWidthPx = 0
            )
        )
    }
}
