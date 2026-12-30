package com.drmohammed.antiporn.accessibility

import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransientWindowEventFilterTest {

    private fun createDummyContext(pkg: String = "com.drmohammed.antiporn"): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getPackageName(): String = pkg
        }

    @Test
    fun testTransientAndSystemFilterRules() {
        val filter = TransientWindowEventFilter(createDummyContext())

        // Blank package
        assertTrue("Blank package should be ignored", filter.isTransientOrIgnored("", null))
        assertTrue("Whitespace package should be ignored", filter.isTransientOrIgnored("   ", null))

        // System UI & Android framework
        assertTrue("com.android.systemui should be ignored", filter.isTransientOrIgnored("com.android.systemui", "com.android.systemui.statusbar.phone.NotificationShadeWindowView"))
        assertTrue("android framework overlay should be ignored", filter.isTransientOrIgnored("android", "com.android.internal.app.ResolverActivity"))

        // Popups and toasts
        assertTrue("PopupWindow should be ignored", filter.isTransientOrIgnored("com.example.app", "android.widget.PopupWindow"))
        assertTrue("Toast should be ignored", filter.isTransientOrIgnored("com.example.app", "android.widget.Toast"))

        // Standard user applications (should NOT be ignored)
        assertFalse("YouTube main activity should NOT be ignored", filter.isTransientOrIgnored("com.google.android.youtube", "com.google.android.youtube.HomeActivity"))
        assertFalse("Chrome browser should NOT be ignored", filter.isTransientOrIgnored("com.android.chrome", "org.chromium.chrome.browser.ChromeTabbedActivity"))
        assertFalse("Launcher activity should NOT be ignored", filter.isTransientOrIgnored("com.google.android.apps.nexuslauncher", "com.google.android.apps.nexuslauncher.NexusLauncherActivity"))
    }

    @Test
    fun isNonApplicationOrSelfOverlayEvent_filtersSelfBlurOverlayAndNonAppWindows_whileAllowingOwnActivities() {
        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))

        // 1. Self BlurOverlayView class or title must always be ignored
        assertTrue(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { emptyList() },
                windowId = 10,
                eventText = null,
                packageName = ownPkg,
                className = "com.drmohammed.antiporn.ai.overlay.BlurOverlayView"
            )
        )
        assertTrue(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { emptyList() },
                windowId = 10,
                eventText = listOf("AntiPornScreenBlurOverlay"),
                packageName = ownPkg,
                className = "android.widget.FrameLayout"
            )
        )

        // 2. Matching window with non-TYPE_APPLICATION (overlay, IME, system) must be ignored
        val overlayWindow = TransientWindowEventFilter.WindowSnapshot(
            id = 42,
            type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            isFocused = false,
            title = "AntiPornScreenBlurOverlay",
            rootPackageName = ownPkg
        )
        assertTrue(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { listOf(overlayWindow) },
                windowId = 42,
                eventText = null,
                packageName = ownPkg,
                className = "android.widget.FrameLayout"
            )
        )

        // 3. Red-Team Guard: Genuine own Activities with TYPE_APPLICATION MUST NOT be ignored
        val ownAppWindow = TransientWindowEventFilter.WindowSnapshot(
            id = 77,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isFocused = true,
            title = "Hisn",
            rootPackageName = ownPkg
        )
        assertFalse(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { listOf(ownAppWindow) },
                windowId = 77,
                eventText = null,
                packageName = ownPkg,
                className = "com.drmohammed.antiporn.MainActivity"
            )
        )

        // 4. Missing windowId with non-Activity class while YouTube TYPE_APPLICATION is focused -> ignored
        val youtubeFocusedWindow = TransientWindowEventFilter.WindowSnapshot(
            id = 99,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isFocused = true,
            title = "YouTube",
            rootPackageName = "com.google.android.youtube"
        )
        assertTrue(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { listOf(youtubeFocusedWindow) },
                windowId = 555,
                eventText = null,
                packageName = ownPkg,
                className = "android.app.Dialog"
            )
        )

        // 5. Missing windowId with genuine MainActivity transition -> NOT ignored
        assertFalse(
            filter.isNonApplicationOrSelfOverlayEventInternal(
                windowsProvider = { listOf(youtubeFocusedWindow) },
                windowId = 555,
                eventText = null,
                packageName = ownPkg,
                className = "com.drmohammed.antiporn.MainActivity"
            )
        )
    }

    @Test
    fun matchingApplicationWindow_doesNotInvokeLazyRootPackageProvider() {
        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))
        var providerCalls = 0
        val matchingWindow = TransientWindowEventFilter.WindowSnapshot(
            id = 77,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isFocused = true,
            title = "YouTube",
            rootPackageProvider = {
                providerCalls++
                "com.google.android.youtube"
            }
        )

        val ignored = filter.isNonApplicationOrSelfOverlayEventInternal(
            windowsProvider = { listOf(matchingWindow) },
            windowId = 77,
            eventText = null,
            packageName = "com.google.android.youtube",
            className = "com.google.android.youtube.HomeActivity"
        )

        assertFalse(ignored)
        assertEquals(0, providerCalls)
    }

    @Test
    fun selfNonActivityFallback_invokesLazyRootPackageProvider() {
        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))
        var providerCalls = 0
        val youtubeFocusedWindow = TransientWindowEventFilter.WindowSnapshot(
            id = 99,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isFocused = true,
            title = "YouTube",
            rootPackageProvider = {
                providerCalls++
                "com.google.android.youtube"
            }
        )

        val ignored = filter.isNonApplicationOrSelfOverlayEventInternal(
            windowsProvider = { listOf(youtubeFocusedWindow) },
            windowId = 555,
            eventText = null,
            packageName = ownPkg,
            className = "android.app.Dialog"
        )

        assertTrue(ignored)
        assertEquals(1, providerCalls)
        // Verify memoization on subsequent calls
        assertEquals("com.google.android.youtube", youtubeFocusedWindow.resolveRootPackageName())
        assertEquals(1, providerCalls)
    }

    @Test
    fun shouldSkipWindowsInspection_skipsOnlySafeThirdPartyWindowsWhenGuardInactive() {
        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))

        assertTrue(
            filter.shouldSkipWindowsInspection(
                packageName = "com.google.android.youtube",
                ownPackage = ownPkg,
                className = "com.google.android.youtube.HomeActivity",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.google.android.youtube",
                ownPackage = ownPkg,
                className = "com.google.android.youtube.HomeActivity",
                isRecentsGuardActive = true
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = ownPkg,
                ownPackage = ownPkg,
                className = "com.drmohammed.antiporn.MainActivity",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.android.systemui",
                ownPackage = ownPkg,
                className = "com.android.systemui.statusbar.NotificationShade",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "com.example.app.FloatingOverlayView",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "android.app.Dialog",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "android.widget.FrameLayout",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "androidx.compose.ui.platform.ComposeView",
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = null,
                isRecentsGuardActive = false
            )
        )
        assertFalse(
            filter.shouldSkipWindowsInspection(
                packageName = "com.example.app",
                ownPackage = ownPkg,
                className = "com.example.app.ChatHead",
                isRecentsGuardActive = false
            )
        )
    }
}
