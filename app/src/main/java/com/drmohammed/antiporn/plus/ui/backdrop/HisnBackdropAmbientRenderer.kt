package com.drmohammed.antiporn.plus.ui.backdrop

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import com.drmohammed.antiporn.plus.model.PlusThemeId
import timber.log.Timber
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Offscreen downscaled (`0.35x`, memory-capped) soft-blur ambient layer renderer
 * for [HisnGeometricBackdropDrawable]. Guards against OOM and ensures reusable
 * paint state cleanup on every exit path.
 */
internal class HisnBackdropAmbientRenderer {

    private var ambientBitmap: Bitmap? = null

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blurStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun getBitmap(): Bitmap? = ambientBitmap?.takeUnless { it.isRecycled }

    fun rebuild(
        fullW: Int,
        fullH: Int,
        themeId: PlusThemeId,
        isRtl: Boolean,
        density: Float,
        primaryColor: Int,
        secondaryColor: Int,
        outlineColor: Int,
        goldColor: Int,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ) {
        if (fullW <= 0 || fullH <= 0) {
            release()
            return
        }
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 2f

        val rawW = (fullW * AMBIENT_SCALE).roundToInt().coerceAtLeast(1)
        val rawH = (fullH * AMBIENT_SCALE).roundToInt().coerceAtLeast(1)
        val pixelCount = rawW.toLong() * rawH.toLong()
        val capFactor = if (pixelCount > MAX_AMBIENT_PIXELS) {
            sqrt(MAX_AMBIENT_PIXELS.toDouble() / pixelCount.toDouble()).toFloat()
        } else {
            1f
        }
        val bmpW = (rawW * capFactor).roundToInt().coerceAtLeast(1)
        val bmpH = (rawH * capFactor).roundToInt().coerceAtLeast(1)

        val existing = ambientBitmap
        val bitmap = if (existing != null && !existing.isRecycled && existing.width == bmpW && existing.height == bmpH) {
            existing.eraseColor(Color.TRANSPARENT)
            existing
        } else {
            release()
            try {
                Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                Timber.tag(TAG).w(e, "OOM creating ambient bitmap %dx%d; falling back to vector paths", bmpW, bmpH)
                return
            } catch (e: IllegalArgumentException) {
                Timber.tag(TAG).w(e, "Invalid ambient bitmap dimensions %dx%d", bmpW, bmpH)
                return
            }
        }
        ambientBitmap = bitmap

        val scaleX = bmpW.toFloat() / fullW.toFloat()
        val scaleY = bmpH.toFloat() / fullH.toFloat()
        val offscreen = Canvas(bitmap)
        val bw = bmpW.toFloat()
        val bh = bmpH.toFloat()

        val rtlSave = if (isRtl) {
            offscreen.save().also { offscreen.scale(-1f, 1f, bw * 0.5f, bh * 0.5f) }
        } else {
            -1
        }
        try {
            val haloAccent = when (themeId) {
                PlusThemeId.DEFAULT_EMERALD,
                PlusThemeId.WARM_PARCHMENT -> goldColor
                PlusThemeId.DEEP_SAPPHIRE -> secondaryColor
                PlusThemeId.MIDNIGHT_AMOLED -> primaryColor
                PlusThemeId.MINIMAL_SLATE -> outlineColor
            }

            drawSoftHalo(offscreen, bw * 0.88f, bh * 0.08f, max(bw, bh) * 0.42f, primaryColor, 0.72f)
            drawSoftHalo(offscreen, bw * 0.12f, bh * 0.14f, max(bw, bh) * 0.34f, secondaryColor, 0.50f)
            drawSoftHalo(offscreen, bw * 0.16f, bh * 0.90f, max(bw, bh) * 0.40f, primaryColor, 0.60f)
            drawSoftHalo(offscreen, bw * 0.86f, bh * 0.86f, max(bw, bh) * 0.32f, haloAccent, 0.45f)

            val rawBlur = (8f * safeDensity) * scaleX
            val blurRadius = if (rawBlur.isFinite()) rawBlur.coerceIn(2f, 24f) else 2f
            val rawStroke = (2.6f * safeDensity) * scaleX
            blurStrokePaint.maskFilter = BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)
            blurStrokePaint.strokeWidth = if (rawStroke.isFinite()) rawStroke.coerceAtLeast(1.2f) else 1.2f

            val pathSave = offscreen.save()
            try {
                offscreen.scale(scaleX, scaleY)
                blurStrokePaint.color = withAlpha(primaryColor, 0.85f)
                offscreen.drawPath(primaryPath, blurStrokePaint)
                blurStrokePaint.color = withAlpha(secondaryColor, 0.65f)
                offscreen.drawPath(secondaryPath, blurStrokePaint)
                blurStrokePaint.color = withAlpha(haloAccent, 0.55f)
                offscreen.drawPath(accentPath, blurStrokePaint)
            } finally {
                offscreen.restoreToCount(pathSave)
            }
        } finally {
            blurStrokePaint.maskFilter = null
            haloPaint.shader = null
            if (rtlSave >= 0) {
                offscreen.restoreToCount(rtlSave)
            }
        }
    }

    fun release() {
        val bmp = ambientBitmap
        ambientBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }

    private fun drawSoftHalo(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
        peakAlpha: Float
    ) {
        if (!radius.isFinite() || radius <= 1f || color == Color.TRANSPARENT) return
        haloPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                withAlpha(color, peakAlpha),
                withAlpha(color, peakAlpha * 0.36f),
                withAlpha(color, 0f)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, haloPaint)
        haloPaint.shader = null
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val byte = if (alphaFraction.isFinite()) (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt() else 0
        return ColorUtils.setAlphaComponent(color, byte)
    }

    companion object {
        private const val TAG = "Hisn_Backdrop"
        private const val AMBIENT_SCALE = 0.35f
        private const val MAX_AMBIENT_PIXELS = 340_000L // ~1.36 MB max ARGB_8888
    }
}
