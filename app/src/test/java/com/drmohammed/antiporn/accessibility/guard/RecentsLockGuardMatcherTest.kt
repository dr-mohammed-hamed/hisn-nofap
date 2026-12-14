package com.drmohammed.antiporn.accessibility.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsLockGuardMatcherTest {

    @Test
    fun blocksMiuiRecentsUnlockMenuInArabic() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun blocksMiuiRecentsLockIconByViewId() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "Hisn"),
                GuardNodeSnapshot(viewIdResourceName = "com.miui.home:id/menu_item_lock")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnStaticLockedBadgeInRecentsButBlocksClickableLockIcon() {
        val staticBadgeResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/iv_lock",
                    isClickable = false
                )
            )
        )
        assertFalse(staticBadgeResult.shouldBlock)

        val clickableLockResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/iv_lock",
                    isClickable = true
                )
            )
        )
        assertTrue(clickableLockResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, clickableLockResult.matchType)
    }

    @Test
    fun blocksSamsungOneUiStopKeepingOpen() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.sec.android.app.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "Stop keeping open")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)

        val arabicResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.sec.android.app.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "إيقاف الإبقاء مفتوحاً")
            )
        )
        assertTrue(arabicResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, arabicResult.matchType)
    }

    @Test
    fun blocksColorOsUnlockMenu() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "Hisn"),
                GuardNodeSnapshot(text = "Unlock")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun blocksMiuiSecurityCenterLockAppsScreenWithHisn() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.securitycenter",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "قفل التطبيقات"),
                GuardNodeSnapshot(text = "حِصْن")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnHomeScreenWithHisnIcon() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "WhatsApp"),
                GuardNodeSnapshot(text = "Chrome")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnUnrelatedAppUnlockMenu() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "WhatsApp"),
                GuardNodeSnapshot(text = "Unlock")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveInNormalApps() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.chrome",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "Hisn"),
                GuardNodeSnapshot(text = "Unlock")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun blocksRealmeColorOsUnlockMenuInArabic() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن", centerX = 540),
                GuardNodeSnapshot(text = "إلغاء التأمين"),
                GuardNodeSnapshot(text = "تقسيم الشاشة"),
                GuardNodeSnapshot(text = "إدارة")
            ),
            screenWidthPx = 1080
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun blocksRealmeManagePopupWhenPairedWithSiblingAndHisnAnchor() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن", centerX = 540),
                GuardNodeSnapshot(text = "تقسيم الشاشة"),
                GuardNodeSnapshot(text = "إدارة")
            ),
            screenWidthPx = 1080
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnStandaloneManageOnHomeScreen() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن"),
                GuardNodeSnapshot(text = "إدارة")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun blocksPopupWindowUsingRecentHisnAnchorWhenBackgroundHidden() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "إلغاء التأمين"),
                GuardNodeSnapshot(text = "تقسيم الشاشة"),
                GuardNodeSnapshot(text = "إدارة")
            ),
            recentHisnAnchorActive = true
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveWhenHisnCardIsPeekingOnEdgeWhileOtherAppMenuIsOpen() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "WhatsApp", isInActiveWindow = false, centerX = 540),
                GuardNodeSnapshot(text = "حصن", isInActiveWindow = false, centerX = 1010),
                GuardNodeSnapshot(text = "تقسيم الشاشة", isInActiveWindow = true, centerX = 400),
                GuardNodeSnapshot(text = "إدارة", isInActiveWindow = true, centerX = 400)
            ),
            recentHisnAnchorActive = false,
            screenWidthPx = 1080
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun blocksColorOsPhoneManagerAndSettingsLockedAppsScreen() {
        val phoneManagerResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.coloros.phonemanager",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "التطبيقات المؤمنة"),
                GuardNodeSnapshot(text = "حصن", centerX = 950)
            ),
            screenWidthPx = 1080
        )
        assertTrue(phoneManagerResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, phoneManagerResult.matchType)

        val settingsResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.settings",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "تأمين التطبيقات"),
                GuardNodeSnapshot(text = "حصن", centerX = 950)
            ),
            screenWidthPx = 1080
        )
        assertTrue(settingsResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, settingsResult.matchType)
    }

    @Test
    fun doesNotFalsePositiveWhenCenteredHisnCardIsInBackgroundWindowWhileOtherAppMenuIsOpen() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن", isInActiveWindow = false, centerX = 540),
                GuardNodeSnapshot(text = "تقسيم الشاشة", isInActiveWindow = true, centerX = 400),
                GuardNodeSnapshot(text = "إدارة", isInActiveWindow = true, centerX = 400)
            ),
            recentHisnAnchorActive = false,
            screenWidthPx = 1080
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun containsHisnAnchor_respectsHorizontalCenterBandActiveWindowAndUnknownBounds() {
        // 15% of 1080 = 162, 85% of 1080 = 918
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 161)),
                screenWidthPx = 1080
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 162)),
                screenWidthPx = 1080
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 918)),
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 919)),
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = false, centerX = 540)),
                screenWidthPx = 1080
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = -1)),
                screenWidthPx = 1080
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 10)),
                screenWidthPx = 0
            )
        )
    }

    @Test
    fun blocksLauncherWhenSecurityScreenMarkerAppearsWithHisnAnchor() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 540),
                GuardNodeSnapshot(text = "التطبيقات المؤمنة", isInActiveWindow = true, centerX = 540)
            ),
            screenWidthPx = 1080
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, result.matchType)
    }
}
