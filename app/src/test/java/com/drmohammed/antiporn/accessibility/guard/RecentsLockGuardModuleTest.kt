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

    private class FakeGuardService(
        private val pkg: String = "com.drmohammed.antiporn"
    ) : AccessibilityService() {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = pkg
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
    }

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
        assertEquals(expectedFlags, module.requiredFlags("com.miui.securitycenter"))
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

        val nowMs = RecentsLockGuardScanScheduler.defaultMonotonicNowMs()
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
        val fakeService = FakeGuardService()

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

        capturedRunnables.first().run()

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
        val fakeOwnService = FakeGuardService()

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
        val nowMs = RecentsLockGuardScanScheduler.defaultMonotonicNowMs()
        module.setLastHisnAnchorElapsedForTesting(nowMs)
        assertTrue(module.hasRecentHisnAnchor())

        val result = module.onForegroundChanged(
            service = FakeGuardService(),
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
        val fakeService = FakeGuardService()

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
        // MEDIUM scroll must NOT preempt pending HIGH click scan (preserves clickedNodeSnapshot & follow-ups)
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
        assertEquals(genAfterClick, module.currentScanGenerationForTesting())

        // Once the HIGH click scan finishes, a subsequent scroll schedules a settle scan cleanly
        capturedRunnables.removeAt(0).run()
        val settleScrollResult = module.dispatchEventForTesting(
            service = fakeService,
            packageName = "com.android.systemui",
            eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, settleScrollResult)
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
        assertTrue(module.currentScanGenerationForTesting() > genAfterClick)
    }

    @Test
    fun securityCenterScroll_schedulesSettleScan() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }

        val scrollResult = module.dispatchEventForTesting(
            service = FakeGuardService(),
            packageName = "com.miui.securitycenter",
            eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, scrollResult)
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())
    }

    @Test
    fun launcherContentChange_expandsAllowedChangeTypesAndDoesNotPreemptPendingClickScan() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.miui.home")
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }
        val fakeService = FakeGuardService()

        assertTrue(module.isLauncherContentChangeTarget(fakeService, "com.miui.home"))
        assertFalse(module.isLauncherContentChangeTarget(fakeService, "com.miui.securitycenter"))
        assertFalse(module.isLauncherContentChangeTarget(fakeService, "com.egyptianbanks.instapay"))

        // Allowed contentChangeTypes mask covers UNDEFINED(0), SUBTREE(1), TEXT(2), CONTENT_DESC(4), PANE_APPEARED(16), PANE_DISAPPEARED(32), STATE_DESC(64)
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(0))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED))
        assertTrue(module.isAllowedLauncherContentChangeTypeForTesting(AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION))
        assertFalse(module.isAllowedLauncherContentChangeTypeForTesting(1 shl 10))

        val clickResult = module.dispatchEventForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED
        )
        assertEquals(ModuleDispatchResult.OBSERVED, clickResult)
        assertEquals(1, capturedRunnables.size)
        val genAfterClick = module.currentScanGenerationForTesting()

        // Content change while click scan is pending must NOT preempt it
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED
        )
        assertEquals(1, capturedRunnables.size)
        assertEquals(genAfterClick, module.currentScanGenerationForTesting())

        // Reset and verify unsupported change type bit is ignored when idle
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.miui.home")
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = 1 shl 10
        )
        assertEquals(1, capturedRunnables.size)

        // TEXT change type when idle schedules once, rapid duplicate is coalesced
        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        )
        assertEquals(2, capturedRunnables.size)
        val genAfterContent = module.currentScanGenerationForTesting()

        module.onLauncherContentChangedForTesting(
            service = fakeService,
            packageName = "com.miui.home",
            className = "android.widget.FrameLayout",
            changeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION
        )
        assertEquals(2, capturedRunnables.size)
        assertEquals(genAfterContent, module.currentScanGenerationForTesting())
    }

    @Test
    fun onCapabilitiesSynced_schedulesSettleScanForMonitoredPackagesOnly() {
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }
        val fakeService = FakeGuardService()

        // Disabled -> no-op
        module.onCapabilitiesSynced(fakeService, "com.miui.home")
        assertTrue(capturedRunnables.isEmpty())

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.onCapabilitiesSynced(fakeService, "com.android.chrome")
        module.onCapabilitiesSynced(fakeService, "com.egyptianbanks.instapay")
        module.onCapabilitiesSynced(fakeService, "com.drmohammed.antiporn")
        assertTrue(capturedRunnables.isEmpty())

        module.onCapabilitiesSynced(fakeService, "com.miui.home")
        assertEquals(1, capturedRunnables.size)
        assertTrue(module.hasPendingScanForTesting())

        module.onCapabilitiesSynced(fakeService, "com.miui.securitycenter")
        assertEquals(2, capturedRunnables.size)
    }

    @Test
    fun isMonitoredOverlayPackage_matchesLauncherOnlyWhenEnabled() {
        val fakeService = FakeGuardService()
        assertFalse(module.isMonitoredOverlayPackage(fakeService, "com.miui.home"))

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        assertTrue(module.isMonitoredOverlayPackage(fakeService, "com.miui.home"))
        assertTrue(module.isMonitoredOverlayPackage(fakeService, "com.android.launcher"))
        assertFalse(module.isMonitoredOverlayPackage(fakeService, "com.miui.securitycenter"))
        assertFalse(module.isMonitoredOverlayPackage(fakeService, "com.egyptianbanks.instapay"))
        assertFalse(module.isMonitoredOverlayPackage(fakeService, "com.drmohammed.antiporn"))
    }

    @Test
    fun clickAndLongClick_neverClearExistingHisnAnchor() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        val capturedRunnables = mutableListOf<Runnable>()
        module.scanExecutorOverride = { runnable -> capturedRunnables.add(runnable) }
        val nowMs = RecentsLockGuardScanScheduler.defaultMonotonicNowMs()
        module.setLastHisnAnchorElapsedForTesting(nowMs)
        assertTrue(module.hasRecentHisnAnchor())

        val fakeService = FakeGuardService()
        module.dispatchEventForTesting(fakeService, "com.miui.home", "android.widget.FrameLayout", AccessibilityEvent.TYPE_VIEW_CLICKED)
        assertTrue(module.hasRecentHisnAnchor())
        capturedRunnables.last().run()
        assertTrue(module.hasRecentHisnAnchor())

        module.dispatchEventForTesting(fakeService, "com.miui.home", "android.widget.FrameLayout", AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        assertTrue(module.hasRecentHisnAnchor())
        capturedRunnables.last().run()
        assertTrue(module.hasRecentHisnAnchor())
    }

    @Test
    fun onPolicyUpdated_falseClearsAnchorAndLauncherCache() {
        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = true))
        module.setCachedLauncherForTesting("com.custom.launcher")
        module.setLastHisnAnchorElapsedForTesting(RecentsLockGuardScanScheduler.defaultMonotonicNowMs())
        assertTrue(module.hasRecentHisnAnchor())
        assertTrue(module.requiredEventTypes("com.custom.launcher") != 0)

        module.onPolicyUpdated(DevicePolicyBundle.defaultPolicy().copy(isRecentsLockGuardEnabled = false))
        assertFalse(module.hasRecentHisnAnchor())
        assertEquals(0, module.requiredEventTypes("com.custom.launcher"))
    }
}
