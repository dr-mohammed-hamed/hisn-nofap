package com.drmohammed.antiporn.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.overlay.BlurOverlayView
import com.drmohammed.antiporn.ai.overlay.PrecautionaryCoverController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiOverlayRenderingTest {

    @Test
    fun blurOverlayView_drawsFullyOpaquePixelsOnWhiteAndBlackBackgrounds() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val overlay = BlurOverlayView(context)
        val width = 300
        val height = 400
        val rect = RectF(40f, 60f, 260f, 340f)

        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        overlay.layout(0, 0, width, height)
        overlay.updateSnapshot(
            renderSeq = 1L,
            sceneGenerationId = 1L,
            boxRegions = listOf(rect),
            curtainRects = emptyList()
        )

        val whiteBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(whiteBitmap).apply {
            drawColor(Color.WHITE)
            overlay.draw(this)
        }
        val blackBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(blackBitmap).apply {
            drawColor(Color.BLACK)
            overlay.draw(this)
        }

        // Corners and interior points inside the opaque cover must match regardless of underlying background
        val samplePoints = listOf(
            60 to 80,
            240 to 80,
            60 to 320,
            240 to 320,
            150 to 200
        )
        for ((x, y) in samplePoints) {
            val whitePx = whiteBitmap.getPixel(x, y)
            val blackPx = blackBitmap.getPixel(x, y)
            assertEquals("Alpha must be opaque at ($x,$y)", 255, Color.alpha(whitePx))
            assertEquals("Rendered pixel must not leak background at ($x,$y)", whitePx, blackPx)
        }
        whiteBitmap.recycle()
        blackBitmap.recycle()
    }

    @Test
    fun precautionaryCoverController_handsOffAtomicallyToOverlaySnapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val overlay = BlurOverlayView(context)
        val controller = PrecautionaryCoverController()

        val curtainCmd = controller.onSceneTransition(
            sceneGenerationId = 10L,
            targetBounds = listOf(PrecautionaryCoverController.CoverRect(0f, 0f, 1f, 1f)),
            configuredLevel = AiProtectionLevel.MAXIMUM,
            captureMode = PrecautionaryCoverController.CaptureMode.CLEAN_WINDOW,
            isCleanWindowVerified = true,
            isScannerRunning = true,
            isOverlayAvailable = true
        )
        assertTrue(curtainCmd.curtainRects.isNotEmpty())

        overlay.updateSnapshot(
            renderSeq = 1L,
            sceneGenerationId = 10L,
            boxRegions = emptyList(),
            curtainRects = curtainCmd.curtainRects.map { RectF(it.left * 300f, it.top * 400f, it.right * 300f, it.bottom * 400f) }
        )
        assertEquals(1, overlay.getCurtainRegionsSnapshot().size)

        val handoffCmd = controller.onScanCompleted(
            sceneGenerationId = 10L,
            finalBoxes = listOf(PrecautionaryCoverController.CoverRect(0.2f, 0.2f, 0.8f, 0.8f))
        )
        assertNotNull(handoffCmd)
        val nonNullHandoff = handoffCmd ?: return
        overlay.updateSnapshot(
            renderSeq = 2L,
            sceneGenerationId = 10L,
            boxRegions = nonNullHandoff.boxRects.map { RectF(it.left * 300f, it.top * 400f, it.right * 300f, it.bottom * 400f) },
            curtainRects = nonNullHandoff.curtainRects.map { RectF(it.left * 300f, it.top * 400f, it.right * 300f, it.bottom * 400f) }
        )
        assertTrue(nonNullHandoff.isAtomicSwap)
        assertTrue(overlay.getCurtainRegionsSnapshot().isEmpty())
        assertEquals(1, overlay.getRegionsSnapshot().size)
    }
}
