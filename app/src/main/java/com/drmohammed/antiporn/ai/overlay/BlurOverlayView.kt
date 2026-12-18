package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityEvent

/**
 * عنصر View مخصص لرسم بطاقات الحماية الناعمة (Soft Adaptive Privacy Shield Card)
 * مع إسكات أحداث إمكانية الوصول الذاتية وتعويض إزاحة الشاشة.
 */
class BlurOverlayView(context: Context) : View(context) {

    private val regions = ArrayList<RectF>()
    private val screenLocation = IntArray(2)
    private val shaderMatrix = Matrix()
    private val shieldPath = Path()

    @Volatile
    internal var compensateScreenOffset: Boolean = false

    private val density: Float = try {
        context.resources.displayMetrics.density
    } catch (_: Throwable) {
        1.0f
    }

    private val maxCornerRadius = ScreenBlurOverlayManager.DEFAULT_CORNER_RADIUS_DP * density
    private val minGlyphSizePx = ScreenBlurOverlayManager.MIN_GLYPH_BOX_DP * density

    private val baseGradientShader: LinearGradient? = try {
        LinearGradient(
            0f,
            0f,
            0f,
            1f,
            ScreenBlurOverlayManager.COLOR_OVERLAY_GRADIENT_TOP,
            ScreenBlurOverlayManager.COLOR_OVERLAY_GRADIENT_BOTTOM,
            Shader.TileMode.CLAMP
        )
    } catch (_: Throwable) {
        null
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ScreenBlurOverlayManager.COLOR_OVERLAY_FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ScreenBlurOverlayManager.DEFAULT_STROKE_WIDTH_DP * density
        color = ScreenBlurOverlayManager.COLOR_OVERLAY_STROKE
    }

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ScreenBlurOverlayManager.COLOR_OVERLAY_GLYPH
    }

    init {
        setWillNotDraw(false)
        try {
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                accessibilityPaneTitle = null
            }
            visibility = GONE
        } catch (e: Throwable) {
            Log.w(ScreenBlurOverlayManager.TAG, "Overlay property setup ignored: ${e.message}")
        }
    }

    override fun sendAccessibilityEvent(eventType: Int) {
        // Silence self-triggered Accessibility events
    }

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent?) {
        // Silence self-triggered Accessibility events
    }

    fun updateRegions(newRegions: List<RectF>) {
        while (regions.size < newRegions.size) {
            regions.add(RectF())
        }
        while (regions.size > newRegions.size) {
            regions.removeAt(regions.size - 1)
        }
        for (i in newRegions.indices) {
            val src = newRegions[i]
            val dst = regions[i]
            dst.left = src.left
            dst.top = src.top
            dst.right = src.right
            dst.bottom = src.bottom
        }
        try {
            visibility = if (regions.isEmpty()) GONE else VISIBLE
            invalidate()
        } catch (e: Throwable) {
            Log.w(ScreenBlurOverlayManager.TAG, "Overlay property setup ignored: ${e.message}")
        }
    }

    fun clearRegions() {
        regions.clear()
        try {
            visibility = GONE
            invalidate()
        } catch (e: Throwable) {
            Log.w(ScreenBlurOverlayManager.TAG, "Overlay property setup ignored: ${e.message}")
        }
    }

    fun getRegionsSnapshot(): List<RectF> {
        return regions.map {
            val copy = RectF()
            copy.left = it.left
            copy.top = it.top
            copy.right = it.right
            copy.bottom = it.bottom
            copy
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (regions.isEmpty()) return

        var savedCount = -1
        if (compensateScreenOffset) {
            getLocationOnScreen(screenLocation)
            if (screenLocation[0] != 0 || screenLocation[1] != 0) {
                savedCount = canvas.save()
                canvas.translate(-screenLocation[0].toFloat(), -screenLocation[1].toFloat())
            }
        }
        try {
            for (rect in regions) {
                val w = rect.width()
                val h = rect.height()
                if (w <= 0f || h <= 0f) continue
                val radius = minOf(maxCornerRadius, minOf(w, h) * 0.22f)

                val grad = baseGradientShader
                if (grad != null) {
                    shaderMatrix.setScale(1f, h.coerceAtLeast(1f))
                    shaderMatrix.postTranslate(0f, rect.top)
                    grad.setLocalMatrix(shaderMatrix)
                    fillPaint.shader = grad
                } else {
                    fillPaint.shader = null
                }

                canvas.drawRoundRect(rect, radius, radius, fillPaint)
                canvas.drawRoundRect(rect, radius, radius, strokePaint)

                if (w >= minGlyphSizePx && h >= minGlyphSizePx) {
                    drawCenteredShieldMotif(canvas, rect, w, h)
                }
            }
        } finally {
            if (savedCount >= 0) {
                canvas.restoreToCount(savedCount)
            }
        }
    }

    private fun drawCenteredShieldMotif(canvas: Canvas, rect: RectF, w: Float, h: Float) {
        val cx = (rect.left + rect.right) * 0.5f
        val cy = (rect.top + rect.bottom) * 0.5f
        val size = minOf(26f * density, minOf(w, h) * 0.25f)
        val halfW = size * 0.42f
        val halfH = size * 0.50f

        shieldPath.rewind()
        shieldPath.moveTo(cx, cy - halfH)
        shieldPath.lineTo(cx + halfW, cy - halfH * 0.62f)
        shieldPath.lineTo(cx + halfW, cy + halfH * 0.08f)
        shieldPath.quadTo(cx + halfW * 0.78f, cy + halfH * 0.72f, cx, cy + halfH)
        shieldPath.quadTo(cx - halfW * 0.78f, cy + halfH * 0.72f, cx - halfW, cy + halfH * 0.08f)
        shieldPath.lineTo(cx - halfW, cy - halfH * 0.62f)
        shieldPath.close()

        canvas.drawPath(shieldPath, glyphPaint)
    }
}
