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
import android.os.Handler
import android.os.Looper
import androidx.core.graphics.ColorUtils
import com.drmohammed.antiporn.plus.model.PlusBackdropStyleId
import com.drmohammed.antiporn.plus.model.PlusThemeId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight hybrid geometric backdrop renderer for Hisn Plus themes (API 24–36 safe).
 *
 * Combines a soft ambient aura, subtle tonal geometric [fillPath] facets, crisp multi-layer
 * architectural strokes, and a gentle center reading veil with zero allocations in [draw].
 */
class HisnGeometricBackdropDrawable : Drawable() {

    private var themeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD
    private var styleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR
    private var isNight: Boolean = false
    private var isRtl: Boolean = false
    private var isWaqfaMode: Boolean = false
    private var disableAmbientLayer: Boolean = false

    private var primaryColor: Int = Color.TRANSPARENT
    private var primaryContainerColor: Int = Color.TRANSPARENT
    private var secondaryColor: Int = Color.TRANSPARENT
    private var surfaceColor: Int = Color.TRANSPARENT
    private var outlineColor: Int = Color.TRANSPARENT
    private var goldColor: Int = Color.TRANSPARENT
    private var density: Float = 2f
    private var currentSpec: HisnBackdropStyleSpec =
        HisnBackdropStyleSpec.resolve(themeId, styleId, isNight, isWaqfaMode)

    private var veilMultiplier: Float = 1f
    private var masterAlpha: Int = 255

    private var isDirty: Boolean = true
    private var lastPreparedWidth: Int = 0
    private var lastPreparedHeight: Int = 0

    private val ambientRenderer = HisnBackdropAmbientRenderer()
    private val ambientRenderGeneration = AtomicLong(0L)
    private val ambientDestRect = Rect()

    private val fillPath = Path()
    private val primaryPath = Path()
    private val secondaryPath = Path()
    private val accentPath = Path()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val facetFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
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
        primaryContainerColor: Int,
        secondaryColor: Int,
        surfaceColor: Int,
        outlineColor: Int,
        goldColor: Int,
        density: Float,
        disableAmbientLayer: Boolean = false
    ): Boolean {
        val safeDensity = if (density.isFinite()) density.coerceIn(1f, 8f) else 2f
        val geometryChanged =
            this.themeId != themeId ||
                this.styleId != styleId ||
                this.isNight != isNight ||
                this.isRtl != isRtl ||
                this.primaryColor != primaryColor ||
                this.primaryContainerColor != primaryContainerColor ||
                this.secondaryColor != secondaryColor ||
                this.surfaceColor != surfaceColor ||
                this.outlineColor != outlineColor ||
                this.goldColor != goldColor ||
                this.density != safeDensity ||
                this.disableAmbientLayer != disableAmbientLayer
        val changed = geometryChanged || this.isWaqfaMode != isWaqfaMode

        if (!changed) return false

        this.themeId = themeId
        this.styleId = styleId
        this.isNight = isNight
        this.isRtl = isRtl
        this.isWaqfaMode = isWaqfaMode
        this.primaryColor = primaryColor
        this.primaryContainerColor = primaryContainerColor
        this.secondaryColor = secondaryColor
        this.surfaceColor = surfaceColor
        this.outlineColor = outlineColor
        this.goldColor = goldColor
        this.density = safeDensity
        this.disableAmbientLayer = disableAmbientLayer
        val resolvedSpec = HisnBackdropStyleSpec.resolve(themeId, styleId, isNight, isWaqfaMode)
        this.currentSpec = if (disableAmbientLayer && resolvedSpec.useAmbientLayer) {
            resolvedSpec.copy(useAmbientLayer = false, ambientAlpha = 0f)
        } else {
            resolvedSpec
        }
        if (geometryChanged) {
            this.isDirty = true
        }

        if (!currentSpec.useAmbientLayer) {
            ambientRenderGeneration.incrementAndGet()
            ambientRenderer.release()
        }
        invalidateSelf()
        return true
    }

    fun getVeilMultiplier(): Float = veilMultiplier

    fun setVeilMultiplier(multiplier: Float, invalidate: Boolean = true) {
        if (!multiplier.isFinite()) return
        val clamped = multiplier.coerceIn(0f, 1f)
        if (abs(clamped - veilMultiplier) > 0.002f) {
            veilMultiplier = clamped
            if (invalidate) {
                invalidateSelf()
            }
        }
    }

    fun release() {
        ambientRenderGeneration.incrementAndGet()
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

        val spec = currentSpec
        ensurePrepared(w, h, spec)

        val saveCount = canvas.save()
        try {
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.clipRect(0, 0, w, h)

            val ambient = ambientRenderer.getBitmap()
            if (spec.useAmbientLayer && ambient != null && spec.ambientAlpha > 0f) {
                bitmapPaint.alpha = alphaByte(spec.ambientAlpha * effectiveVeil)
                ambientDestRect.set(0, 0, w, h)
                canvas.drawBitmap(ambient, null, ambientDestRect, bitmapPaint)
            }

            val fillColor = if (themeId == PlusThemeId.MINIMAL_SLATE) outlineColor else primaryColor
            val secondaryStrokeColor = if (themeId == PlusThemeId.MINIMAL_SLATE) outlineColor else secondaryColor
            val accentStrokeColor = when (themeId) {
                PlusThemeId.DEFAULT_EMERALD,
                PlusThemeId.WARM_PARCHMENT -> goldColor
                PlusThemeId.MIDNIGHT_AMOLED -> primaryColor
                PlusThemeId.DEEP_SAPPHIRE -> secondaryColor
                PlusThemeId.MINIMAL_SLATE -> outlineColor
            }

            primaryStrokePaint.strokeWidth = dp(spec.primaryStrokeDp)
            secondaryStrokePaint.strokeWidth = dp(spec.secondaryStrokeDp)
            accentStrokePaint.strokeWidth = dp(spec.accentStrokeDp)

            val geoSave = canvas.save()
            try {
                if (isRtl) {
                    canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
                }
                if (spec.fillAlpha > 0f && Color.alpha(fillColor) > 0) {
                    facetFillPaint.color = withAlpha(fillColor, spec.fillAlpha * effectiveVeil)
                    canvas.drawPath(fillPath, facetFillPaint)
                }
                if (spec.secondaryStrokeAlpha > 0f && Color.alpha(secondaryStrokeColor) > 0) {
                    secondaryStrokePaint.color = withAlpha(secondaryStrokeColor, spec.secondaryStrokeAlpha * effectiveVeil)
                    canvas.drawPath(secondaryPath, secondaryStrokePaint)
                }
                if (spec.primaryStrokeAlpha > 0f && Color.alpha(primaryColor) > 0) {
                    primaryStrokePaint.color = withAlpha(primaryColor, spec.primaryStrokeAlpha * effectiveVeil)
                    canvas.drawPath(primaryPath, primaryStrokePaint)
                }
                if (spec.accentStrokeAlpha > 0f && Color.alpha(accentStrokeColor) > 0) {
                    accentStrokePaint.color = withAlpha(accentStrokeColor, spec.accentStrokeAlpha * effectiveVeil)
                    canvas.drawPath(accentPath, accentStrokePaint)
                }
            } finally {
                canvas.restoreToCount(geoSave)
            }

            // Gentle center & top safe-zone veils keep headers and core reading column calm without erasing edges.
            if (spec.useCenterVeil && Color.alpha(surfaceColor) > 0) {
                if (spec.centerVeilAlpha > 0f) {
                    centerSafeZonePaint.alpha = alphaByte(spec.centerVeilAlpha * effectiveVeil)
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), centerSafeZonePaint)
                }
                val topAlpha = if (isNight) 0.36f else 0.42f
                topSafeZonePaint.alpha = alphaByte(topAlpha * effectiveVeil)
                canvas.drawRect(0f, 0f, w.toFloat(), h * TOP_VEIL_HEIGHT_FRACTION, topSafeZonePaint)
            }
        } finally {
            canvas.restoreToCount(saveCount)
        }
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
        facetFillPaint.colorFilter = colorFilter
        primaryStrokePaint.colorFilter = colorFilter
        secondaryStrokePaint.colorFilter = colorFilter
        accentStrokePaint.colorFilter = colorFilter
        topSafeZonePaint.colorFilter = colorFilter
        centerSafeZonePaint.colorFilter = colorFilter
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

    private fun ensurePrepared(w: Int, h: Int, spec: HisnBackdropStyleSpec) {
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
            fillPath = fillPath,
            primaryPath = primaryPath,
            secondaryPath = secondaryPath,
            accentPath = accentPath
        )
        if (spec.useCenterVeil && Color.alpha(surfaceColor) > 0) {
            rebuildVeilShaders(w.toFloat(), h.toFloat())
        } else {
            topSafeZonePaint.shader = null
            centerSafeZonePaint.shader = null
        }

        if (spec.useAmbientLayer) {
            scheduleAmbientRender(w, h)
        } else {
            ambientRenderGeneration.incrementAndGet()
            ambientRenderer.release()
        }
    }

    private fun scheduleAmbientRender(w: Int, h: Int) {
        val generation = ambientRenderGeneration.incrementAndGet()
        val snapTheme = themeId
        val snapRtl = isRtl
        val snapIncludeBlur = styleId == PlusBackdropStyleId.SOFT_BLUR
        val snapDensity = density
        val snapPrimary = primaryColor
        val snapPrimaryContainer = primaryContainerColor
        val snapSecondary = secondaryColor
        val snapOutline = outlineColor
        val snapGold = goldColor
        val snapFill = Path(fillPath)
        val snapPrimaryPath = Path(primaryPath)
        val snapSecondaryPath = Path(secondaryPath)
        val snapAccentPath = Path(accentPath)

        ambientExecutor.execute {
            if (ambientRenderGeneration.get() != generation) return@execute
            val rendered = ambientRenderer.renderOffscreen(
                fullW = w,
                fullH = h,
                themeId = snapTheme,
                isRtl = snapRtl,
                includeBlurGeometry = snapIncludeBlur,
                density = snapDensity,
                primaryColor = snapPrimary,
                primaryContainerColor = snapPrimaryContainer,
                secondaryColor = snapSecondary,
                outlineColor = snapOutline,
                goldColor = snapGold,
                fillPath = snapFill,
                primaryPath = snapPrimaryPath,
                secondaryPath = snapSecondaryPath,
                accentPath = snapAccentPath
            ) ?: return@execute
            if (ambientRenderGeneration.get() != generation) {
                if (!rendered.isRecycled) rendered.recycle()
                return@execute
            }
            mainHandler.post {
                if (ambientRenderGeneration.get() != generation) {
                    if (!rendered.isRecycled) rendered.recycle()
                    return@post
                }
                ambientRenderer.swapBitmap(rendered)
                invalidateSelf()
            }
        }
    }

    private fun rebuildVeilShaders(w: Float, h: Float) {
        val opaqueSurface = withAlpha(surfaceColor, 1f)
        val transparentSurface = withAlpha(surfaceColor, 0f)
        val radius = max(w * 0.62f, h * 0.36f)
        topSafeZonePaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h * TOP_VEIL_HEIGHT_FRACTION,
            intArrayOf(opaqueSurface, withAlpha(surfaceColor, 0.45f), transparentSurface),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        centerSafeZonePaint.shader = RadialGradient(
            w * 0.5f,
            h * 0.48f,
            radius,
            intArrayOf(opaqueSurface, withAlpha(surfaceColor, 0.38f), transparentSurface),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun dp(value: Float): Float = value * density

    private fun alphaByte(fraction: Float): Int {
        if (!fraction.isFinite()) return 0
        return (fraction.coerceIn(0f, 1f) * 255f).roundToInt()
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val srcAlpha = Color.alpha(color)
        if (srcAlpha == 0 || !alphaFraction.isFinite()) return Color.TRANSPARENT
        val outAlpha = (srcAlpha * alphaFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(color, outAlpha)
    }

    companion object {
        private const val TOP_VEIL_HEIGHT_FRACTION = 0.16f
        private val mainHandler = Handler(Looper.getMainLooper())
        private val ambientExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "HisnBackdropAmbient").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}
