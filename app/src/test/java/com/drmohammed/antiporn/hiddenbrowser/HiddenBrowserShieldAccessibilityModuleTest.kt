package com.drmohammed.antiporn.hiddenbrowser

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserKind
import com.drmohammed.antiporn.hiddenbrowser.engine.HiddenBrowserShieldAccessibilityModule
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class HiddenBrowserShieldAccessibilityModuleTest {

    private var fakeClockMs = 10_000L
    private var fakeEventPkg: String? = "com.whatsapp"
    private var fakeEventWindowId: Int = 42
    private var fakeEventType: Int = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    private var fakeWebViewVisible: Boolean = false
    private val triggered = mutableListOf<Pair<String, HiddenBrowserKind>>()

    private fun dummyService(): AccessibilityService {
        return object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
            override fun getApplicationContext(): Context = object : ContextWrapper(null) {
                override fun getPackageName(): String = "com.drmohammed.antiporn"
            }
        }
    }

    private fun allocateDummyEvent(): AccessibilityEvent {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as Unsafe
        return unsafe.allocateInstance(AccessibilityEvent::class.java) as AccessibilityEvent
    }

    private fun createModule(
        rules: Map<String, HiddenBrowserBlockMode>
    ): HiddenBrowserShieldAccessibilityModule {
        return HiddenBrowserShieldAccessibilityModule(
            activeServiceProvider = { null },
            clockMs = { fakeClockMs },
            eventPackageNameProvider = { fakeEventPkg },
            eventWindowIdProvider = { fakeEventWindowId },
            eventTypeProvider = { fakeEventType },
            browserPackageChecker = { _, pkg -> pkg == "com.android.chrome" },
            customTabClassChecker = { cls -> cls?.contains("CustomTabActivity") == true },
            adActivityChecker = { cls -> cls?.contains("AdActivity") == true },
            inAppBrowserActivityChecker = { cls -> cls?.contains("BrowserLiteActivity") == true },
            webViewPresenceChecker = { _, _, _ -> fakeWebViewVisible },
            screenSizeProvider = { 1080 to 2400 },
            reactionExecutor = { _, host, kind, _, _, _ ->
                triggered.add(host to kind)
            },
            retryDispatcher = Dispatchers.Unconfined
        ).apply {
            onPolicyUpdated(
                DevicePolicyBundle.defaultPolicy().copy(
                    hiddenBrowserShieldConfig = HiddenBrowserShieldConfig(
                        isEnabled = true,
                        appRules = rules
                    )
                )
            )
        }
    }

    @Test
    fun requiredEventTypesAndFlags_onlyNonZeroForWebViewOrBothTargets() {
        val module = createModule(
            mapOf(
                "com.both.app" to HiddenBrowserBlockMode.BOTH,
                "com.webview.app" to HiddenBrowserBlockMode.WEBVIEW_ONLY,
                "com.ct.app" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
            )
        )

        assertEquals(0, module.requiredEventTypes(null))
        assertEquals(0, module.requiredEventTypes("com.unlisted.app"))
        assertEquals(0, module.requiredEventTypes("com.ct.app"))
        assertEquals(0, module.requiredFlags("com.unlisted.app"))
        assertEquals(0, module.requiredFlags("com.ct.app"))

        assertTrue(module.requiredEventTypes("com.webview.app") != 0)
        assertTrue(module.requiredFlags("com.webview.app") != 0)
        assertTrue(module.requiredEventTypes("com.both.app") != 0)
        assertTrue(module.requiredFlags("com.both.app") != 0)
    }

    @Test
    fun customTabHostAttribution_attributesToTargetedHostApp() {
        val service = dummyService()
        val event = allocateDummyEvent()
        val module = createModule(mapOf("com.whatsapp" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY))

        module.onForegroundChanged(service, "com.whatsapp", "com.whatsapp.HomeActivity", event, false)
        val result = module.onForegroundChanged(
            service,
            "com.android.chrome",
            "org.chromium.chrome.browser.customtabs.CustomTabActivity",
            event,
            false
        )

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, result)
        assertEquals(listOf("com.whatsapp" to HiddenBrowserKind.CUSTOM_TAB), triggered)
    }

    @Test
    fun launcherReset_preventsFalseCustomTabAttributionToPreviousApp() {
        val service = dummyService()
        val event = allocateDummyEvent()
        val module = createModule(mapOf("com.whatsapp" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY))

        module.onForegroundChanged(service, "com.whatsapp", "com.whatsapp.HomeActivity", event, false)
        module.onForegroundChanged(service, "com.android.launcher3", "com.android.launcher3.Launcher", event, false)
        val result = module.onForegroundChanged(
            service,
            "com.android.chrome",
            "org.chromium.chrome.browser.customtabs.CustomTabActivity",
            event,
            false
        )

        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun recentsWindowIdResume_stillAttributesToActiveCustomTabHost() {
        val service = dummyService()
        val event = allocateDummyEvent()
        val module = createModule(mapOf("com.whatsapp" to HiddenBrowserBlockMode.CUSTOM_TABS_ONLY))
        fakeEventWindowId = 42

        // Initial launch from WhatsApp -> CustomTabActivity (windowId=42)
        module.onForegroundChanged(service, "com.whatsapp", "com.whatsapp.HomeActivity", event, false)
        assertEquals(
            ModuleDispatchResult.ACTION_TAKEN,
            module.onForegroundChanged(
                service,
                "com.android.chrome",
                "org.chromium.chrome.browser.customtabs.CustomTabActivity",
                event,
                false
            )
        )

        // User briefly visits launcher/recents, then resumes same CustomTab windowId=42 after cooldown
        module.onForegroundChanged(service, "com.android.launcher3", "com.android.launcher3.Launcher", event, false)
        fakeClockMs += 2_000L
        val resumed = module.onForegroundChanged(
            service,
            "com.android.chrome",
            "org.chromium.chrome.browser.customtabs.CustomTabActivity",
            event,
            false
        )

        assertEquals(ModuleDispatchResult.ACTION_TAKEN, resumed)
        assertEquals(2, triggered.size)
        assertEquals("com.whatsapp" to HiddenBrowserKind.CUSTOM_TAB, triggered[1])
    }

    @Test
    fun onEvent_enforces350msContentThrottleAnd1500msPostTriggerCooldown() {
        val service = dummyService()
        val event = allocateDummyEvent()
        val module = createModule(mapOf("com.whatsapp" to HiddenBrowserBlockMode.WEBVIEW_ONLY))
        fakeEventPkg = "com.whatsapp"
        fakeEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        // t=10_000: WebView not visible yet, consumes content throttle slot
        fakeWebViewVisible = false
        assertEquals(ModuleDispatchResult.OBSERVED, module.onEvent(service, event, false))

        // t=10_200 (<350ms): throttled even if WebView becomes visible
        fakeClockMs = 10_200L
        fakeWebViewVisible = true
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertTrue(triggered.isEmpty())

        // t=10_350 (>=350ms): allowed and triggers reaction
        fakeClockMs = 10_350L
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(listOf("com.whatsapp" to HiddenBrowserKind.WEBVIEW), triggered)

        // t=11_000 (400ms later, past 350ms content throttle but within 1500ms post-trigger cooldown)
        fakeClockMs = 11_000L
        assertEquals(ModuleDispatchResult.IGNORED, module.onEvent(service, event, false))
        assertEquals(1, triggered.size)

        // t=11_850 (>=1500ms after trigger at 10_350): allowed again
        fakeClockMs = 11_850L
        assertEquals(ModuleDispatchResult.ACTION_TAKEN, module.onEvent(service, event, false))
        assertEquals(2, triggered.size)
    }
}
