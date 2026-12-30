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
    fun shouldScanSecondaryWindows_respectsSuppressBackgroundAnchorFallback() {
        val popupOnly = listOf(GuardNodeSnapshot(text = "إلغاء التأمين", isInActiveWindow = true))
        assertTrue(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, popupOnly, screenWidthPx = 1080))
        assertFalse(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, popupOnly, screenWidthPx = 1080, suppressBackgroundAnchorFallback = true))
        assertFalse(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = true, popupOnly, screenWidthPx = 1080))

        val popupWithCenteredAnchor = popupOnly + GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 540)
        assertFalse(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, popupWithCenteredAnchor, screenWidthPx = 1080))

        val noSignal = listOf(GuardNodeSnapshot(text = "WhatsApp", isInActiveWindow = true))
        assertTrue(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, noSignal, screenWidthPx = 1080))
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
    fun classifyTouchedProbes_identifiesHisnEvenWithClickableLockChild_unlessDirectSourceIsMenu() {
        val (kind, label) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/iv_lock", isClickable = true),
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true,
            directSourceIsMenuOrUnlock = false
        )
        assertEquals(TouchedCardKind.HISN, kind)
        assertEquals("حصن", label)

        val (menuKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/menu_item_lock", isClickable = true),
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true,
            directSourceIsMenuOrUnlock = true
        )
        assertEquals(TouchedCardKind.UNKNOWN, menuKind)

        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/lockable_task_view", "android.widget.FrameLayout"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_lock", "android.widget.ImageView"))
    }

    @Test
    fun classifyTouchedProbes_lockedOtherAppAndFileManagerStayOtherApp() {
        val (lockedOtherKind, lockedOtherLabel) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("", "", "com.miui.home:id/iv_lock", isClickable = true),
                TouchedNodeProbe("WhatsApp", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true,
            directSourceIsMenuOrUnlock = false
        )
        assertEquals(TouchedCardKind.OTHER_APP, lockedOtherKind)
        assertEquals("WhatsApp", lockedOtherLabel)

        val (fileManagerKind, fileManagerLabel) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("إدارة الملفات", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.OTHER_APP, fileManagerKind)
        assertEquals("إدارة الملفات", fileManagerLabel)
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
        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("com.miui.home:id/recents_container", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("com.miui.home:id/task_stack", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("", "com.miui.home.recents.views.TaskStackView"))
        assertTrue(RecentsLockGuardCardClassifier.isMultiCardListContainer("", "androidx.recyclerview.widget.RecyclerView"))
        assertFalse(RecentsLockGuardCardClassifier.isMultiCardListContainer("com.miui.home:id/task_view", "android.widget.FrameLayout"))
    }

    @Test
    fun looksLikeTaskContainer_rejectsChildViewsAndMultiCardLists_acceptsTrueContainers() {
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_thumbnail", "android.widget.ImageView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_header", "android.widget.LinearLayout"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_lock", "android.widget.ImageView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_title", "android.widget.TextView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_icon", "android.widget.ImageView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_badge", "android.widget.ImageView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_preview", "android.view.View"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view_dismiss", "android.widget.ImageView"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("", "com.miui.home.recents.views.TaskViewThumbnail"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("", "com.miui.home.recents.views.TaskViewHeader"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/recents_view", "android.widget.FrameLayout"))
        assertFalse(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/overview_panel", "androidx.recyclerview.widget.RecyclerView"))

        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_view", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("", "com.miui.home.recents.views.TaskView"))
        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_container", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.android.systemui:id/task_view_single", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.miui.home:id/task_card", "android.widget.FrameLayout"))
        assertTrue(RecentsLockGuardCardClassifier.looksLikeTaskContainer("com.example.menu:id/task_view", "android.widget.FrameLayout"))
    }

    @Test
    fun classifyTouchedProbes_prioritizesMenuThenHisnThenOtherAppAndIgnoresLockedBadges() {
        val (hisnWinsKind, hisnWinsLabel) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("WhatsApp", "", "com.miui.home:id/badge_label", isClickable = false),
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
            ),
            isInsideTaskContainer = true
        )
        assertEquals(TouchedCardKind.HISN, hisnWinsKind)
        assertEquals("حصن", hisnWinsLabel)

        // Direct click on a menu button returns UNKNOWN even when Hisn text is in the container
        val (directMenuWinsKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false),
                TouchedNodeProbe("", "", "com.miui.home:id/menu_item_multi_window", isClickable = true)
            ),
            isInsideTaskContainer = true,
            directSourceIsMenuOrUnlock = true
        )
        assertEquals(TouchedCardKind.UNKNOWN, directMenuWinsKind)

        // Child menu/lock icon inside a TaskView must NOT mask the Hisn card anchor
        val (hisnWithChildMenuKind, hisnWithChildMenuLabel) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
            probes = listOf(
                TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false),
                TouchedNodeProbe("", "", "com.miui.home:id/menu_item_multi_window", isClickable = true)
            ),
            isInsideTaskContainer = true,
            directSourceIsMenuOrUnlock = false
        )
        assertEquals(TouchedCardKind.HISN, hisnWithChildMenuKind)
        assertEquals("حصن", hisnWithChildMenuLabel)

        for (badge in listOf("مقفل", "مؤمن", "Locked", "مُقْفَل", "Pinned", "محمي")) {
            val (badgeOnlyKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
                probes = listOf(TouchedNodeProbe(badge, "", "com.miui.home:id/lock_label", isClickable = false)),
                isInsideTaskContainer = true
            )
            assertEquals("Expected UNKNOWN for badge=$badge", TouchedCardKind.UNKNOWN, badgeOnlyKind)

            val (badgeWithHisnKind, _) = RecentsLockGuardCardClassifier.classifyTouchedProbes(
                probes = listOf(
                    TouchedNodeProbe(badge, "", "com.miui.home:id/lock_label", isClickable = false),
                    TouchedNodeProbe("حصن", "", "com.miui.home:id/title", isClickable = false)
                ),
                isInsideTaskContainer = true
            )
            assertEquals("Expected HISN for badge=$badge with Hisn", TouchedCardKind.HISN, badgeWithHisnKind)
        }
    }

    @Test
    fun shouldScanSecondaryWindows_scansWhenMissingUnlockOrAnchorExceptOwnHint() {
        val neither = listOf(GuardNodeSnapshot(text = "Chrome", isInActiveWindow = true))
        val anchorOnly = listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 540))
        val unlockOnly = listOf(GuardNodeSnapshot(text = "إلغاء التأمين", isInActiveWindow = true))
        val both = anchorOnly + unlockOnly

        assertTrue(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, neither, screenWidthPx = 1080))
        assertTrue(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, anchorOnly, screenWidthPx = 1080))
        assertTrue(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, unlockOnly, screenWidthPx = 1080))
        assertFalse(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = false, both, screenWidthPx = 1080))
        assertFalse(RecentsLockGuardScanner.shouldScanSecondaryWindows(isOwnHint = true, neither, screenWidthPx = 1080))
    }
}
