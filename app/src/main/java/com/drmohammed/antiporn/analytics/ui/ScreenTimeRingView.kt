package com.drmohammed.antiporn.analytics.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.drmohammed.antiporn.R
import com.google.android.material.color.MaterialColors

/**
 * Lightweight Material 3 270-degree open arc gauge displaying today's total screen time
 * with a smooth emerald -> amber -> coral gradient and 650ms animated progress.
 */
class ScreenTimeRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val strokePx = 14f * density
    private val arcRect = RectF()
    private val gradientMatrix = Matrix()

    private val trackColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceVariant,
        ContextCompat.getColor(context, R.color.md_theme_light_surfaceVariant)
    )
    private val primaryTextColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurface,
        ContextCompat.getColor(context, R.color.md_theme_light_onSurface)
    )
    private val secondaryTextColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurfaceVariant,
        ContextCompat.getColor(context, R.color.md_theme_light_onSurfaceVariant)
    )

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = trackColor
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryTextColor
        textAlign = Paint.Align.CENTER
        textSize = 28f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = secondaryTextColor
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
    }

    private var animatedProgress: Float = 0f
    private var displayValueText: String = ""
    private var displaySubtitleText: String = ""
    private var progressAnimator: ValueAnimator? = null
    private var lastGradientSize: Int = -1

    fun setProgressAnimated(targetProgress: Float, formattedTime: String, subtitle: String) {
        displayValueText = formattedTime
        displaySubtitleText = subtitle
        val clamped = targetProgress.coerceIn(0f, 1f)
        progressAnimator?.cancel()
        progressAnimator = ValueAnimator.ofFloat(animatedProgress, clamped).apply {
            duration = 650L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                animatedProgress = (anim.animatedValue as? Float) ?: clamped
                invalidate()
            }
            start()
        }
        contentDescription = "$formattedTime $subtitle"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = minOf(w - paddingLeft - paddingRight, h - paddingTop - paddingBottom).coerceAtLeast(1)
        val halfStroke = strokePx / 2f
        val left = (w - size) / 2f + halfStroke
        val top = (h - size) / 2f + halfStroke
        val right = left + size - strokePx
        val bottom = top + size - strokePx
        arcRect.set(left, top, right, bottom)

        if (lastGradientSize != size) {
            lastGradientSize = size
            val cx = arcRect.centerX()
            val cy = arcRect.centerY()
            val colors = intArrayOf(
                ContextCompat.getColor(context, R.color.status_green),
                ContextCompat.getColor(context, R.color.shield_amber_calm),
                ContextCompat.getColor(context, R.color.status_red),
                ContextCompat.getColor(context, R.color.status_red)
            )
            val positions = floatArrayOf(0.03f, 0.48f, 0.78f, 1f)
            val sweep = SweepGradient(cx, cy, colors, positions)
            gradientMatrix.reset()
            // Offset counter-clockwise into the 90-degree open bottom gap so the 1.0 -> 0.0
            // SweepGradient seam never paints the rounded green start cap red.
            gradientMatrix.setRotate(START_ANGLE - 12f, cx, cy)
            sweep.setLocalMatrix(gradientMatrix)
            progressPaint.shader = sweep
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (arcRect.width() <= 0f) return

        canvas.drawArc(arcRect, START_ANGLE, SWEEP_ANGLE, false, trackPaint)
        if (animatedProgress > 0.005f) {
            canvas.drawArc(arcRect, START_ANGLE, SWEEP_ANGLE * animatedProgress, false, progressPaint)
        }

        val cx = arcRect.centerX()
        val cy = arcRect.centerY()
        val valueY = cy - (valuePaint.ascent() + valuePaint.descent()) / 2f - (6f * density)
        canvas.drawText(displayValueText, cx, valueY, valuePaint)

        if (displaySubtitleText.isNotBlank()) {
            val subY = valueY + (24f * density)
            canvas.drawText(displaySubtitleText, cx, subY, subtitlePaint)
        }
    }

    override fun onDetachedFromWindow() {
        progressAnimator?.cancel()
        progressAnimator = null
        super.onDetachedFromWindow()
    }

    companion object {
        private const val START_ANGLE = 135f
        private const val SWEEP_ANGLE = 270f
    }
}
