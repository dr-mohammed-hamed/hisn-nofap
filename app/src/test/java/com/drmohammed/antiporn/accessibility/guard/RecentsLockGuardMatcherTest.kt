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

        val passiveClickableLockResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/iv_lock",
                    isClickable = true
                )
            ),
            isClickEvent = false
        )
        assertFalse(passiveClickableLockResult.shouldBlock)

        val clickableLockResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/iv_lock",
                    isClickable = true
                )
            ),
            isClickEvent = true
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

    @Test
    fun systemUiNeverTriggersOemSecurityLockManager() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = RecentsLockGuardPackages.SYSTEM_UI_PACKAGE,
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 540),
                GuardNodeSnapshot(text = "التطبيقات المؤمنة", isInActiveWindow = true, centerX = 540),
                GuardNodeSnapshot(text = "التشغيل التلقائي", isInActiveWindow = true, centerX = 540)
            ),
            screenWidthPx = 1080
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun settingsAccessibilityScreenDoesNotFalsePositiveEvenWithHisnAndAutostart() {
        val arabicAccessibilityResult = RecentsLockGuardMatcher.evaluate(
            packageName = RecentsLockGuardPackages.SETTINGS_PACKAGE,
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن"),
                GuardNodeSnapshot(text = "التشغيل التلقائي"),
                GuardNodeSnapshot(text = "إمكانية الوصول")
            )
        )
        assertFalse(arabicAccessibilityResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, arabicAccessibilityResult.matchType)

        val englishAccessibilityResult = RecentsLockGuardMatcher.evaluate(
            packageName = RecentsLockGuardPackages.SETTINGS_PACKAGE,
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "Hisn"),
                GuardNodeSnapshot(text = "Autostart"),
                GuardNodeSnapshot(text = "Accessibility")
            )
        )
        assertFalse(englishAccessibilityResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, englishAccessibilityResult.matchType)
    }

    @Test
    fun isPotentialHisnAnchor_andHasUnlockOrMenuSignal_workAsExpected() {
        assertTrue(RecentsLockGuardMatcher.isPotentialHisnAnchor("حِصْن", ""))
        assertTrue(RecentsLockGuardMatcher.isPotentialHisnAnchor("", "Hisn App"))
        assertFalse(RecentsLockGuardMatcher.isPotentialHisnAnchor("WhatsApp", "Messaging"))

        assertTrue(
            RecentsLockGuardMatcher.hasUnlockOrMenuSignal(
                listOf(GuardNodeSnapshot(text = "إلغاء التأمين"))
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.hasUnlockOrMenuSignal(
                listOf(GuardNodeSnapshot(text = "حصن"), GuardNodeSnapshot(text = "WhatsApp"))
            )
        )
    }

    @Test
    fun doesNotFalsePositiveOnHisnAlMuslimOrWordSubstrings() {
        val hisnAlMuslimResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حصن المسلم"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            )
        )
        assertFalse(hisnAlMuslimResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, hisnAlMuslimResult.matchType)

        val substringWordResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "محصن"),
                GuardNodeSnapshot(text = "حصني"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            )
        )
        assertFalse(substringWordResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, substringWordResult.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnLongDescriptiveSentenceWithHisnAndRemoveLock() {
        val longSentence = "هذا شرح طويل لإعدادات تطبيق حصن وكيفية الحفاظ على عمله في الخلفية بدون مشاكل"
        assertTrue(longSentence.length > 48)
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = longSentence),
                GuardNodeSnapshot(text = "إزالة القفل")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun blocksValidPunctuatedAndPrefixedHisnAnchorsWithUnlockAction() {
        val punctuatedResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن، مقفل"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            )
        )
        assertTrue(punctuatedResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, punctuatedResult.matchType)

        val prefixedResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "تطبيق حِصْن"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            )
        )
        assertTrue(prefixedResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, prefixedResult.matchType)
    }

    @Test
    fun doesNotFalsePositiveOnHomeScreenCleanerWidgetsOrAppLockShortcuts() {
        val boostArabicResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "تعزيز السرعة")
            )
        )
        assertFalse(boostArabicResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, boostArabicResult.matchType)

        val boostEnglishResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "Boost Speed")
            )
        )
        assertFalse(boostEnglishResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, boostEnglishResult.matchType)

        val appLockShortcutResult = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "قفل التطبيقات")
            )
        )
        assertFalse(appLockShortcutResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, appLockShortcutResult.matchType)
    }

    @Test
    fun requiresClickableForTaskLockAndKeepOpenViewIds() {
        val staticTaskLock = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/task_lock",
                    isClickable = false
                )
            )
        )
        assertFalse(staticTaskLock.shouldBlock)

        val staticKeepOpen = RecentsLockGuardMatcher.evaluate(
            packageName = "com.sec.android.app.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.sec.android.app.launcher:id/keep_open",
                    isClickable = false
                )
            )
        )
        assertFalse(staticKeepOpen.shouldBlock)

        val passiveClickableTaskLock = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/task_lock",
                    isClickable = true
                )
            ),
            isClickEvent = false
        )
        assertFalse(passiveClickableTaskLock.shouldBlock)

        val passiveClickableKeepOpen = RecentsLockGuardMatcher.evaluate(
            packageName = "com.sec.android.app.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.sec.android.app.launcher:id/keep_open",
                    isClickable = true
                )
            ),
            isClickEvent = false
        )
        assertFalse(passiveClickableKeepOpen.shouldBlock)

        val clickableTaskLock = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.miui.home:id/task_lock",
                    isClickable = true
                )
            ),
            isClickEvent = true
        )
        assertTrue(clickableTaskLock.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, clickableTaskLock.matchType)

        val clickableKeepOpen = RecentsLockGuardMatcher.evaluate(
            packageName = "com.sec.android.app.launcher",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(
                    viewIdResourceName = "com.sec.android.app.launcher:id/keep_open",
                    isClickable = true
                )
            ),
            isClickEvent = true
        )
        assertTrue(clickableKeepOpen.shouldBlock)
        assertEquals(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, clickableKeepOpen.matchType)
    }

    @Test
    fun doesNotFalsePositiveInSettingsWhenHisnAnchorIsInBackgroundWindow() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.settings",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "تأمين التطبيقات", isInActiveWindow = true),
                GuardNodeSnapshot(text = "حصن", isInActiveWindow = false)
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveInSettingsAppInfoOrBatteryScreenWithHisn() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.settings",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "التشغيل التلقائي"),
                GuardNodeSnapshot(text = "حدود استخدام الخلفية")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun doesNotFalsePositiveInSettingsHisnAccessibilityDetailScreen() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.settings",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "استخدام الخدمة"),
                GuardNodeSnapshot(text = "تأمين التطبيقات")
            )
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun isRecentsOrPopupContext_returnsFalseForPlainHomeScreenLauncher() {
        val result = RecentsLockGuardMatcher.isRecentsOrPopupContext(
            packageName = "com.miui.home",
            className = "com.miui.home.launcher.Launcher",
            nodes = listOf(
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "WhatsApp")
            )
        )
        assertFalse(result)
    }

    @Test
    fun isRecentsOrPopupContext_returnsTrueForRecentsActivityOrPopupWindow() {
        val result = RecentsLockGuardMatcher.isRecentsOrPopupContext(
            packageName = "com.miui.home",
            className = "com.miui.home.recents.RecentsActivity",
            nodes = emptyList()
        )
        assertTrue(result)
    }

    @Test
    fun isRecentsOrPopupContext_returnsTrueForSystemUiAndMenuSignals() {
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = RecentsLockGuardPackages.SYSTEM_UI_PACKAGE,
                className = "android.widget.FrameLayout",
                nodes = emptyList()
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "android.widget.FrameLayout",
                nodes = listOf(GuardNodeSnapshot(text = "Unlock"))
            )
        )
    }

    @Test
    fun isRecentsOrPopupContext_returnsTrueForRealmeRecentsOverviewViewIdsOnMenuButtonClick() {
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.oppo.launcher",
                className = "android.widget.ImageButton",
                nodes = listOf(
                    GuardNodeSnapshot(viewIdResourceName = "com.oppo.launcher:id/overview_panel"),
                    GuardNodeSnapshot(viewIdResourceName = "com.oppo.launcher:id/menu_button", contentDescription = "المزيد"),
                    GuardNodeSnapshot(text = "حصن", viewIdResourceName = "com.oppo.launcher:id/title_view")
                )
            )
        )
    }

    @Test
    fun blocksStrictLockManagerInAndroidSettings() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.android.settings",
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "التطبيقات المؤمنة"),
                GuardNodeSnapshot(text = "حِصْن")
            )
        )
        assertTrue(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, result.matchType)
    }

    @Test
    fun settingsLockedAppsScreenIsNotSuppressedByGenericAppInfoOrNotificationsLabels() {
        val englishResult = RecentsLockGuardMatcher.evaluate(
            packageName = RecentsLockGuardPackages.SETTINGS_PACKAGE,
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "Locked apps"),
                GuardNodeSnapshot(text = "Hisn"),
                GuardNodeSnapshot(text = "App info"),
                GuardNodeSnapshot(text = "Notifications")
            )
        )
        assertTrue(englishResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, englishResult.matchType)

        val arabicResult = RecentsLockGuardMatcher.evaluate(
            packageName = RecentsLockGuardPackages.SETTINGS_PACKAGE,
            isDefaultLauncher = false,
            nodes = listOf(
                GuardNodeSnapshot(text = "التطبيقات المؤمنة"),
                GuardNodeSnapshot(text = "حِصْن"),
                GuardNodeSnapshot(text = "معلومات التطبيق"),
                GuardNodeSnapshot(text = "الإشعارات")
            )
        )
        assertTrue(arabicResult.shouldBlock)
        assertEquals(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, arabicResult.matchType)
    }

    @Test
    fun containsHisnAnchor_acceptsFullyVisibleRightColumnRtlCardInTwoColumnGrid() {
        assertTrue(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(
                    GuardNodeSnapshot(
                        text = "حصن",
                        isInActiveWindow = true,
                        centerX = 925,
                        left = 875,
                        right = 975
                    )
                ),
                screenWidthPx = 1080
            )
        )
    }

    @Test
    fun containsHisnAnchor_rejectsOffScreenClippedPeekingCardEvenWithBounds() {
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(
                    GuardNodeSnapshot(
                        text = "حصن",
                        isInActiveWindow = true,
                        centerX = 1100,
                        left = 980,
                        right = 1220
                    )
                ),
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(
                    GuardNodeSnapshot(
                        text = "حصن",
                        isInActiveWindow = true,
                        centerX = -20,
                        left = -120,
                        right = 80
                    )
                ),
                screenWidthPx = 1080
            )
        )
        // Viewport-clipped peeking cards abutting screen edges must be rejected
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(
                    GuardNodeSnapshot(
                        text = "حصن",
                        isInActiveWindow = true,
                        centerX = 1030,
                        left = 980,
                        right = 1080
                    )
                ),
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(
                    GuardNodeSnapshot(
                        text = "حصن",
                        isInActiveWindow = true,
                        centerX = 50,
                        left = 0,
                        right = 100
                    )
                ),
                screenWidthPx = 1080
            )
        )
        // Outer 5% edge-sliver boundaries (5% of 1080 = 54, 95% = 1026)
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 30, left = 6, right = 54)),
                screenWidthPx = 1080
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 1050, left = 1026, right = 1074)),
                screenWidthPx = 1080
            )
        )
        // Non-abutting edge peeking card near right edge (within 4% abut zone with centerX > 85%)
        assertFalse(
            RecentsLockGuardMatcher.containsHisnAnchor(
                listOf(GuardNodeSnapshot(text = "حصن", isInActiveWindow = true, centerX = 1000, left = 950, right = 1050)),
                screenWidthPx = 1080
            )
        )
    }

    @Test
    fun evaluate_doesNotMatchHisnGramAsHisnAnchor() {
        val result = RecentsLockGuardMatcher.evaluate(
            packageName = "com.miui.home",
            isDefaultLauncher = true,
            nodes = listOf(
                GuardNodeSnapshot(text = "HisnGram"),
                GuardNodeSnapshot(text = "إلغاء القفل")
            ),
            recentHisnAnchorActive = false
        )
        assertFalse(result.shouldBlock)
        assertEquals(RecentsGuardMatchType.NONE, result.matchType)
    }

    @Test
    fun isRecentsOrPopupContext_recognizesMiuiHyperOsIdsClassesAndPairedChromeLabels() {
        assertFalse(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "com.miui.home.launcher.Workspace",
                nodes = listOf(GuardNodeSnapshot(text = "حصن"))
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "com.miui.home.recents.views.RecentMenuView",
                nodes = emptyList()
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "com.miui.home.recents.views.TaskStackView",
                nodes = emptyList()
            )
        )
        val miuiIds = listOf(
            "com.miui.home:id/recents_container",
            "com.miui.home:id/clearanimview",
            "com.miui.home:id/clear_anim_view",
            "com.miui.home:id/task_stack",
            "com.miui.home:id/small_window",
            "com.miui.home:id/recent_menu",
            "com.miui.home:id/menu_item_lock",
            "com.miui.home:id/menu_item_multi_window",
            "com.miui.home:id/menu_item_app_info",
            "com.miui.home:id/recent_card",
            "com.miui.home:id/recents_panel"
        )
        for (id in miuiIds) {
            assertTrue(
                "Expected Recents context for id=$id",
                RecentsLockGuardMatcher.isRecentsOrPopupContext(
                    packageName = "com.miui.home",
                    className = "android.widget.FrameLayout",
                    nodes = listOf(GuardNodeSnapshot(viewIdResourceName = id))
                )
            )
        }
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "android.widget.FrameLayout",
                nodes = listOf(
                    GuardNodeSnapshot(text = "النوافذ المنبثقة"),
                    GuardNodeSnapshot(text = "مسح الكل")
                )
            )
        )
        assertTrue(
            RecentsLockGuardMatcher.isRecentsOrPopupContext(
                packageName = "com.miui.home",
                className = "android.widget.FrameLayout",
                nodes = listOf(
                    GuardNodeSnapshot(text = "Deep clean"),
                    GuardNodeSnapshot(text = "Security scan")
                )
            )
        )
        for (singleLabel in listOf("فحص الحماية", "التنظيف العميق", "الألعاب", "المنظف", "clear all")) {
            assertFalse(
                "Single label '$singleLabel' must not trigger Recents context",
                RecentsLockGuardMatcher.isRecentsOrPopupContext(
                    packageName = "com.miui.home",
                    className = "android.widget.FrameLayout",
                    nodes = listOf(GuardNodeSnapshot(text = singleLabel))
                )
            )
        }
    }

    @Test
    fun recentsMenuSiblingIds_signalOpenMenuWithoutBlockingWithoutLockAction() {
        val siblingOnly = listOf(
            GuardNodeSnapshot(text = "حصن", centerX = 540),
            GuardNodeSnapshot(viewIdResourceName = "com.miui.home:id/menu_item_multi_window"),
            GuardNodeSnapshot(viewIdResourceName = "com.miui.home:id/menu_item_app_info")
        )
        assertTrue(RecentsLockGuardMatcher.hasUnlockOrMenuSignal(siblingOnly))
        assertTrue(RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(siblingOnly))
        assertFalse(
            RecentsLockGuardMatcher.evaluate(
                packageName = "com.miui.home",
                isDefaultLauncher = true,
                nodes = siblingOnly,
                screenWidthPx = 1080
            ).shouldBlock
        )

        val withLockButton = siblingOnly + GuardNodeSnapshot(
            text = "قفل",
            viewIdResourceName = "com.miui.home:id/menu_item_lock"
        )
        assertTrue(
            RecentsLockGuardMatcher.evaluate(
                packageName = "com.miui.home",
                isDefaultLauncher = true,
                nodes = withLockButton,
                screenWidthPx = 1080
            ).shouldBlock
        )

        assertFalse(
            RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(
                listOf(GuardNodeSnapshot(text = "حصن"), GuardNodeSnapshot(text = "تعزيز السرعة"))
            )
        )
        assertFalse(
            RecentsLockGuardMatcher.hasOpenRecentsMenuSignal(
                listOf(GuardNodeSnapshot(text = "حصن"), GuardNodeSnapshot(text = "إدارة"))
            )
        )
    }
}
