package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.accessibility.AccessibilityEvent
import com.drmohammed.antiporn.R
import timber.log.Timber

/**
 * عنصر View مخصص لرسم بطاقات الحماية المعتمة بالكامل (100% Opaque Privacy Shield)
 * والستار الاحترازي المؤقت في رسمة ذرّية واحدة مع إسكات أحداث إمكانية الوصول الذاتية.
 */
class BlurOverlayView(context: Context) : View(context) {

    private val regions = ArrayList<RectF>()
    private val curtainRegions = ArrayList<RectF>()
    private val screenLocation = IntArray(2)
    private val shieldPath = Path()

    @Volatile
    internal var compensateScreenOffset: Boolean = false

    @Volatile
    private var currentRenderSeq: Long = 0L

    @Volatile
    private var currentSceneGenerationId: Long = 0L

    @Volatile
    private var pendingDrawCommit: Boolean = false

    /**
     * Invoked inside [onDraw] once the current snapshot is actually submitted to the Canvas.
     * Coordinates are in screen space when [compensateScreenOffset] is active.
     */
    var onDrawCommitted: ((renderSeq: Long, sceneGenerationId: Long, drawnAtMs: Long, drawnRegions: List<RectF>) -> Unit)? = null

    private val density: Float = try {
        context.resources.displayMetrics.density
    } catch (_: Throwable) {
        1.0f
    }

    private val maxCornerRadius = ScreenBlurOverlayManager.DEFAULT_CORNER_RADIUS_DP * density
    private val minGlyphSizePx = ScreenBlurOverlayManager.MIN_GLYPH_BOX_DP * density

    internal val resolvedOpaqueFillColor: Int = resolveOpaqueThemeColor(
        context = context,
        fallbackColor = ScreenBlurOverlayManager.COLOR_OVERLAY_FILL
    )

    internal val resolvedOpaqueCurtainColor: Int = resolveOpaqueThemeColor(
        context = context,
        fallbackColor = ScreenBlurOverlayManager.COLOR_OVERLAY_GRADIENT_BOTTOM
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = resolvedOpaqueFillColor
    }

    private val curtainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = resolvedOpaqueCurtainColor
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
            Timber.tag(ScreenBlurOverlayManager.TAG).w("Overlay property setup ignored: %s", e.message)
        }
    }

    override fun sendAccessibilityEvent(eventType: Int) {
        // Silence self-triggered Accessibility events
    }

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent?) {
        // Silence self-triggered Accessibility events
    }

    fun updateRegions(newRegions: List<RectF>) {
        updateSnapshot(
            renderSeq = currentRenderSeq + 1L,
            sceneGenerationId = currentSceneGenerationId,
            boxRegions = newRegions,
            curtainRects = emptyList()
        )
    }

    /**
     * Atomically replaces both confirmed/candidate boxes and precautionary curtain rects
     * in a single view invalidation / [onDraw] pass (zero gap between curtain lift and boxes).
     */
    fun updateSnapshot(
        renderSeq: Long,
        sceneGenerationId: Long,
        boxRegions: List<RectF>,
        curtainRects: List<RectF>
    ) {
        currentRenderSeq = renderSeq
        currentSceneGenerationId = sceneGenerationId
        copyRectListInto(boxRegions, regions)
        copyRectListInto(curtainRects, curtainRegions)
        val hasAny = regions.isNotEmpty() || curtainRegions.isNotEmpty()
        commitSnapshotState(
            hasAny = hasAny,
            renderSeq = renderSeq,
            sceneGenerationId = sceneGenerationId,
            nowMs = safeElapsedMs(),
            setPendingDrawCommit = { pendingDrawCommit = it },
            setVisibleAndInvalidate = { visible ->
                try {
                    visibility = if (visible) VISIBLE else GONE
                    invalidate()
                } catch (e: Throwable) {
                    Timber.tag(ScreenBlurOverlayManager.TAG).w("Overlay property setup ignored: %s", e.message)
                }
            },
            onDrawCommitted = onDrawCommitted
        )
    }

    fun clearRegions() {
        regions.clear()
        curtainRegions.clear()
        pendingDrawCommit = false
        try {
            visibility = GONE
            invalidate()
        } catch (e: Throwable) {
            Timber.tag(ScreenBlurOverlayManager.TAG).w("Overlay property setup ignored: %s", e.message)
        }
    }

    fun getRegionsSnapshot(): List<RectF> = copyRectList(regions)

    fun getCurtainRegionsSnapshot(): List<RectF> = copyRectList(curtainRegions)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (regions.isEmpty() && curtainRegions.isEmpty()) {
            if (pendingDrawCommit) {
                pendingDrawCommit = false
                notifyDrawCommitted(emptyList())
            }
            return
        }

        var savedCount = -1
        if (compensateScreenOffset) {
            getLocationOnScreen(screenLocation)
            if (screenLocation[0] != 0 || screenLocation[1] != 0) {
                savedCount = canvas.save()
                canvas.translate(-screenLocation[0].toFloat(), -screenLocation[1].toFloat())
            }
        }
        try {
            for (rect in curtainRegions) {
                drawOpaqueShieldRect(canvas, rect, curtainPaint, drawMotif = false)
            }
            for (rect in regions) {
                drawOpaqueShieldRect(canvas, rect, fillPaint, drawMotif = true)
            }
        } finally {
            if (savedCount >= 0) {
                canvas.restoreToCount(savedCount)
            }
        }

        if (pendingDrawCommit) {
            pendingDrawCommit = false
            val drawn = ArrayList<RectF>(regions.size + curtainRegions.size)
            for (r in curtainRegions) drawn.add(cloneRect(r))
            for (r in regions) drawn.add(cloneRect(r))
            notifyDrawCommitted(drawn)
        }
    }

    private fun drawOpaqueShieldRect(
        canvas: Canvas,
        rect: RectF,
        paint: Paint,
        drawMotif: Boolean
    ) {
        val w = rect.width()
        val h = rect.height()
        if (w <= 0f || h <= 0f) return

        // Enforce 100% solid opaque fill across the ENTIRE target rectangle (corners included).
        paint.shader = null
        paint.alpha = 255
        canvas.drawRect(rect, paint)

        val radius = minOf(maxCornerRadius, minOf(w, h) * 0.22f)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        if (drawMotif && w >= minGlyphSizePx && h >= minGlyphSizePx) {
            drawCenteredShieldMotif(canvas, rect, w, h)
        }
    }

    private fun notifyDrawCommitted(drawnRegions: List<RectF>) {
        val listener = onDrawCommitted ?: return
        listener.invoke(currentRenderSeq, currentSceneGenerationId, safeElapsedMs(), drawnRegions)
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

    companion object {
        internal const val OPAQUE_ALPHA_MASK: Int = 0xFF000000.toInt()

        internal fun safeElapsedMs(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        internal fun commitSnapshotState(
            hasAny: Boolean,
            renderSeq: Long,
            sceneGenerationId: Long,
            nowMs: Long,
            setPendingDrawCommit: (Boolean) -> Unit,
            setVisibleAndInvalidate: (Boolean) -> Unit,
            onDrawCommitted: ((renderSeq: Long, sceneGenerationId: Long, drawnAtMs: Long, drawnRegions: List<RectF>) -> Unit)?
        ) {
            if (!hasAny) {
                setPendingDrawCommit(false)
                setVisibleAndInvalidate(false)
                onDrawCommitted?.invoke(renderSeq, sceneGenerationId, nowMs, emptyList())
            } else {
                setPendingDrawCommit(true)
                setVisibleAndInvalidate(true)
            }
        }

        internal fun isFullyOpaqueColor(argb: Int): Boolean = ((argb ushr 24) and 0xFF) == 0xFF

        internal fun forceOpaque(argb: Int): Int = argb or OPAQUE_ALPHA_MASK

        internal fun resolveOpaqueThemeColor(context: Context, fallbackColor: Int): Int {
            val attrs = intArrayOf(
                com.google.android.material.R.attr.colorSurfaceContainerHighest,
                R.attr.colorHeroSurface
            )
            return try {
                val tv = TypedValue()
                val theme = context.theme
                for (attr in attrs) {
                    if (theme != null && theme.resolveAttribute(attr, tv, true) && tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                        return forceOpaque(tv.data)
                    }
                }
                forceOpaque(fallbackColor)
            } catch (_: Throwable) {
                forceOpaque(fallbackColor)
            }
        }

        private fun cloneRect(src: RectF): RectF = RectF().apply {
            left = src.left
            top = src.top
            right = src.right
            bottom = src.bottom
        }

        private fun copyRectList(src: List<RectF>): List<RectF> = src.map { cloneRect(it) }

        private fun copyRectListInto(src: List<RectF>, dst: ArrayList<RectF>) {
            while (dst.size < src.size) {
                dst.add(RectF())
            }
            while (dst.size > src.size) {
                dst.removeAt(dst.size - 1)
            }
            for (i in src.indices) {
                val s = src[i]
                val d = dst[i]
                d.left = s.left
                d.top = s.top
                d.right = s.right
                d.bottom = s.bottom
            }
        }
    }
}
