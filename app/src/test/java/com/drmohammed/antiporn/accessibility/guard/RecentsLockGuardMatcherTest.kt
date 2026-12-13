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
}
