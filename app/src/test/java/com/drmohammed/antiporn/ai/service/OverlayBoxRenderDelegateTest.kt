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
}
