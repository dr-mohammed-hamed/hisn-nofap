package com.drmohammed.antiporn.ai.service

import android.content.ContextWrapper
import android.graphics.RectF
import com.drmohammed.antiporn.ai.core.tracking.TrackedModestyBox
import com.drmohammed.antiporn.ai.overlay.OverlayScheduler
import com.drmohammed.antiporn.ai.overlay.ScreenBlurOverlayManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayBoxRenderDelegateTest {

    private class ImmediateScheduler : OverlayScheduler {
        val delayed = mutableListOf<Runnable>()

        override fun post(runnable: Runnable) {
            runnable.run()
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            delayed.add(runnable)
        }

        override fun removeCallbacks(runnable: Runnable) {
            delayed.remove(runnable)
        }
    }

    private val stubContext = object : ContextWrapper(null) {
        override fun getApplicationContext() = this
        override fun getPackageName(): String = "com.drmohammed.antiporn"
        override fun getSystemService(name: String): Any? = null
    }

    @Test
    fun testRenderTrackedBoxesIfChanged_resyncsWhenPendingClearEvenIfBoxesUnchanged() {
        val scheduler = ImmediateScheduler()
        val overlay = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            persistenceMs = 650L,
            canDrawOverlaysChecker = { false }
        ).apply { isKltTrackingActive = false }

        val delegate = OverlayBoxRenderDelegate(
            appContext = stubContext,
            isKltEnabled = false,
            screenSizeProvider = { 1080 to 2400 }
        )
        val boxes: List<RectF> = listOf(TrackedModestyBox.createRectF(0.2f, 0.2f, 0.6f, 0.6f))

        // 1. Initial draw
        delegate.renderTrackedBoxesIfChanged(boxes, overlay)
        assertTrue(overlay.hasActiveRegions)
        assertFalse(overlay.isPendingClear)

        // 2. Transient empty update marks overlay isPendingClear = true
        overlay.updateRegions(emptyList())
        assertTrue(overlay.isPendingClear)

        // 3. Same boxes arrive again -> delegate MUST redraw and cancel isPendingClear
        delegate.renderTrackedBoxesIfChanged(boxes, overlay)
        assertTrue(overlay.hasActiveRegions)
        assertFalse("Redraw must clear isPendingClear even when box coordinates match lastDrawnPixelBoxes", overlay.isPendingClear)
    }

    @Test
    fun testRenderAtomicHandoff_swapsCurtainAndRejectsStaleScene() {
        val scheduler = ImmediateScheduler()
        val overlay = ScreenBlurOverlayManager(
            context = stubContext,
            scheduler = scheduler,
            canDrawOverlaysChecker = { false },
            screenSizeProvider = { 1080 to 2400 }
        )
        val delegate = OverlayBoxRenderDelegate(
            appContext = stubContext,
            isKltEnabled = false,
            screenSizeProvider = { 1080 to 2400 }
        )
        val status = com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.RuntimeProtectionStatus(
            configuredLevel = com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.MAXIMUM,
            effectiveLevel = com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel.MAXIMUM,
            fallbackReason = com.drmohammed.antiporn.ai.core.policy.AiProtectionFallbackReason.NONE,
            isScannerRunning = true,
            isOverlayAvailable = true,
            isCurtainActive = true,
            curtainActiveDurationMs = 100L,
            totalObservedDurationMs = 200L,
            curtainActiveRatio = 0.5f
        )
        val curtainCmd = com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CoverHandoffCommand(
            sceneGenerationId = 5L,
            coverId = 1L,
            curtainRects = listOf(com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CoverRect(0f, 0f, 1f, 1f)),
            boxRects = emptyList(),
            isAtomicSwap = false,
            shouldClearAll = false,
            runtimeStatus = status
        )
        delegate.renderAtomicHandoff(curtainCmd, overlay, currentSceneGenerationId = 5L)
        assertTrue(overlay.getActiveCurtainRegions().size == 1)

        val staleCmd = curtainCmd.copy(
            sceneGenerationId = 4L,
            curtainRects = emptyList(),
            boxRects = listOf(com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CoverRect(0.2f, 0.2f, 0.4f, 0.4f)),
            isAtomicSwap = true
        )
        delegate.renderAtomicHandoff(staleCmd, overlay, currentSceneGenerationId = 5L)
        assertTrue("Stale scene handoff must not clear current curtain", overlay.getActiveCurtainRegions().size == 1)

        val swapCmd = curtainCmd.copy(
            sceneGenerationId = 5L,
            curtainRects = emptyList(),
            boxRects = listOf(com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController.CoverRect(0.2f, 0.2f, 0.5f, 0.6f)),
            isAtomicSwap = true
        )
        delegate.renderAtomicHandoff(swapCmd, overlay, currentSceneGenerationId = 5L)
        assertTrue(overlay.getActiveCurtainRegions().isEmpty())
        assertTrue(overlay.getActiveRegions().size == 1)
    }
}
