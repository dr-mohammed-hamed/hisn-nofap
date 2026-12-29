package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.accessibility.core.ModuleDispatchResult
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecentsLockGuardModuleTest {

    private lateinit var module: RecentsLockGuardModule

    @Before
    fun setUp() {
        module = RecentsLockGuardModule.getInstance()
        module.resetForTesting()
    }

    @After
    fun tearDown() {
        module.resetForTesting()
    }

    @Test
    fun isRequired_matchesPolicyFlag() {
        val disabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false)
        val enabled = DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true)

        assertFalse(module.isRequired(disabled, sdkInt = 34))
        assertTrue(module.isRequired(enabled, sdkInt = 34))
    }

    @Test
    fun requiredEventTypes_returnsZeroWhenDisabledOrInNormalApp() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertEquals(0, module.requiredEventTypes("com.miui.securitycenter"))
        assertEquals(0, module.requiredEventTypes(null))

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        assertEquals(0, module.requiredEventTypes("com.android.chrome"))
        assertEquals(0, module.requiredEventTypes("com.whatsapp"))
        assertEquals(0, module.requiredEventTypes("com.egyptianbanks.instapay"))
    }

    @Test
    fun requiredEventTypes_requestsContentChangedOnlyForLauncherPackages() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val baseMask = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        val launcherMask = baseMask or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        val miuiEvents = module.requiredEventTypes("com.miui.securitycenter")
        assertEquals(baseMask, miuiEvents)
        assertEquals(0, miuiEvents and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val samsungLoolEvents = module.requiredEventTypes("com.samsung.android.lool")
        assertEquals(baseMask, samsungLoolEvents)
        assertEquals(0, samsungLoolEvents and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)

        module.setCachedLauncherForTesting("com.miui.home")
        assertEquals(launcherMask, module.requiredEventTypes("com.miui.home"))
    }

    @Test
    fun requiredEventTypes_includesRealmeLauncherAndPhoneManager() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val baseMask = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        val launcherMask = baseMask or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        assertEquals(launcherMask, module.requiredEventTypes("com.android.launcher"))
        assertEquals(launcherMask, module.requiredEventTypes("com.oplus.launcher"))
        assertEquals(baseMask, module.requiredEventTypes("com.coloros.phonemanager"))
        assertEquals(baseMask, module.requiredEventTypes("com.oplus.phonemanager"))
        assertEquals(baseMask, module.requiredEventTypes("com.android.settings"))
    }

    @Test
    fun requiredFlags_requestsReportViewIdsAndInteractiveWindowsOnlyWhenMonitoredPackageIsActive() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertEquals(0, module.requiredFlags("com.miui.securitycenter"))

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val expectedFlags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        val miuiFlags = module.requiredFlags("com.miui.securitycenter")
        assertEquals(expectedFlags, miuiFlags)
        assertEquals(expectedFlags, module.requiredFlags("com.android.launcher"))
        assertEquals(expectedFlags, module.requiredFlags("com.coloros.phonemanager"))
        assertEquals(expectedFlags, module.requiredFlags("com.android.systemui"))
        assertEquals(0, module.requiredFlags("com.android.chrome"))
        assertEquals(0, module.requiredFlags("com.egyptianbanks.instapay"))
        assertEquals(0, module.requiredFlags(null))
    }

    @Test
    fun isGuardActive_reflectsPolicyUpdates() {
        assertFalse(module.isGuardActive())
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        assertTrue(module.isGuardActive())
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertFalse(module.isGuardActive())
    }

    @Test
    fun onServiceDisconnected_clearsCachedLauncherPackage() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.custom.launcher")
        val launcherMask = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        assertEquals(launcherMask, module.requiredEventTypes("com.custom.launcher"))

        module.onServiceDisconnected()
        assertEquals(0, module.requiredEventTypes("com.custom.launcher"))
    }

    @Test
    fun hasRecentHisnAnchor_respectsTtlWindow() {
        assertFalse(module.hasRecentHisnAnchor())

        val nowMs = System.nanoTime() / 1_000_000L
        module.setLastHisnAnchorElapsedForTesting(nowMs)
        assertTrue(module.hasRecentHisnAnchor())

        module.setLastHisnAnchorElapsedForTesting(nowMs - 11 * 60_000L)
        assertFalse(module.hasRecentHisnAnchor())
    }

    @Test
    fun scanGeneration_cancelsPendingScanWhenBankingAppEntersForegroundOrServiceDisconnects() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }

        val fakeService = object : AccessibilityService() {
            override fun getApplicationContext(): android.content.Context = this
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }

        val dispatchResult = module.onForegroundChanged(
            service = fakeService,
            packageName = "com.miui.securitycenter",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.OBSERVED, dispatchResult)
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
        val genBeforeBanking = module.currentScanGenerationForTesting()

        val bankingResult = module.onForegroundChanged(
            service = fakeService,
            packageName = "com.egyptianbanks.instapay",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.IGNORED, bankingResult)
        assertFalse(module.hasPendingScanForTesting())
        assertTrue(module.currentScanGenerationForTesting() > genBeforeBanking)

        // Running the stale runnable from before banking app entered must safely no-op
        capturedRunnables.first().run()

        // Schedule another scan and verify onServiceDisconnected increments scanGeneration and clears pending scan
        module.onForegroundChanged(
            service = fakeService,
            packageName = "com.miui.securitycenter",
            className = null,
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertTrue(module.hasPendingScanForTesting())
        val genBeforeDisconnect = module.currentScanGenerationForTesting()

        module.onServiceDisconnected()
        assertFalse(module.hasPendingScanForTesting())
        assertTrue(module.currentScanGenerationForTesting() > genBeforeDisconnect)
    }

    @Test
    fun onForegroundChanged_ignoresOwnPackageAndKeyguardLockedState() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }

        val fakeOwnService = object : AccessibilityService() {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }

        val ownPackageResult = module.onForegroundChanged(
            service = fakeOwnService,
            packageName = "com.drmohammed.antiporn",
            className = "com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity",
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.IGNORED, ownPackageResult)
        assertFalse(module.hasPendingScanForTesting())
        assertTrue(capturedRunnables.isEmpty())

        module.keyguardLockedOverrideForTesting = true
        val keyguardResult = module.onForegroundChanged(
            service = fakeOwnService,
            packageName = "com.android.systemui",
            className = "com.android.systemui.keyguard.KeyguardViewMediator",
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.IGNORED, keyguardResult)
        assertFalse(module.hasPendingScanForTesting())
        assertTrue(capturedRunnables.isEmpty())
    }

    @Test
    fun onForegroundChanged_clearsHisnAnchorWhenReturningToOwnPackage() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val nowMs = System.nanoTime() / 1_000_000L
        module.setLastHisnAnchorElapsedForTesting(nowMs)
        assertTrue(module.hasRecentHisnAnchor())

        val fakeOwnService = object : AccessibilityService() {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }

        val result = module.onForegroundChanged(
            service = fakeOwnService,
            packageName = "com.drmohammed.antiporn",
            className = "com.drmohammed.antiporn.ui.MainActivity",
            event = null,
            alreadyBlockedByHigherPriority = false
        )
        assertEquals(ModuleDispatchResult.IGNORED, result)
        assertFalse(module.hasRecentHisnAnchor())
    }

    @Test
    fun scrollDuringClickCarryover_schedulesDeferredSettleScanInsteadOfDropping() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }

        val fakeService = object : AccessibilityService() {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }

        val clickResult = module.dispatchEventForTesting(
            service = fakeService,
            packageName = "com.android.systemui",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, clickResult)
        assertEquals(1, capturedRunnables.size)
        val genAfterClick = module.currentScanGenerationForTesting()

        val scrollResult = module.dispatchEventForTesting(
            service = fakeService,
            packageName = "com.android.systemui",
            eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, scrollResult)
        assertEquals(2, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
        assertTrue(module.currentScanGenerationForTesting() > genAfterClick)
    }

    @Test
    fun launcherContentChange_doesNotPreemptPendingClickScanAndFiltersInvalidEvents() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.miui.home")
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }

        val fakeService = object : AccessibilityService() {
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.drmohammed.antiporn"
            override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
            override fun onInterrupt() {}
        }

        assertTrue(module.isLauncherContentChangeTarget(fakeService, "com.miui.home"))
        assertFalse(module.isLauncherContentChangeTarget(fakeService, "com.miui.securitycenter"))
        assertFalse(module.isLauncherContentChangeTarget(fakeService, "com.egyptianbanks.instapay"))

        val clickResult = module.dispatchEventForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, clickResult)
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
        val genAfterClick = module.currentScanGenerationForTesting()

        // Invoke content change directly while click scan is pending — must NOT preempt it
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        )
        assertEquals(1, capturedRunnables.size)
        assertEquals(genAfterClick, module.currentScanGenerationForTesting())

        // Clearing pending scan, non-subtree content change must be ignored
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.miui.home")
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        )
        assertEquals(1, capturedRunnables.size)

        // Subtree content change when idle schedules once, and rapid duplicate is debounced
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        )
        assertEquals(2, capturedRunnables.size)
        val genAfterContent = module.currentScanGenerationForTesting()

        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        )
        assertEquals(2, capturedRunnables.size)
        assertEquals(genAfterContent, module.currentScanGenerationForTesting())
    }

    @Test
    fun onPolicyUpdated_falseClearsAnchorAndLauncherCache() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.custom.launcher")
        module.setLastHisnAnchorElapsedForTesting(System.nanoTime() / 1_000_000L)
        assertTrue(module.hasRecentHisnAnchor())
        assertTrue(module.requiredEventTypes("com.custom.launcher") != 0)

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertFalse(module.hasRecentHisnAnchor())
        assertEquals(0, module.requiredEventTypes("com.custom.launcher"))
    }
}
