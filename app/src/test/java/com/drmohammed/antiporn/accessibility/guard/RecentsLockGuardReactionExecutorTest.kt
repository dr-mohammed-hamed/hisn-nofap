package com.drmohammed.antiporn.accessibility.guard

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecentsLockGuardReactionExecutorTest {

    private var fakeNowMs: Long = 5_000L
    private var toastCount: Int = 0
    private val performedActions = mutableListOf<Int>()
    private var actionHandler: (Int) -> Boolean = { true }
    private val recordedEvents = mutableListOf<Triple<String, Boolean, String>>()
    private lateinit var service: AccessibilityService
    private lateinit var executor: RecentsLockGuardReactionExecutor

    private class FakeGuardService : AccessibilityService() {
        override fun getApplicationContext(): android.content.Context = this
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
    }

    @Before
    fun setUp() {
        fakeNowMs = 5_000L
        toastCount = 0
        performedActions.clear()
        actionHandler = { true }
        recordedEvents.clear()
        service = FakeGuardService()
        executor = RecentsLockGuardReactionExecutor(
            toastShower = { toastCount++ },
            recorder = { _, action, isSuccess, details ->
                recordedEvents.add(Triple(action, isSuccess, details))
            },
            clockMs = { fakeNowMs },
            globalActionPerformer = { _, action ->
                performedActions.add(action)
                actionHandler(action)
            },
            liveTargetChecker = { _, _, _, _ -> true }
        )
    }

    @Test
    fun executeBlock_sendsBackFirst_showsSingleToast_andSchedulesVerify() {
        actionHandler = { it == AccessibilityService.GLOBAL_ACTION_BACK }
        var scheduledVerifyDelay: Long? = null
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "id:menu_item_lock")

        val acted = executor.executeBlock(
            service = service,
            appCtx = service,
            matchResult = match,
            packageName = "com.miui.home",
            scanMs = 12L,
            nodeCount = 44,
            shouldVerifyBack = true,
            onScheduleVerification = { scheduledVerifyDelay = it }
        )

        assertTrue(acted)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), performedActions)
        assertEquals(1, toastCount)
        assertEquals(RecentsLockGuardReactionExecutor.DEFAULT_BACK_VERIFY_DELAY_MS, scheduledVerifyDelay)
        assertTrue(executor.isInCooldown(fakeNowMs + 200L))
        assertFalse(executor.isInCooldown(fakeNowMs + 900L))
        assertEquals(1, recordedEvents.size)
        assertEquals(RecentsLockGuardReactionExecutor.ACTION_BLOCKED, recordedEvents[0].first)
        assertTrue(recordedEvents[0].second)
    }

    @Test
    fun executeBlock_backReturnsFalse_fallsBackImmediatelyToHome_withoutSchedulingVerify() {
        actionHandler = { it == AccessibilityService.GLOBAL_ACTION_HOME }
        var verifyScheduled = false
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "text:unlock")

        val acted = executor.executeBlock(
            service = service,
            appCtx = service,
            matchResult = match,
            packageName = "com.miui.home",
            scanMs = 9L,
            nodeCount = 30,
            shouldVerifyBack = true,
            onScheduleVerification = { verifyScheduled = true }
        )

        assertTrue(acted)
        assertEquals(
            listOf(AccessibilityService.GLOBAL_ACTION_BACK, AccessibilityService.GLOBAL_ACTION_HOME),
            performedActions
        )
        assertEquals(1, toastCount)
        assertFalse(verifyScheduled)
    }

    @Test
    fun executeEscalationHome_doesNotShowSecondToast() {
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "id:menu_item_lock")

        executor.executeBlock(
            service = service,
            appCtx = service,
            matchResult = match,
            packageName = "com.miui.home",
            scanMs = 10L,
            nodeCount = 20,
            shouldVerifyBack = true,
            onScheduleVerification = {}
        )
        assertEquals(1, toastCount)

        fakeNowMs += 180L
        val escalated = executor.executeEscalationHome(
            service = service,
            appCtx = service,
            matchResult = match,
            packageName = "com.miui.home",
            scanMs = 8L,
            nodeCount = 22
        )

        assertTrue(escalated)
        assertEquals(1, toastCount)
        assertEquals(AccessibilityService.GLOBAL_ACTION_HOME, performedActions.last())
        assertEquals(RecentsLockGuardReactionExecutor.ACTION_ESCALATED_HOME, recordedEvents.last().first)
    }

    @Test
    fun executeVerifiedReaction_suppressesTrailing_andAllowsVerificationInsideCooldown() {
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "id:menu_item_lock")
        var suppressCount = 0
        var verifyDelay: Long? = null

        val blocked = executor.executeVerifiedReaction(
            service = service, appCtx = service, matchResult = match, packageName = "com.miui.home",
            isVerificationScan = false, scanStartMs = fakeNowMs, scanMs = 6L, nodeCount = 20,
            ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { it == "com.miui.home" },
            isStillValid = { true }, markSuppressTrailing = { suppressCount++ },
            onScheduleVerification = { verifyDelay = it }
        )
        assertTrue(blocked)
        assertEquals(1, suppressCount)
        assertEquals(180L, verifyDelay)
        assertEquals(1, toastCount)

        // Verification runs 180ms later (inside 800ms cooldown) -> MUST still escalate to HOME without second Toast
        fakeNowMs += 180L
        val escalated = executor.executeVerifiedReaction(
            service = service, appCtx = service, matchResult = match, packageName = "com.miui.home",
            isVerificationScan = true, scanStartMs = fakeNowMs, scanMs = 5L, nodeCount = 18,
            ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { it == "com.miui.home" },
            isStillValid = { true }, markSuppressTrailing = { suppressCount++ },
            onScheduleVerification = {}
        )
        assertTrue(escalated)
        assertEquals(2, suppressCount)
        assertEquals(1, toastCount)
        assertEquals(
            listOf(AccessibilityService.GLOBAL_ACTION_BACK, AccessibilityService.GLOBAL_ACTION_HOME),
            performedActions
        )
    }

    @Test
    fun isLiveActiveWindowStillTarget_failsClosedWhenRootAndForegroundUnknown() {
        val defaultExecutor = RecentsLockGuardReactionExecutor(
            toastShower = { toastCount++ },
            recorder = { _, _, _, _ -> },
            clockMs = { fakeNowMs },
            globalActionPerformer = { _, _ -> true }
        )
        assertFalse(
            defaultExecutor.isLiveActiveWindowStillTarget(
                service = service,
                ownPackageName = "com.drmohammed.antiporn",
                expectedPackage = "com.miui.home",
                isCachedLauncherValid = { it == "com.miui.home" }
            )
        )
        assertFalse(
            defaultExecutor.isLiveActiveWindowStillTarget(
                service = service,
                ownPackageName = "com.drmohammed.antiporn",
                expectedPackage = RecentsLockGuardPackages.SYSTEM_UI_PACKAGE,
                isCachedLauncherValid = { false }
            )
        )
    }

    @Test
    fun executeBlock_bothGlobalActionsFail_doesNotShowToast() {
        actionHandler = { false }
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.OEM_SECURITY_LOCK_MANAGER, "screen:locked apps")
        var suppressed = false

        val acted = executor.executeVerifiedReaction(
            service = service, appCtx = service, matchResult = match, packageName = "com.miui.securitycenter",
            isVerificationScan = false, scanStartMs = fakeNowMs, scanMs = 11L, nodeCount = 50,
            ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { false },
            isStillValid = { true }, markSuppressTrailing = { suppressed = true },
            onScheduleVerification = {}
        )

        assertFalse(acted)
        assertFalse(suppressed)
        assertEquals(0, toastCount)
        assertEquals(1, recordedEvents.size)
        assertFalse(recordedEvents[0].second)
    }

    @Test
    fun executeVerifiedReaction_negativeDeltaScanStartMs_doesNotBypassCooldown() {
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "id:menu_item_lock")
        val firstStartMs = fakeNowMs
        fakeNowMs = 5_200L
        assertTrue(
            executor.executeVerifiedReaction(
                service = service, appCtx = service, matchResult = match, packageName = "com.miui.home",
                isVerificationScan = false, scanStartMs = firstStartMs, scanMs = 5L, nodeCount = 12,
                ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { it == "com.miui.home" },
                isStillValid = { true }, markSuppressTrailing = {}, onScheduleVerification = {}
            )
        )
        assertEquals(1, performedActions.size)

        // Overlapping scan started BEFORE reaction timestamp (scanStartMs < lastReactionElapsedMs) must still respect cooldown
        fakeNowMs = 5_400L
        assertFalse(
            executor.executeVerifiedReaction(
                service = service, appCtx = service, matchResult = match, packageName = "com.miui.home",
                isVerificationScan = false, scanStartMs = 5_100L, scanMs = 5L, nodeCount = 12,
                ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { it == "com.miui.home" },
                isStillValid = { true }, markSuppressTrailing = {}, onScheduleVerification = {}
            )
        )
        assertEquals(1, performedActions.size)
    }

    @Test
    fun executeVerifiedReaction_doesNotScheduleVerificationWhenInvalidatedDuringBackIpc() {
        var valid = true
        var verifyScheduled = false
        val match = RecentsGuardMatchResult(RecentsGuardMatchType.LAUNCHER_UNLOCK_MENU, "id:menu_item_lock")
        actionHandler = {
            valid = false
            true
        }

        val acted = executor.executeVerifiedReaction(
            service = service, appCtx = service, matchResult = match, packageName = "com.miui.home",
            isVerificationScan = false, scanStartMs = fakeNowMs, scanMs = 5L, nodeCount = 10,
            ownPackageName = "com.drmohammed.antiporn", isCachedLauncherValid = { it == "com.miui.home" },
            isStillValid = { valid }, markSuppressTrailing = {},
            onScheduleVerification = { verifyScheduled = true }
        )
        assertTrue(acted)
        assertFalse(verifyScheduled)
    }

    @Test
    fun recordUnblockedMenuDiagnostic_isRateLimitedAndPrivacySafe() {
        assertTrue(
            executor.recordUnblockedMenuDiagnostic(
                appCtx = service,
                packageName = "com.miui.home",
                eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                hasRawHisnAnchor = true,
                effectiveRecentAnchor = false,
                otherCardSuppressed = true,
                nodeCount = 35,
                scanMs = 7L
            )
        )
        assertEquals(1, recordedEvents.size)
        assertEquals(RecentsLockGuardReactionExecutor.ACTION_UNBLOCKED_MENU, recordedEvents[0].first)
        assertTrue(recordedEvents[0].second)
        assertEquals(
            "pkg=com.miui.home, evt=${AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED}, " +
                "rawAnchor=true, recentAnchor=false, otherSuppressed=true, nodes=35, scanMs=7",
            recordedEvents[0].third
        )

        fakeNowMs += 1_500L
        assertFalse(
            executor.recordUnblockedMenuDiagnostic(
                appCtx = service,
                packageName = "com.miui.home",
                eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                hasRawHisnAnchor = false,
                effectiveRecentAnchor = false,
                otherCardSuppressed = false,
                nodeCount = 12,
                scanMs = 4L
            )
        )
        assertEquals(1, recordedEvents.size)

        fakeNowMs += 1_600L
        assertTrue(
            executor.recordUnblockedMenuDiagnostic(
                appCtx = service,
                packageName = "com.miui.home",
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                hasRawHisnAnchor = false,
                effectiveRecentAnchor = false,
                otherCardSuppressed = false,
                nodeCount = 18,
                scanMs = 5L
            )
        )
        assertEquals(2, recordedEvents.size)
    }
}
