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
 * Offscreen downscaled (`0.35x`, memory-capped) modern ambient aura & soft-blur renderer
 * for [HisnGeometricBackdropDrawable]. Guards against OOM and ensures reusable
 * paint state cleanup on every exit path.
 */
internal class HisnBackdropAmbientRenderer {

    @Volatile
    private var ambientBitmap: Bitmap? = null

    fun getBitmap(): Bitmap? = ambientBitmap?.takeUnless { it.isRecycled }

    fun swapBitmap(next: Bitmap?) {
        val prev = ambientBitmap
        ambientBitmap = next
        if (prev != null && prev !== next && !prev.isRecycled) {
            prev.recycle()
        }
    }

    /**
     * Thread-safe offscreen ambient aura & soft-blur rasterizer.
     * Allocates local paint objects and returns a freshly rendered [Bitmap] (or `null` on invalid
     * dimensions / extreme aspect ratios / OOM) so callers can run it off the Main thread.
     */
    fun renderOffscreen(
        fullW: Int,
        fullH: Int,
        themeId: PlusThemeId,
        isRtl: Boolean,
        includeBlurGeometry: Boolean,
        density: Float,
        primaryColor: Int,
        primaryContainerColor: Int,
        secondaryColor: Int,
        outlineColor: Int,
        goldColor: Int,
        fillPath: Path,
        primaryPath: Path,
        secondaryPath: Path,
        accentPath: Path
    ): Bitmap? {
        if (fullW <= 0 || fullH <= 0) return null
        val safeDensity = if (density.isFinite()) density.coerceIn(1f, 8f) else 2f

        val rawW = (fullW * AMBIENT_SCALE).roundToInt().coerceAtLeast(1)
        val rawH = (fullH * AMBIENT_SCALE).roundToInt().coerceAtLeast(1)
        val pixelCount = rawW.toLong() * rawH.toLong()
        val capFactor = if (pixelCount > MAX_AMBIENT_PIXELS) {
            sqrt(MAX_AMBIENT_PIXELS.toDouble() / pixelCount.toDouble()).toFloat()
        } else {
            1f
        }
        var bmpW = (rawW * capFactor).roundToInt().coerceAtLeast(1)
        var bmpH = (rawH * capFactor).roundToInt().coerceAtLeast(1)
        if (bmpW > MAX_AMBIENT_DIM || bmpH > MAX_AMBIENT_DIM) {
            val dimScale = MAX_AMBIENT_DIM.toFloat() / max(bmpW, bmpH).toFloat()
            bmpW = (bmpW * dimScale).roundToInt().coerceAtLeast(1)
            bmpH = (bmpH * dimScale).roundToInt().coerceAtLeast(1)
        }
        if (bmpW.toLong() * bmpH.toLong() > MAX_AMBIENT_PIXELS) {
            if (bmpW >= bmpH) {
                bmpW = (MAX_AMBIENT_PIXELS / bmpH.toLong()).toInt().coerceAtLeast(1)
            } else {
                bmpH = (MAX_AMBIENT_PIXELS / bmpW.toLong()).toInt().coerceAtLeast(1)
            }
        }
        if (bmpW > MAX_AMBIENT_DIM || bmpH > MAX_AMBIENT_DIM) return null

        val bitmap = try {
            Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Timber.tag(TAG).w(e, "OOM creating ambient bitmap ${bmpW}x${bmpH}; falling back to vector paths")
            return null
        } catch (e: IllegalArgumentException) {
            Timber.tag(TAG).w(e, "Invalid ambient bitmap dimensions ${bmpW}x${bmpH}")
            return null
        }

        val scaleX = bmpW.toFloat() / fullW.toFloat()
        val scaleY = bmpH.toFloat() / fullH.toFloat()
        val bw = bmpW.toFloat()
        val bh = bmpH.toFloat()

        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val blurFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val blurStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        var completed = false
        var offscreen: Canvas? = null
        var rtlSave = -1
        try {
            val canvas = Canvas(bitmap)
            offscreen = canvas
            rtlSave = if (isRtl) {
                canvas.save().also { canvas.scale(-1f, 1f, bw * 0.5f, bh * 0.5f) }
            } else {
                -1
            }

            val haloAccent = when (themeId) {
                PlusThemeId.DEFAULT_EMERALD,
                PlusThemeId.WARM_PARCHMENT -> goldColor
                PlusThemeId.DEEP_SAPPHIRE -> secondaryColor
                PlusThemeId.MIDNIGHT_AMOLED -> primaryColor
                PlusThemeId.MINIMAL_SLATE -> outlineColor
            }
            val baseDim = max(bw, bh)
            val containerWash = if (Color.alpha(primaryContainerColor) > 0) primaryContainerColor else primaryColor

            // Modern soft mesh-like aura balanced around header, edges, and above floating nav.
            drawSoftHalo(haloPaint, canvas, bw * 0.86f, bh * 0.12f, baseDim * 0.44f, primaryColor, 0.72f)
            drawSoftHalo(haloPaint, canvas, bw * 0.14f, bh * 0.18f, baseDim * 0.36f, containerWash, 0.62f)
            drawSoftHalo(haloPaint, canvas, bw * 0.08f, bh * 0.52f, baseDim * 0.30f, secondaryColor, 0.42f)
            drawSoftHalo(haloPaint, canvas, bw * 0.92f, bh * 0.58f, baseDim * 0.30f, containerWash, 0.40f)
            drawSoftHalo(haloPaint, canvas, bw * 0.18f, bh * 0.82f, baseDim * 0.40f, primaryColor, 0.64f)
            drawSoftHalo(haloPaint, canvas, bw * 0.84f, bh * 0.84f, baseDim * 0.32f, haloAccent, 0.46f)

            if (includeBlurGeometry) {
                val rawBlur = (6.5f * safeDensity) * scaleX
                val blurRadius = if (rawBlur.isFinite()) rawBlur.coerceIn(2f, 20f) else 2f
                val rawStroke = (2.8f * safeDensity) * scaleX

                blurFillPaint.maskFilter = BlurMaskFilter(blurRadius * 1.15f, BlurMaskFilter.Blur.NORMAL)
                blurStrokePaint.maskFilter = BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)
                blurStrokePaint.strokeWidth = if (rawStroke.isFinite()) rawStroke.coerceAtLeast(1.3f) else 1.3f

                val fillBaseColor = if (themeId == PlusThemeId.MINIMAL_SLATE) outlineColor else primaryColor
                val secondaryStrokeBaseColor = if (themeId == PlusThemeId.MINIMAL_SLATE) outlineColor else secondaryColor

                val pathSave = canvas.save()
                try {
                    canvas.scale(scaleX, scaleY)
                    if (Color.alpha(fillBaseColor) > 0) {
                        blurFillPaint.color = withAlpha(fillBaseColor, 0.34f)
                        canvas.drawPath(fillPath, blurFillPaint)
                    }
                    if (Color.alpha(primaryColor) > 0) {
                        blurStrokePaint.color = withAlpha(primaryColor, 0.78f)
                        canvas.drawPath(primaryPath, blurStrokePaint)
                    }
                    if (Color.alpha(secondaryStrokeBaseColor) > 0) {
                        blurStrokePaint.color = withAlpha(secondaryStrokeBaseColor, 0.58f)
                        canvas.drawPath(secondaryPath, blurStrokePaint)
                    }
                    if (Color.alpha(haloAccent) > 0) {
                        blurStrokePaint.color = withAlpha(haloAccent, 0.55f)
                        canvas.drawPath(accentPath, blurStrokePaint)
                    }
                } finally {
                    canvas.restoreToCount(pathSave)
                }
            }
            completed = true
            return bitmap
        } catch (e: OutOfMemoryError) {
            Timber.tag(TAG).w(e, "OOM rendering ambient bitmap ${bmpW}x${bmpH}; falling back to vector paths")
            return null
        } finally {
            blurFillPaint.maskFilter = null
            blurStrokePaint.maskFilter = null
            haloPaint.shader = null
            if (rtlSave >= 0) {
                offscreen?.restoreToCount(rtlSave)
            }
            if (!completed && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    fun release() {
        swapBitmap(null)
    }

    private fun drawSoftHalo(
        haloPaint: Paint,
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
        peakAlpha: Float
    ) {
        if (!radius.isFinite() || radius <= 1f || Color.alpha(color) == 0) return
        haloPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                withAlpha(color, peakAlpha),
                withAlpha(color, peakAlpha * 0.38f),
                withAlpha(color, 0f)
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, haloPaint)
        haloPaint.shader = null
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val srcAlpha = Color.alpha(color)
        if (srcAlpha == 0 || !alphaFraction.isFinite()) return Color.TRANSPARENT
        val outAlpha = (srcAlpha * alphaFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(color, outAlpha)
    }

    companion object {
        private const val TAG = "Hisn_Backdrop"
        private const val AMBIENT_SCALE = 0.35f
        private const val MAX_AMBIENT_PIXELS = 340_000L // ~1.36 MB max ARGB_8888
        private const val MAX_AMBIENT_DIM = 2_048
    }
}
