package com.drmohammed.antiporn.telegramlink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramLinkAccessibilityModuleTest {

    private var fakeClockMs = 10_000L
    private var fakeUrlBarText: String? = null
    private val launchedUris = mutableListOf<String>()

    private fun dummyService(): AccessibilityService {
        return object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getApplicationContext(): Context = object : ContextWrapper(null) {
                override fun getPackageName(): String = "com.drmohammed.antiporn"
            }
        }
    }

    private fun createModule(
        browsers: Set<String> = setOf("com.android.chrome")
    ): TelegramLinkAccessibilityModule {
        return TelegramLinkAccessibilityModule(
            clockMs = { fakeClockMs },
            browserChecker = { _, pkg -> pkg in browsers },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            launcher = { _, tgUri, _ ->
                launchedUris.add(tgUri)
                true
            }
        )
    }

    @Test
    fun isRequiredAlwaysReturnsFalse() {
        val module = createModule()
        assertFalse(module.isRequired(DevicePolicyBundle(isTelegramWebBlocked = true), 36))
        assertFalse(module.isRequired(DevicePolicyBundle(isTelegramWebBlocked = false), 36))
    }

    @Test
    fun ignoresEventsWhenTelegramWebNotBlocked() {
        val module = createModule()
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = false))
        fakeUrlBarText = "https://t.me/hisn_org"

        val result = module.onForegroundChanged(
            service = dummyService(),
            packageName = "com.android.chrome",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun ignoresNonBrowserPackages() {
        val module = createModule()
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
        fakeUrlBarText = "https://t.me/hisn_org"

        val result = module.onForegroundChanged(
            service = dummyService(),
            packageName = "com.whatsapp",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun redirectsBlockedTmeUrlFromBrowserAddressBar() {
        val module = createModule()
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
        fakeUrlBarText = "t.me/hisn_org/12"

        val result = module.onForegroundChanged(
            service = dummyService(),
            packageName = "com.android.chrome",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals(listOf("tg://resolve?domain=hisn_org&post=12"), launchedUris)
    }

    @Test
    fun ignoresWebTelegramOrgInBrowserAddressBar() {
        val module = createModule()
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
        fakeUrlBarText = "https://web.telegram.org/k/"

        val result = module.onForegroundChanged(
            service = dummyService(),
            packageName = "com.android.chrome",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun enforcesCooldownToPreventBackButtonLoop() {
        val module = createModule()
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
        fakeUrlBarText = "https://t.me/hisn_org"
        val service = dummyService()

        val first = module.onForegroundChanged(service, "com.android.chrome", null, null, false)
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, first)

        // Advance past scan throttle (350ms) but stay within 3s per-URL cooldown
        fakeClockMs += 500L
        val second = module.onForegroundChanged(service, "com.android.chrome", null, null, false)
        assertEquals(ModuleDispatchResult.OBSERVED, second)
        assertEquals(1, launchedUris.size)

        // Advance past 3s per-URL cooldown
        fakeClockMs += 3_000L
        val third = module.onForegroundChanged(service, "com.android.chrome", null, null, false)
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, third)
        assertEquals(2, launchedUris.size)
    }

    @Test
    fun requestsFlagReportViewIdsWhenActive() {
        val module = createModule()
        assertEquals(0, module.requiredFlags("com.android.chrome"))
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
        val flags = module.requiredFlags("com.android.chrome")
        assertTrue((flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
    }

    @Test
    fun ignoresAlreadyBlockedByHigherPriorityAndExplicitlyAllowedHost() {
        val module = createModule()
        module.onPolicyUpdated(
            DevicePolicyBundle(
                isTelegramWebBlocked = true,
                customAllowedUrls = setOf("t.me")
            )
        )
        fakeUrlBarText = "https://t.me/hisn_org"
        val service = dummyService()

        assertEquals(
            ModuleDispatchResult.IGNORED,
            module.onForegroundChanged(service, "com.android.chrome", null, null, alreadyBlockedByHigherPriority = true)
        )
        assertEquals(
            ModuleDispatchResult.IGNORED,
            module.onForegroundChanged(service, "com.android.chrome", null, null, alreadyBlockedByHigherPriority = false)
        )
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun evaluateFromBackground_abortsImmediatelyWhenIsStillValidFalse() {
        var urlBarCalls = 0
        val module = TelegramLinkAccessibilityModule(
            clockMs = { fakeClockMs },
            browserChecker = { _, pkg -> pkg == "com.android.chrome" },
            urlBarExtractor = { _, _ ->
                urlBarCalls++
                "https://t.me/hisn_org"
            },
            launcher = { _, tgUri, _ ->
                launchedUris.add(tgUri)
                true
            }
        )
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))

        val result = module.evaluateFromBackground(
            service = dummyService(),
            packageName = "com.android.chrome",
            isStillValid = { false }
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertEquals(0, urlBarCalls)
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun evaluateFromBackground_abortsLaunchWhenInvalidatedDuringUrlExtraction() {
        var isValid = true
        var urlBarCalls = 0
        val module = TelegramLinkAccessibilityModule(
            clockMs = { fakeClockMs },
            browserChecker = { _, pkg -> pkg == "com.android.chrome" },
            urlBarExtractor = { _, _ ->
                urlBarCalls++
                isValid = false
                "https://t.me/hisn_org"
            },
            launcher = { _, tgUri, _ ->
                launchedUris.add(tgUri)
                true
            }
        )
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))

        val result = module.evaluateFromBackground(
            service = dummyService(),
            packageName = "com.android.chrome",
            isStillValid = { isValid }
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertEquals(1, urlBarCalls)
        assertEquals(0, launchedUris.size)
    }

    @Test
    fun capabilitiesScopedStrictlyToBrowsers() {
        val module = createModule(browsers = setOf("com.custom.browser"))
        module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))

        // Before onServiceConnected: known browsers allowed, non-browsers excluded
        assertTrue(module.requiredEventTypes("com.android.chrome") != 0)
        assertTrue(module.requiredFlags("com.android.chrome") != 0)
        assertTrue(module.isTargetedForBackgroundScan("com.android.chrome"))
        assertEquals(0, module.requiredEventTypes("com.whatsapp"))
        assertEquals(0, module.requiredFlags("com.whatsapp"))
        assertFalse(module.isTargetedForBackgroundScan("com.whatsapp"))
        assertEquals(0, module.requiredEventTypes("com.samsung.android.incallui"))
        assertEquals(0, module.requiredFlags("com.samsung.android.incallui"))

        // After onServiceConnected: uses browserChecker with stored app context
        module.onServiceConnected(dummyService())
        assertTrue(module.requiredEventTypes("com.custom.browser") != 0)
        assertTrue(module.requiredFlags("com.custom.browser") != 0)
        assertTrue(module.isTargetedForBackgroundScan("com.custom.browser"))
        assertEquals(0, module.requiredEventTypes("com.whatsapp"))
        assertEquals(0, module.requiredFlags("com.whatsapp"))
        assertFalse(module.isTargetedForBackgroundScan("com.whatsapp"))
    }

    @Test
    fun mayBeTargetedForBackgroundScan_usesZeroIpcCachesWithoutInvokingBrowserChecker() {
        var checkerCalls = 0
        val module = TelegramLinkAccessibilityModule(
            clockMs = { fakeClockMs },
            browserChecker = { _, _ ->
                checkerCalls++
                true
            },
            urlBarExtractor = { _, _ -> fakeUrlBarText },
            launcher = { _, _, _ -> true }
        )
        try {
            LauncherPackageCache.clearForTesting()
            InstalledBrowsersCache.setInstalledBrowsersForTesting(setOf("com.cached.browser"))

            // Inactive redirect -> always false
            module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = false))
            assertFalse(module.mayBeTargetedForBackgroundScan("com.cached.browser"))
            assertEquals(0, checkerCalls)

            module.onPolicyUpdated(DevicePolicyBundle(isTelegramWebBlocked = true))
            // Banking and cached default launcher excluded
            assertFalse(module.mayBeTargetedForBackgroundScan("com.egyptianbanks.instapay"))
            seedCachedDefaultLauncher("com.test.launcher")
            assertFalse(module.mayBeTargetedForBackgroundScan("com.test.launcher"))

            // Warm browser cache decides true/false with 0 browserChecker calls
            assertTrue(module.mayBeTargetedForBackgroundScan("com.cached.browser"))
            assertFalse(module.mayBeTargetedForBackgroundScan("com.whatsapp"))

            // Cold browser cache returns true conservatively so background worker verifies & warms cache
            InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
            assertTrue(module.mayBeTargetedForBackgroundScan("com.unknown.app"))
            assertEquals(0, checkerCalls)
        } finally {
            LauncherPackageCache.clearForTesting()
            InstalledBrowsersCache.setInstalledBrowsersForTesting(null)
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
