package com.drmohammed.antiporn.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.core.AccessibilityCapabilitiesManager
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.accessibility.filter.TransientWindowEventFilter
import com.drmohammed.antiporn.accessibility.guard.RecentsLockGuardModule
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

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

    @Test
    fun canInspectInteractiveWindows_respectsCapabilitiesManagerCacheForHisnService() {
        val filter = TransientWindowEventFilter(createDummyContext())
        val hisnService = allocateHisnService()
        val prevVisionAiProvider = AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting
        val prevPolicyProvider = AccessibilityCapabilitiesManager.policyProviderForTesting
        var currentInfo: AccessibilityServiceInfo? = allocateServiceInfo(flags = AccessibilityServiceInfo.DEFAULT)
        try {
            AccessibilityCapabilitiesManager.invalidateCache(hisnService)
            AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { false }
            AccessibilityCapabilitiesManager.policyProviderForTesting = { DevicePolicyBundle.defaultPolicy() }

            // Warm cache without FLAG_RETRIEVE_INTERACTIVE_WINDOWS -> must skip service.windows IPC.
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = hisnService,
                foregroundPackageProvider = { "org.telegram.messenger" },
                serviceInfoGetter = { currentInfo },
                serviceInfoSetter = { currentInfo = it }
            )
            assertFalse(
                "HisnAccessibilityService must not inspect windows when FLAG_RETRIEVE_INTERACTIVE_WINDOWS is off",
                filter.canInspectInteractiveWindows(hisnService)
            )

            // Warm cache WITH FLAG_RETRIEVE_INTERACTIVE_WINDOWS (e.g. Vision AI active on unknown/target).
            AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = { true }
            AccessibilityCapabilitiesManager.syncServiceInfo(
                service = hisnService,
                foregroundPackageProvider = { null },
                serviceInfoGetter = { currentInfo },
                serviceInfoSetter = { currentInfo = it }
            )
            assertTrue(
                "HisnAccessibilityService must inspect windows when FLAG_RETRIEVE_INTERACTIVE_WINDOWS is on",
                filter.canInspectInteractiveWindows(hisnService)
            )
        } finally {
            AccessibilityCapabilitiesManager.invalidateCache(hisnService)
            AccessibilityCapabilitiesManager.visionAiActiveProviderForTesting = prevVisionAiProvider
            AccessibilityCapabilitiesManager.policyProviderForTesting = prevPolicyProvider
        }
    }

    @Test
    fun isNonApplicationOrSelfOverlayEvent_skipsWindowsIpcWhenInteractiveWindowsDisabled_andInspectsWhenEnabled() {
        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))
        val dummyEvent = allocateDummyEvent()
        val guard = RecentsLockGuardModule.getInstance()
        val basePolicy = DevicePolicyBundle.defaultPolicy()
        val prevGuardEnabled = guard.isGuardActive()

        var windowsCalls = 0
        val service = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getWindows(): List<AccessibilityWindowInfo> {
                windowsCalls++
                return emptyList()
            }
        }

        try {
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = false))
            filter.canInspectInteractiveWindowsOverride = { false }

            // 1. Interactive windows disabled -> 0 service.windows IPC for Telegram & Google Search FrameLayouts
            assertFalse(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = "org.telegram.messenger",
                    className = "android.widget.FrameLayout"
                )
            )
            assertFalse(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = "com.google.android.googlequicksearchbox",
                    className = "android.widget.FrameLayout"
                )
            )
            assertEquals("Expected zero service.windows IPC when interactive windows flag is off", 0, windowsCalls)

            // Transient / self blur / SystemUI filtering still works with 0 IPC
            assertTrue(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = "com.android.systemui",
                    className = "com.android.systemui.statusbar.NotificationShade"
                )
            )
            assertTrue(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = ownPkg,
                    className = "com.drmohammed.antiporn.ai.overlay.BlurOverlayView"
                )
            )
            assertTrue(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = "org.telegram.messenger",
                    className = "android.widget.PopupWindow"
                )
            )
            assertEquals(0, windowsCalls)

            // Null service cleanly short-circuits with false for normal apps
            assertFalse(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = null,
                    event = dummyEvent,
                    packageName = "org.telegram.messenger",
                    className = "android.widget.FrameLayout"
                )
            )

            // 2. Interactive windows enabled -> inspects suspicious/non-Activity/own/RecentsGuard windows,
            // while still skipping normal third-party *Activity windows when RecentsLockGuard is off.
            filter.canInspectInteractiveWindowsOverride = { true }

            assertFalse(
                filter.isNonApplicationOrSelfOverlayEvent(
                    service = service,
                    event = dummyEvent,
                    packageName = "org.telegram.messenger",
                    className = "org.telegram.ui.LaunchActivity"
                )
            )
            assertEquals("Normal third-party Activity should still skip service.windows IPC", 0, windowsCalls)

            filter.isNonApplicationOrSelfOverlayEvent(
                service = service,
                event = dummyEvent,
                packageName = "org.telegram.messenger",
                className = "com.example.FloatingOverlayView"
            )
            assertEquals("Suspicious overlay must inspect service.windows when interactive windows enabled", 1, windowsCalls)

            windowsCalls = 0
            filter.isNonApplicationOrSelfOverlayEvent(
                service = service,
                event = dummyEvent,
                packageName = ownPkg,
                className = "android.app.Dialog"
            )
            assertEquals("Own package non-Activity must inspect service.windows when interactive windows enabled", 1, windowsCalls)

            windowsCalls = 0
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = true))
            filter.isNonApplicationOrSelfOverlayEvent(
                service = service,
                event = dummyEvent,
                packageName = "org.telegram.messenger",
                className = "org.telegram.ui.LaunchActivity"
            )
            assertEquals("RecentsLockGuard active must inspect service.windows when interactive windows enabled", 1, windowsCalls)
        } finally {
            filter.canInspectInteractiveWindowsOverride = null
            guard.onPolicyUpdated(basePolicy.copy(isRecentsLockGuardEnabled = prevGuardEnabled))
        }
    }

    @Test
    fun selectWindowSnapshots_handlesNonOwnFastPathAndOwnPackageFullSnapshot() {
        data class FakeWin(val id: Int, val type: Int?, val isFocused: Boolean, val title: String?, val rootPkg: String)

        val ownPkg = "com.drmohammed.antiporn"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))
        val windows = listOf(
            null,
            FakeWin(id = 1, type = 1, isFocused = true, title = "Home", rootPkg = "com.launcher"),
            FakeWin(id = 7, type = 2, isFocused = true, title = "Popup", rootPkg = ownPkg),
            FakeWin(id = 9, type = null, isFocused = false, title = "Broken", rootPkg = ownPkg)
        )
        var rootProviderCalls = 0
        val titleLookups = mutableListOf<Int>()

        // 1. Non-own package with unknown windowId (<0) -> emptyList without inspecting windows
        val unknownWin = filter.selectWindowSnapshots(
            rawWindows = windows,
            ownPkg = ownPkg,
            packageName = "org.telegram.messenger",
            windowId = -1,
            idOf = { it.id },
            typeOf = { it.type },
            isFocusedOf = { it.isFocused },
            titleOf = { titleLookups.add(it.id); it.title },
            rootPackageProviderOf = { win -> { rootProviderCalls++; win.rootPkg } }
        )
        assertTrue(unknownWin.isEmpty())
        assertTrue(titleLookups.isEmpty())

        // 2. Non-own package matching windowId=7 -> single snapshot, isFocused=false, no rootPackageProvider lookup
        val matched = filter.selectWindowSnapshots(
            rawWindows = windows,
            ownPkg = ownPkg,
            packageName = "org.telegram.messenger",
            windowId = 7,
            idOf = { it.id },
            typeOf = { it.type },
            isFocusedOf = { it.isFocused },
            titleOf = { titleLookups.add(it.id); it.title },
            rootPackageProviderOf = { win -> { rootProviderCalls++; win.rootPkg } }
        )
        assertEquals(1, matched.size)
        assertEquals(7, matched[0].id)
        assertEquals(2, matched[0].type)
        assertFalse(matched[0].isFocused)
        assertEquals("Popup", matched[0].title)
        assertEquals(listOf(7), titleLookups)
        assertEquals(0, rootProviderCalls)

        // 3. Non-own package with missing windowId -> emptyList
        assertTrue(
            filter.selectWindowSnapshots(
                rawWindows = windows,
                ownPkg = ownPkg,
                packageName = "org.telegram.messenger",
                windowId = 404,
                idOf = { it.id },
                typeOf = { it.type },
                isFocusedOf = { it.isFocused },
                titleOf = { it.title },
                rootPackageProviderOf = { win -> { rootProviderCalls++; win.rootPkg } }
            ).isEmpty()
        )

        // 4. Own package -> skips null/null-type, preserves isFocused, reads title only for matching windowId
        titleLookups.clear()
        val ownSnapshots = filter.selectWindowSnapshots(
            rawWindows = windows,
            ownPkg = ownPkg,
            packageName = ownPkg,
            windowId = 7,
            idOf = { it.id },
            typeOf = { it.type },
            isFocusedOf = { it.isFocused },
            titleOf = { titleLookups.add(it.id); it.title },
            rootPackageProviderOf = { win -> { rootProviderCalls++; win.rootPkg } }
        )
        assertEquals(2, ownSnapshots.size)
        assertEquals(listOf(7), titleLookups)
        assertEquals(null, ownSnapshots[0].title)
        assertTrue(ownSnapshots[0].isFocused)
        assertEquals("Popup", ownSnapshots[1].title)
        assertEquals(ownPkg, ownSnapshots[1].resolveRootPackageName())
        assertEquals(1, rootProviderCalls)
    }

    private fun allocateHisnService(): HisnAccessibilityService {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(HisnAccessibilityService::class.java) as HisnAccessibilityService
    }

    private fun allocateDummyEvent(): AccessibilityEvent {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(AccessibilityEvent::class.java) as AccessibilityEvent
    }

    private fun allocateServiceInfo(flags: Int): AccessibilityServiceInfo {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        val info = unsafe.allocateInstance(AccessibilityServiceInfo::class.java) as AccessibilityServiceInfo
        info.flags = flags
        return info
    }

    @Test
    fun isNonApplicationOrSelfOverlayEvent_ignoresOemTransientOverlaysWithZeroWindowsCalls() {
        val filter = TransientWindowEventFilter(createDummyContext())
        val dummyEvent = allocateDummyEvent()
        var windowsCalls = 0
        val service = object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getWindows(): List<AccessibilityWindowInfo> {
                windowsCalls++
                return emptyList()
            }
        }
        filter.canInspectInteractiveWindowsOverride = { true }
        val oemOverlays = listOf(
            "com.transsion.smartpanel",
            "com.transsion.dynamicbar",
            "com.transsion.aod",
            "com.samsung.android.game.gametools",
            "com.samsung.android.app.cocktailbarservice",
            "miui.systemui.plugin",
            "com.miui.freeform",
            "com.oplus.smartsidebar",
            "com.coloros.smartsidebar",
            "com.heytap.speechassist"
        )
        try {
            com.drmohammed.antiporn.accessibility.filter.OemTransientOverlayPackages.clearForTesting()
            com.drmohammed.antiporn.accessibility.filter.OemTransientOverlayPackages.isMainThread = { false }
            com.drmohammed.antiporn.accessibility.filter.OemTransientOverlayPackages.applicationFlagsProvider = { _, _ ->
                android.content.pm.ApplicationInfo.FLAG_SYSTEM
            }
            oemOverlays.forEach { pkg ->
                assertTrue("Expected OEM overlay ignored: $pkg", filter.isTransientOrIgnored(pkg, "android.widget.FrameLayout"))
                assertTrue(
                    "Expected OEM overlay dropped with 0 windows IPC: $pkg",
                    filter.isNonApplicationOrSelfOverlayEvent(service, dummyEvent, pkg, "android.widget.FrameLayout")
                )
            }
            assertEquals(0, windowsCalls)
        } finally {
            com.drmohammed.antiporn.accessibility.filter.OemTransientOverlayPackages.clearForTesting()
            filter.canInspectInteractiveWindowsOverride = null
        }
    }

    @Test
    fun isTransientOrIgnored_filtersExplicitImeWindowClassesWithoutFilteringSettingsActivities() {
        val filter = TransientWindowEventFilter(createDummyContext())
        assertTrue(filter.isTransientOrIgnored("com.google.android.inputmethod.latin", "android.inputmethodservice.SoftInputWindow"))
        assertTrue(filter.isTransientOrIgnored("com.samsung.android.honeyboard", "com.samsung.android.honeyboard.service.InputMethodService"))
        assertFalse(filter.isTransientOrIgnored("com.android.settings", "com.android.settings.Settings\$InputMethodAndLanguageSettingsActivity"))
    }

    @Test
    fun shouldSkipWindowsInspection_skipsCachedDefaultLauncherOnlyWhenGuardInactive() {
        val ownPkg = "com.drmohammed.antiporn"
        val launcherPkg = "com.test.defaultlauncher"
        val filter = TransientWindowEventFilter(createDummyContext(ownPkg))
        try {
            LauncherPackageCache.clearForTesting()
            seedCachedDefaultLauncher(launcherPkg)
            assertTrue(
                filter.shouldSkipWindowsInspection(
                    packageName = launcherPkg,
                    ownPackage = ownPkg,
                    className = "android.widget.FrameLayout",
                    isRecentsGuardActive = false
                )
            )
            assertFalse(
                filter.shouldSkipWindowsInspection(
                    packageName = launcherPkg,
                    ownPackage = ownPkg,
                    className = "android.widget.FrameLayout",
                    isRecentsGuardActive = true
                )
            )
            assertFalse(
                filter.shouldSkipWindowsInspection(
                    packageName = launcherPkg,
                    ownPackage = ownPkg,
                    className = "com.example.FloatingOverlayView",
                    isRecentsGuardActive = false
                )
            )
        } finally {
            LauncherPackageCache.clearForTesting()
        }
    }

    private fun seedCachedDefaultLauncher(packageName: String) {
        val cacheClass = LauncherPackageCache::class.java
        val entryClass = cacheClass.declaredClasses.first { it.simpleName == "CacheEntry" }
        val ctor = entryClass.getDeclaredConstructor(String::class.java, Long::class.javaPrimitiveType)
        ctor.isAccessible = true
        val entry = ctor.newInstance(packageName, System.nanoTime() / 1_000_000L)
        val field = cacheClass.getDeclaredField("cacheEntry")
        field.isAccessible = true
        field.set(LauncherPackageCache, entry)
    }
}
