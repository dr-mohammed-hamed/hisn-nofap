package com.drmohammed.antiporn.ai.overlay

import com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CaptureMode
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CoverRect
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.TimeoutToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrecautionaryCoverControllerTest {

    private class FakeTimerScheduler {
        data class Entry(val delayMs: Long, val token: TimeoutToken, val callback: () -> Unit)
        val scheduled = mutableListOf<Entry>()
        val cancelled = mutableListOf<TimeoutToken>()

        fun schedule(delayMs: Long, token: TimeoutToken, onTimeout: () -> Unit) {
            scheduled.add(Entry(delayMs, token, onTimeout))
        }

        fun cancel(token: TimeoutToken) {
            cancelled.add(token)
            scheduled.removeAll { it.token == token }
        }
    }

    private fun box(l: Float = 0.1f, t: Float = 0.1f, r: Float = 0.9f, b: Float = 0.9f): CoverRect =
        CoverRect(l, t, r, b)

    private fun createController(
        clockRef: () -> Long,
        scheduler: FakeTimerScheduler,
        maxBudgetMs: Long = 800L
    ): PrecautionaryCoverController = PrecautionaryCoverController(
        maxBudgetMs = maxBudgetMs,
        clockMs = clockRef,
        scheduleTimeout = { d, t, cb -> scheduler.schedule(d, t, cb) },
        cancelTimeout = { t -> scheduler.cancel(t) }
    )

    @Test
    fun cleanWindowVerified_raisesImmediateCurtain_andSwapsAtomicallyOnScanComplete() {
        var nowMs = 1_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val enterCmd = controller.onSceneTransition(
            sceneGenerationId = 1L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )

        assertEquals(1, enterCmd.curtainRects.size)
        assertTrue(enterCmd.runtimeStatus.isCurtainActive)
        assertEquals(AiProtectionLevel.MAXIMUM, enterCmd.runtimeStatus.effectiveLevel)
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(800L, scheduler.scheduled[0].delayMs)

        nowMs += 200L
        val finalBox = box(0.2f, 0.3f, 0.5f, 0.7f)
        val swapCmd = controller.onScanCompleted(sceneGenerationId = 1L, finalBoxes = listOf(finalBox))
        assertNotNull(swapCmd)
        assertTrue(swapCmd?.isAtomicSwap == true)
        assertTrue(swapCmd?.curtainRects.isNullOrEmpty())
        assertEquals(listOf(finalBox), swapCmd?.boxRects)
        assertFalse(swapCmd?.runtimeStatus?.isCurtainActive == true)
        assertEquals(1, scheduler.cancelled.size)
        assertEquals(200L, swapCmd?.runtimeStatus?.curtainActiveDurationMs)
    }

    @Test
    fun mediaProjection_neverCoversBeforeOwnedSnapshot_thenRaisesCurtainAfterCapture() {
        var nowMs = 2_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val enterCmd = controller.onSceneTransition(
            sceneGenerationId = 5L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.MEDIA_PROJECTION,
            isCleanWindowVerified = false,
            isScannerRunning = true,
            isOverlayAvailable = true
        )

        // MUST NOT cover sole capture source before holding owned snapshot.
        assertTrue(enterCmd.curtainRects.isEmpty())
        assertFalse(enterCmd.runtimeStatus.isCurtainActive)
        assertTrue(scheduler.scheduled.isEmpty())

        nowMs += 50L
        val captureCmd = controller.onOwnedSnapshotCaptured(sceneGenerationId = 5L)
        assertNotNull(captureCmd)
        assertEquals(1, captureCmd?.curtainRects?.size)
        assertTrue(captureCmd?.runtimeStatus?.isCurtainActive == true)
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(800L, scheduler.scheduled[0].delayMs)
    }

    @Test
    fun budget800ms_isNeverExtendedByRepeatedEvents_andNeverRepeatsOnSameScene() {
        var nowMs = 5_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val first = controller.onSceneTransition(
            sceneGenerationId = 10L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertEquals(1, first.curtainRects.size)

        // Scroll/drag retry 500ms later: MUST NOT extend past 800ms total.
        nowMs += 500L
        controller.onSceneTransition(
            sceneGenerationId = 10L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(800L, scheduler.scheduled[0].delayMs)

        // Timeout fires at +800ms -> lifts curtain & degrades to STRICT while keeping configured MAXIMUM.
        nowMs += 300L
        val timeoutCmd = controller.onTimeoutFired(scheduler.scheduled[0].token)
        assertNotNull(timeoutCmd)
        assertTrue(timeoutCmd?.curtainRects.isNullOrEmpty())
        assertTrue(timeoutCmd?.isAtomicSwap == true)
        assertEquals(AiProtectionLevel.MAXIMUM, timeoutCmd?.runtimeStatus?.configuredLevel)
        assertEquals(AiProtectionLevel.STRICT, timeoutCmd?.runtimeStatus?.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE, timeoutCmd?.runtimeStatus?.fallbackReason)

        // Re-entering same scene MUST NOT repeat the curtain cycle.
        nowMs += 100L
        val repeatCmd = controller.onSceneTransition(
            sceneGenerationId = 10L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(repeatCmd.curtainRects.isEmpty())
    }

    @Test
    fun staleTimeoutToken_isRejectedAndNeverDismissesNewerCoverOrBoxes() {
        var nowMs = 1_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 1L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        val staleToken = scheduler.scheduled[0].token

        nowMs += 100L
        controller.onSceneTransition(
            sceneGenerationId = 2L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )

        // Stale timer fires for scene 1 -> MUST be ignored.
        assertNull(controller.onTimeoutFired(staleToken))
        assertTrue(controller.getRuntimeStatus().isCurtainActive)
    }

    @Test
    fun capabilityFailureAndRecovery_reportsTruthfulStatusWithoutMutatingConfiguredMaximum() {
        var nowMs = 1_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 3L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )

        // Scanner stops -> MUST report SCANNER_STOPPED (never STRICT running).
        val (stopChanged, stopStatus) = controller.onCapabilitiesChanged(isScannerRunning = false)
        assertTrue(stopChanged)
        assertEquals(AiProtectionFallbackReason.SCANNER_STOPPED, stopStatus.fallbackReason)
        assertFalse(stopStatus.isCurtainActive)

        // Touch passthrough restricted on API 31+ -> MUST report TOUCH_PASSTHROUGH_RESTRICTED.
        val (_, touchStatus) = controller.onCapabilitiesChanged(
            isScannerRunning = true,
            isOverlayAvailable = false,
            isTouchPassthroughRestricted = true
        )
        assertEquals(AiProtectionFallbackReason.TOUCH_PASSTHROUGH_RESTRICTED, touchStatus.fallbackReason)

        // Overlay unavailable -> MUST report OVERLAY_UNAVAILABLE.
        val (_, overlayStatus) = controller.onCapabilitiesChanged(
            isScannerRunning = true,
            isOverlayAvailable = false,
            isTouchPassthroughRestricted = false
        )
        assertEquals(AiProtectionFallbackReason.OVERLAY_UNAVAILABLE, overlayStatus.fallbackReason)

        // Recovery -> auto-restores MAXIMUM without mutating configured policy.
        val (recChanged, recStatus) = controller.onCapabilitiesChanged(
            isScannerRunning = true,
            isOverlayAvailable = true,
            isTouchPassthroughRestricted = false,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true
        )
        assertTrue(recChanged)
        assertEquals(AiProtectionLevel.MAXIMUM, recStatus.configuredLevel)
        assertEquals(AiProtectionLevel.MAXIMUM, recStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.NONE, recStatus.fallbackReason)

        // Duplicate call reports statusChanged = false (no duplicate alerts).
        val (dupChanged, _) = controller.onCapabilitiesChanged(isCleanWindowVerified = true)
        assertFalse(dupChanged)
    }

    @Test
    fun curtainRatioTelemetry_tracksExactActiveDurationAndResetsCleanly() {
        var nowMs = 0L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 7L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        nowMs = 250L
        controller.onScanCompleted(sceneGenerationId = 7L, finalBoxes = emptyList())
        nowMs = 1_000L

        val status = controller.getRuntimeStatus()
        assertEquals(250L, status.curtainActiveDurationMs)
        assertEquals(1_000L, status.totalObservedDurationMs)
        assertEquals(0.25f, status.curtainActiveRatio, 0.01f)

        controller.resetTelemetry()
        val reset = controller.getRuntimeStatus()
        assertEquals(0L, reset.curtainActiveDurationMs)
        assertEquals(0f, reset.curtainActiveRatio, 0.001f)
    }

    @Test
    fun staleSceneGeneration_isIgnoredWithoutCancellingActiveCover() {
        var nowMs = 1_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val enterCmd = controller.onSceneTransition(
            sceneGenerationId = 5L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(enterCmd.runtimeStatus.isCurtainActive)
        assertEquals(1, scheduler.scheduled.size)

        // Stale scene 4 arrives -> MUST be ignored without cancelling active curtain or timer.
        nowMs += 50L
        val staleCmd = controller.onSceneTransition(
            sceneGenerationId = 4L,
            targetBounds = listOf(box(0.2f, 0.2f, 0.4f, 0.4f)),
            configuredLevel = AiProtectionLevel.BALANCED,
            captureMode = CaptureMode.NONE_OR_UNVERIFIED,
            isCleanWindowVerified = false,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertEquals(5L, staleCmd.sceneGenerationId)
        assertTrue(staleCmd.runtimeStatus.isCurtainActive)
        assertEquals(AiProtectionLevel.MAXIMUM, staleCmd.runtimeStatus.configuredLevel)
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(1, scheduler.scheduled.size)
    }

    @Test
    fun timeoutDegradation_persistsAcrossSameSceneRepeatUntilRecoveryOrNewScene() {
        var nowMs = 2_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 12L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )

        nowMs += 800L
        val timeoutCmd = controller.onTimeoutFired(scheduler.scheduled[0].token)
        assertNotNull(timeoutCmd)
        assertEquals(AiProtectionLevel.STRICT, timeoutCmd?.runtimeStatus?.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE, timeoutCmd?.runtimeStatus?.fallbackReason)

        // Repeating same scene transition MUST preserve degraded STRICT status.
        nowMs += 100L
        val repeatCmd = controller.onSceneTransition(
            sceneGenerationId = 12L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertEquals(AiProtectionLevel.STRICT, repeatCmd.runtimeStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE, repeatCmd.runtimeStatus.fallbackReason)
        assertTrue(repeatCmd.curtainRects.isEmpty())

        // Scan completion restores MAXIMUM on healthy source.
        val completedCmd = controller.onScanCompleted(sceneGenerationId = 12L, finalBoxes = emptyList())
        assertNotNull(completedCmd)
        assertEquals(AiProtectionLevel.MAXIMUM, completedCmd?.runtimeStatus?.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.NONE, completedCmd?.runtimeStatus?.fallbackReason)
    }

    @Test
    fun onCancel_scannerStopped_preservesConfiguredLevelAsEffectiveLevel() {
        var nowMs = 3_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 8L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        nowMs += 800L
        val degraded = controller.onTimeoutFired(scheduler.scheduled[0].token)
        assertEquals(AiProtectionLevel.STRICT, degraded?.runtimeStatus?.effectiveLevel)

        val cancelCmd = controller.onCancel(clearBoxes = true, isScannerStopped = true)
        assertFalse(cancelCmd.runtimeStatus.isScannerRunning)
        assertEquals(AiProtectionLevel.MAXIMUM, cancelCmd.runtimeStatus.configuredLevel)
        assertEquals(AiProtectionLevel.MAXIMUM, cancelCmd.runtimeStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.SCANNER_STOPPED, cancelCmd.runtimeStatus.fallbackReason)
    }

    @Test
    fun unverifiedOrNoneCaptureMode_degradesToStrictWithoutRaisingCurtain() {
        var nowMs = 4_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val noneCmd = controller.onSceneTransition(
            sceneGenerationId = 20L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.NONE_OR_UNVERIFIED,
            isCleanWindowVerified = false,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(noneCmd.curtainRects.isEmpty())
        assertFalse(noneCmd.runtimeStatus.isCurtainActive)
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(AiProtectionLevel.MAXIMUM, noneCmd.runtimeStatus.configuredLevel)
        assertEquals(AiProtectionLevel.STRICT, noneCmd.runtimeStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE, noneCmd.runtimeStatus.fallbackReason)

        nowMs += 100L
        val unverifiedCleanCmd = controller.onSceneTransition(
            sceneGenerationId = 21L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = false,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(unverifiedCleanCmd.curtainRects.isEmpty())
        assertFalse(unverifiedCleanCmd.runtimeStatus.isCurtainActive)
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(AiProtectionLevel.MAXIMUM, unverifiedCleanCmd.runtimeStatus.configuredLevel)
        assertEquals(AiProtectionLevel.STRICT, unverifiedCleanCmd.runtimeStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.CLEAN_CAPTURE_UNAVAILABLE, unverifiedCleanCmd.runtimeStatus.fallbackReason)
    }

    @Test
    fun onCapabilitiesChanged_updatesConfiguredAndEffectiveLevelImmediately() {
        var nowMs = 5_000L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        val enterCmd = controller.onSceneTransition(
            sceneGenerationId = 30L,
            targetBounds = listOf(box()),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(enterCmd.runtimeStatus.isCurtainActive)
        assertEquals(1, scheduler.scheduled.size)

        nowMs += 50L
        val (downgradedChanged, downgradedStatus) = controller.onCapabilitiesChanged(
            configuredLevel = AiProtectionLevel.BALANCED
        )
        assertTrue(downgradedChanged)
        assertEquals(AiProtectionLevel.BALANCED, downgradedStatus.configuredLevel)
        assertEquals(AiProtectionLevel.BALANCED, downgradedStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.NONE, downgradedStatus.fallbackReason)
        assertFalse(downgradedStatus.isCurtainActive)
        assertEquals(1, scheduler.cancelled.size)

        nowMs += 50L
        val (upgradedChanged, upgradedStatus) = controller.onCapabilitiesChanged(
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true
        )
        assertTrue(upgradedChanged)
        assertEquals(AiProtectionLevel.MAXIMUM, upgradedStatus.configuredLevel)
        assertEquals(AiProtectionLevel.MAXIMUM, upgradedStatus.effectiveLevel)
        assertEquals(AiProtectionFallbackReason.NONE, upgradedStatus.fallbackReason)
    }

    @Test
    fun r09_partialBoxConfirmedDuringCurtain_handedOffAtomicallyAt800msTimeout() {
        var nowMs = 0L
        val scheduler = FakeTimerScheduler()
        val controller = createController({ nowMs }, scheduler)

        controller.onSceneTransition(
            sceneGenerationId = 20L,
            targetBounds = listOf(box(0f, 0.1f, 1f, 0.9f)),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertEquals(1, scheduler.scheduled.size)

        // Stage 0 confirms a box at 150ms while stage 3 hangs past 800ms.
        nowMs = 150L
        val detectedBox = box(0.2f, 0.3f, 0.6f, 0.7f)
        controller.onPartialBoxesUpdated(sceneGenerationId = 20L, knownBoxes = listOf(detectedBox))
        assertTrue(controller.getRuntimeStatus().isCurtainActive)

        // Timeout fires at 800ms: MUST atomically swap curtain directly to detectedBox (zero empty reveal!).
        nowMs = 800L
        val timeoutCmd = controller.onTimeoutFired(scheduler.scheduled[0].token)
        assertNotNull(timeoutCmd)
        assertTrue(timeoutCmd?.isAtomicSwap == true)
        assertTrue(timeoutCmd?.curtainRects?.isEmpty() == true)
        assertEquals(listOf(detectedBox), timeoutCmd?.boxRects)
        assertFalse(timeoutCmd?.shouldClearAll == true)
    }

    @Test
    fun r10_computeTrustedCoverBounds_returnsEmptyOnInvalidOrMissingBounds() {
        val empty = com.drmohammed.antiporn.ai.service.AiCoordinatorCoverDelegate.computeTrustedCoverBounds(
            windowBounds = com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds(0, 0, 0, 0),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertTrue("Missing window bounds must NOT fall back to full-screen curtain", empty.isEmpty())

        val valid = com.drmohammed.antiporn.ai.service.AiCoordinatorCoverDelegate.computeTrustedCoverBounds(
            windowBounds = com.drmohammed.antiporn.ai.service.AiSceneSession.SceneWindowBounds(0, 240, 1080, 2160),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(1, valid.size)
        assertEquals(0.1f, valid[0].top, 0.001f)
        assertEquals(0.9f, valid[0].bottom, 0.001f)
    }

    @Test
    fun r10_computeTrustedContentBounds_subtractsSystemBarsAndClipsSplitScreen() {
        val statusBar = android.graphics.Rect().apply { left = 0; top = 0; right = 1080; bottom = 96 }
        val navBar = android.graphics.Rect().apply { left = 0; top = 2256; right = 1080; bottom = 2400 }
        val splitTarget = android.graphics.Rect().apply { left = 0; top = 0; right = 1080; bottom = 1200 }

        val content = com.drmohammed.antiporn.accessibility.core.StandaloneVisionAiDelegate.computeTrustedContentBounds(
            targetBounds = splitTarget,
            displayWidth = 1080,
            displayHeight = 2400,
            systemBarRects = listOf(statusBar, navBar)
        )
        assertEquals(0, content.left)
        assertEquals(96, content.top)
        assertEquals(1080, content.right)
        assertEquals(1200, content.bottom)

        val rects = com.drmohammed.antiporn.ai.service.AiCoordinatorCoverDelegate.computeTrustedCoverBounds(
            windowBounds = content,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(1, rects.size)
        assertEquals(96f / 2400f, rects[0].top, 0.001f)
        assertEquals(1200f / 2400f, rects[0].bottom, 0.001f)
    }
}
