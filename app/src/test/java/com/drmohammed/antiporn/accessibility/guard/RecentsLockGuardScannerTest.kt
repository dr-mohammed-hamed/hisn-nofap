package com.drmohammed.antiporn.accessibility.guard

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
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
    fun extractTouchedCardResult_returnsNullForNullEvent() {
        assertNull(RecentsLockGuardCardClassifier.extractTouchedCardResult(null).snapshot)
        assertEquals(TouchedCardKind.UNKNOWN, RecentsLockGuardCardClassifier.extractTouchedCardResult(null).cardKind)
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

    @Test
    fun classifyTouchedProbes_identifiesHisnCardInsideTaskContainer() {
        val (kind, label) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/task_view_thumbnail", isClickable = true),
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.HISN, kind)
        assertEquals("حصن", label)
    }

    @Test
    fun classifyTouchedProbes_identifiesNeighborHisnGramCardAsOtherApp() {
        val (kind, label) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/task_view_thumbnail", isClickable = true),
                TouchedNodeProbe("HisnGram", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.OTHER_APP, kind)
        assertEquals("HisnGram", label)
    }

    @Test
    fun classifyTouchedProbes_ignoresStaticNonClickableLockBadgeInsideHisnCard() {
        val (kind, label) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/iv_lock", isClickable = false),
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.HISN, kind)
        assertEquals("حصن", label)
    }

    @Test
    fun classifyTouchedProbes_neverClassifiesUnlockMenuOrChromeAsOtherApp() {
        val (unlockKind, unlockLabel) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(TouchedNodeProbe("إلغاء القفل", "", "com.miui.home:id/menu_item_lock", isClickable = true)),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.UNKNOWN, unlockKind)
        assertEquals("", unlockLabel)

        val (chromeKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(TouchedNodeProbe("مسح الكل", "", "com.miui.home:id/clear_all", isClickable = true)),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.UNKNOWN, chromeKind)

        val (optionsKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(TouchedNodeProbe("Options", "", "com.miui.home:id/btn_more", isClickable = true)),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.UNKNOWN, optionsKind)

        val (outsideKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(TouchedNodeProbe("Chrome", "", "com.miui.home:id/title", isClickable = false)),
            isInsideTaskContainer = false
        )
        assertEquals(TouchedCardKind.UNKNOWN, outsideKind)

        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("com.miui.home:id/recents_view", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("", "androidx.recyclerview.widget.RecyclerView"))
        assertFalse(RecentsLockGuardCardClassifier.isMultiCardListContainer("com.miui.home:id/task_view", "android.widget.FrameLayout"))
    }
}
