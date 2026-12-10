package com.drmohammed.antiporn.analytics.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.model.DailyTotalPoint
import com.google.android.material.color.MaterialColors

/**
 * Lightweight Material 3 7-day vertical rounded-bar chart with dashed average line
 * and tap-to-select day interaction (RTL-aware).
 */
class WeeklyBarChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onDaySelected: ((index: Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val cornerRadiusPx = 8f * density
    private val barRect = RectF()
    private val columnBounds = mutableListOf<Pair<Float, Float>>()

    private val primaryColor = MaterialColors.getColor(
        this,
        androidx.appcompat.R.attr.colorPrimary,
        ContextCompat.getColor(context, R.color.md_theme_light_primary)
    )
    private val mutedBarColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSurfaceVariant,
        ContextCompat.getColor(context, R.color.md_theme_light_surfaceVariant)
    )
    private val labelColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurfaceVariant,
        ContextCompat.getColor(context, R.color.md_theme_light_onSurfaceVariant)
    )
    private val selectedLabelColor = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOnSurface,
        ContextCompat.getColor(context, R.color.md_theme_light_onSurface)
    )

    private val selectedBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = primaryColor
    }

    private val unselectedBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = mutedBarColor
    }

    private val avgLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ColorUtils.setAlphaComponent(primaryColor, 150)
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11f * density
        color = labelColor
    }

    private val avgTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * density
        color = primaryColor
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var points: List<DailyTotalPoint> = emptyList()
    private var selectedIndex: Int = -1
    private var weeklyAverageMillis: Long = 0L
    private var avgLabelText: String = ""
    private var pendingTapIndex: Int = -1

    fun setData(
        points: List<DailyTotalPoint>,
        selectedIndex: Int,
        weeklyAverageMillis: Long,
        avgLabel: String
    ) {
        this.points = points
        this.selectedIndex = selectedIndex.coerceIn(-1, points.lastIndex)
        this.weeklyAverageMillis = weeklyAverageMillis
        this.avgLabelText = avgLabel
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        columnBounds.clear()
        if (points.isEmpty()) return

        val padStart = paddingLeft + (12f * density)
        val padEnd = width - paddingRight - (12f * density)
        val padTop = paddingTop + (20f * density)
        val labelSpace = 26f * density
        val chartBottom = height - paddingBottom - labelSpace
        val chartHeight = (chartBottom - padTop).coerceAtLeast(1f)
        val availWidth = (padEnd - padStart).coerceAtLeast(1f)

        val maxVal = maxOf(
            points.maxOfOrNull { it.totalMillis } ?: 0L,
            weeklyAverageMillis,
            60_000L
        )

        val count = points.size
        val slotWidth = availWidth / count
        val barWidth = (slotWidth * 0.46f).coerceAtLeast(8f * density)
        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL

        for (i in points.indices) {
            val visualSlot = if (isRtl) (count - 1 - i) else i
            val slotLeft = padStart + visualSlot * slotWidth
            val slotRight = slotLeft + slotWidth
            columnBounds.add(slotLeft to slotRight)

            val cx = (slotLeft + slotRight) / 2f
            val point = points[i]
            val ratio = (point.totalMillis.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            val rawBarH = chartHeight * ratio
            val barH = if (point.totalMillis > 0L) maxOf(rawBarH, 4f * density) else 2f * density
            val top = chartBottom - barH
            barRect.set(cx - barWidth / 2f, top, cx + barWidth / 2f, chartBottom)

            val paint = if (i == selectedIndex) selectedBarPaint else unselectedBarPaint
            canvas.drawRoundRect(barRect, cornerRadiusPx, cornerRadiusPx, paint)

            labelPaint.color = if (i == selectedIndex) selectedLabelColor else labelColor
            labelPaint.typeface = if (i == selectedIndex) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            canvas.drawText(point.dayShortLabel, cx, chartBottom + (18f * density), labelPaint)
        }

        if (weeklyAverageMillis > 0L) {
            val avgRatio = (weeklyAverageMillis.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            val avgY = chartBottom - (chartHeight * avgRatio)
            canvas.drawLine(padStart, avgY, padEnd, avgY, avgLinePaint)
            if (avgLabelText.isNotBlank()) {
                avgTextPaint.textAlign = if (isRtl) Paint.Align.LEFT else Paint.Align.RIGHT
                val labelX = if (isRtl) padStart + (4f * density) else padEnd - (4f * density)
                canvas.drawText(avgLabelText, labelX, avgY - (4f * density), avgTextPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (points.isEmpty()) return super.onTouchEvent(event)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                pendingTapIndex = columnBounds.indexOfFirst { (l, r) -> event.x in l..r }
                return pendingTapIndex != -1
            }
            MotionEvent.ACTION_UP -> {
                val upIndex = columnBounds.indexOfFirst { (l, r) -> event.x in l..r }
                if (upIndex != -1 && upIndex == pendingTapIndex) {
                    selectedIndex = upIndex
                    invalidate()
                    performClick()
                    onDaySelected?.invoke(upIndex)
                    return true
                }
                pendingTapIndex = -1
            }
            MotionEvent.ACTION_CANCEL -> pendingTapIndex = -1
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
