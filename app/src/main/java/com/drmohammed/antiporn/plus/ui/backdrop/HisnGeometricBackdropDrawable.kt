package com.drmohammed.antiporn.plus.ui.backdrop

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight hybrid geometric backdrop renderer for Hisn Plus themes (API 24–36 safe).
 *
 * Delegates vector path construction to [HisnBackdropGeometryBuilder] and optional downscaled
 * soft-blur ambient rendering to [HisnBackdropAmbientRenderer], keeping zero allocations in [draw].
 */
class HisnGeometricBackdropDrawable : Drawable() {

    private var themeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD
    private var styleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR
    private var isNight: Boolean = false
    private var isRtl: Boolean = false
    private var isWaqfaMode: Boolean = false

    private var primaryColor: Int = Color.TRANSPARENT
    private var secondaryColor: Int = Color.TRANSPARENT
    private var surfaceColor: Int = Color.TRANSPARENT
    private var outlineColor: Int = Color.TRANSPARENT
    private var goldColor: Int = Color.TRANSPARENT
    private var density: Float = 2f

    private var veilMultiplier: Float = 1f
    private var masterAlpha: Int = 255

    private var isDirty: Boolean = true
    private var lastPreparedWidth: Int = 0
    private var lastPreparedHeight: Int = 0

    private val ambientRenderer = HisnBackdropAmbientRenderer()
    private val ambientDestRect = Rect()

    private val primaryPath = Path()
    private val secondaryPath = Path()
    private val accentPath = Path()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val primaryStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val secondaryStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val topSafeZonePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val centerSafeZonePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * Updates rendering parameters and returns `true` when any visual input changed.
     */
    fun updateConfig(
        themeId: PlusThemeId,
        styleId: PlusBackdropStyleId,
        isNight: Boolean,
        isRtl: Boolean,
        isWaqfaMode: Boolean,
        primaryColor: Int,
        secondaryColor: Int,
        surfaceColor: Int,
        outlineColor: Int,
        goldColor: Int,
        density: Float
    ): Boolean {
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 2f
        val changed =
            this.themeId != themeId ||
                this.styleId != styleId ||
                this.isNight != isNight ||
                this.isRtl != isRtl ||
                this.isWaqfaMode != isWaqfaMode ||
                this.primaryColor != primaryColor ||
                this.secondaryColor != secondaryColor ||
                this.surfaceColor != surfaceColor ||
                this.outlineColor != outlineColor ||
                this.goldColor != goldColor ||
                this.density != safeDensity

        if (!changed) return false

        this.themeId = themeId
        this.styleId = styleId
        this.isNight = isNight
        this.isRtl = isRtl
        this.isWaqfaMode = isWaqfaMode
        this.primaryColor = primaryColor
        this.secondaryColor = secondaryColor
        this.surfaceColor = surfaceColor
        this.outlineColor = outlineColor
        this.goldColor = goldColor
        this.density = safeDensity
        this.isDirty = true

        if (styleId == PlusBackdropStyleId.OFF) {
            ambientRenderer.release()
        }
        invalidateSelf()
        return true
    }

    fun getVeilMultiplier(): Float = veilMultiplier

    fun setVeilMultiplier(multiplier: Float) {
        if (!multiplier.isFinite()) return
        val clamped = multiplier.coerceIn(0f, 1f)
        if (abs(clamped - veilMultiplier) > 0.002f) {
            veilMultiplier = clamped
            invalidateSelf()
        }
    }

    fun release() {
        ambientRenderer.release()
        isDirty = true
    }

    override fun draw(canvas: Canvas) {
        if (styleId == PlusBackdropStyleId.OFF) return
        val w = bounds.width()
        val h = bounds.height()
        if (w <= 0 || h <= 0) return

        val effectiveVeil = veilMultiplier * (masterAlpha / 255f)
        if (effectiveVeil <= 0.002f) return

        ensurePrepared(w, h)

        val saveCount = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.clipRect(0, 0, w, h)

        val isAmoledNight = themeId == PlusThemeId.MIDNIGHT_AMOLED && isNight
        val waqfaFactor = if (isWaqfaMode) 0.85f else 1f
        val themeFactor = when (themeId) {
            PlusThemeId.MINIMAL_SLATE -> 0.65f
            PlusThemeId.WARM_PARCHMENT -> 0.90f
            else -> 1.0f
        }
        val combinedFactor = effectiveVeil * waqfaFactor * themeFactor

        val ambient = ambientRenderer.getBitmap()
        if (styleId == PlusBackdropStyleId.SOFT_BLUR && !isAmoledNight && ambient != null) {
            val ambientAlpha = if (isNight) 0.085f else 0.075f
            bitmapPaint.alpha = alphaByte(ambientAlpha * combinedFactor)
            ambientDestRect.set(0, 0, w, h)
            canvas.drawBitmap(ambient, null, ambientDestRect, bitmapPaint)
        }

        val baseStrokeAlpha = when {
            isAmoledNight && styleId == PlusBackdropStyleId.SOFT_BLUR -> 0.062f
            isAmoledNight -> 0.075f
            styleId == PlusBackdropStyleId.SOFT_BLUR && isNight -> 0.072f
            styleId == PlusBackdropStyleId.SOFT_BLUR -> 0.055f
            isNight -> 0.100f
            else -> 0.090f
        }

        primaryStrokePaint.strokeWidth = dp(if (styleId == PlusBackdropStyleId.SHARP) 1.15f else 1.0f)
        secondaryStrokePaint.strokeWidth = dp(0.9f)
        accentStrokePaint.strokeWidth = dp(0.85f)

        primaryStrokePaint.color = withAlpha(primaryColor, baseStrokeAlpha * combinedFactor)
        secondaryStrokePaint.color = withAlpha(
            if (themeId == PlusThemeId.MINIMAL_SLATE) outlineColor else secondaryColor,
            baseStrokeAlpha * 0.78f * combinedFactor
        )
        accentStrokePaint.color = withAlpha(
            when (themeId) {
                PlusThemeId.DEFAULT_EMERALD,
                PlusThemeId.WARM_PARCHMENT -> goldColor
                PlusThemeId.MIDNIGHT_AMOLED -> primaryColor
                PlusThemeId.DEEP_SAPPHIRE -> secondaryColor
                PlusThemeId.MINIMAL_SLATE -> outlineColor
            },
            baseStrokeAlpha * 0.72f * combinedFactor
        )

        val geoSave = canvas.save()
        if (isRtl) {
            canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        }
        canvas.drawPath(secondaryPath, secondaryStrokePaint)
        canvas.drawPath(primaryPath, primaryStrokePaint)
        canvas.drawPath(accentPath, accentStrokePaint)
        canvas.restoreToCount(geoSave)

        // Safe-zone vignette mask keeps central reading column & top header calm.
        if (!isAmoledNight && surfaceColor != Color.TRANSPARENT) {
            val maskAlpha = if (isNight) 0.58f else 0.64f
            centerSafeZonePaint.alpha = alphaByte(maskAlpha * effectiveVeil)
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), centerSafeZonePaint)

            val topAlpha = if (isNight) 0.45f else 0.52f
            topSafeZonePaint.alpha = alphaByte(topAlpha * effectiveVeil)
            canvas.drawRect(0f, 0f, w.toFloat(), h * 0.20f, topSafeZonePaint)
        }

        canvas.restoreToCount(saveCount)
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (masterAlpha != clamped) {
            masterAlpha = clamped
            invalidateSelf()
        }
    }

    override fun getAlpha(): Int = masterAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bitmapPaint.colorFilter = colorFilter
        primaryStrokePaint.colorFilter = colorFilter
        secondaryStrokePaint.colorFilter = colorFilter
        accentStrokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Drawable API")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            if (bounds.width() != lastPreparedWidth || bounds.height() != lastPreparedHeight) {
                isDirty = true
            }
            invalidateSelf()
        }
    }

    private fun ensurePrepared(w: Int, h: Int) {
        if (!isDirty && w == lastPreparedWidth && h == lastPreparedHeight) return
        isDirty = false
        lastPreparedWidth = w
        lastPreparedHeight = h

        HisnBackdropGeometryBuilder.rebuildPaths(
            themeId = themeId,
            isNight = isNight,
            w = w.toFloat(),
            h = h.toFloat(),
            density = density,
            primaryPath = primaryPath,
            secondaryPath = secondaryPath,
            accentPath = accentPath
        )
        rebuildSafeZoneShaders(w.toFloat(), h.toFloat())

        val isAmoledNight = themeId == PlusThemeId.MIDNIGHT_AMOLED && isNight
        if (styleId == PlusBackdropStyleId.SOFT_BLUR && !isAmoledNight) {
            ambientRenderer.rebuild(
                fullW = w,
                fullH = h,
                themeId = themeId,
                isRtl = isRtl,
                density = density,
                primaryColor = primaryColor,
                secondaryColor = secondaryColor,
                outlineColor = outlineColor,
                goldColor = goldColor,
                primaryPath = primaryPath,
                secondaryPath = secondaryPath,
                accentPath = accentPath
            )
        } else {
            ambientRenderer.release()
        }
    }

    private fun rebuildSafeZoneShaders(w: Float, h: Float) {
        val opaqueSurface = withAlpha(surfaceColor, 1f)
        val transparentSurface = withAlpha(surfaceColor, 0f)

        topSafeZonePaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h * 0.20f,
            intArrayOf(opaqueSurface, withAlpha(surfaceColor, 0.5f), transparentSurface),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        val radius = max(w, h) * 0.58f
        centerSafeZonePaint.shader = RadialGradient(
            w * 0.5f,
            h * 0.44f,
            radius,
            intArrayOf(opaqueSurface, withAlpha(surfaceColor, 0.48f), transparentSurface),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun dp(value: Float): Float = value * density

    private fun alphaByte(fraction: Float): Int {
        if (!fraction.isFinite()) return 0
        return (fraction.coerceIn(0f, 1f) * 255f).roundToInt()
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int =
        ColorUtils.setAlphaComponent(color, alphaByte(alphaFraction))
}
