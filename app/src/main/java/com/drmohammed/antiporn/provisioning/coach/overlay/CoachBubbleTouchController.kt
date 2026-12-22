package com.drmohammed.antiporn.provisioning.coach.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * Handles dragging, screen-bounds clamping, tap-vs-drag discrimination,
 * and smooth horizontal edge snapping for the floating coach overlay.
 */
class CoachBubbleTouchController(
    private val context: Context,
    private val windowManager: WindowManager
) {

    private val density = context.resources.displayMetrics.density
    private val dragThresholdPx = DRAG_THRESHOLD_DP * density
    private val edgeMarginPx = (EDGE_MARGIN_DP * density).toInt()

    private var snapAnimator: ValueAnimator? = null
    private var attachedView: View? = null
    private var activeParams: WindowManager.LayoutParams? = null

    var lastY: Int = (INITIAL_Y_DP * density).toInt()
        private set
    var snappedToEnd: Boolean = true
        private set

    fun resolveInitialX(viewWidth: Int): Int {
        val bounds = resolveUsableBounds()
        return if (snappedToEnd) {
            (bounds.maxX - viewWidth).coerceAtLeast(bounds.minX)
        } else {
            bounds.minX
        }
    }

    fun clampY(desiredY: Int, viewHeight: Int): Int {
        val bounds = resolveUsableBounds()
        val maxTop = (bounds.maxY - viewHeight).coerceAtLeast(bounds.minY)
        return desiredY.coerceIn(bounds.minY, maxTop)
    }

    fun clampAndApply(view: View, params: WindowManager.LayoutParams, snapHorizontally: Boolean) {
        val viewWidth = view.width.takeIf { it > 0 } ?: view.measuredWidth.coerceAtLeast(0)
        val viewHeight = view.height.takeIf { it > 0 } ?: view.measuredHeight.coerceAtLeast(0)
        val bounds = resolveUsableBounds()
        val maxX = (bounds.maxX - viewWidth).coerceAtLeast(bounds.minX)
        params.x = if (snapHorizontally) {
            if (snappedToEnd) maxX else bounds.minX
        } else {
            params.x.coerceIn(bounds.minX, maxX)
        }
        params.y = clampY(params.y, viewHeight)
        lastY = params.y
        updateLayoutSafely(view, params)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach(
        touchHandle: View,
        targetView: View,
        params: WindowManager.LayoutParams,
        snapOnRelease: Boolean,
        onInteraction: () -> Unit,
        onTap: (() -> Unit)? = null
    ) {
        detach()
        attachedView = targetView
        activeParams = params

        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false

        touchHandle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSnapAnimator()
                    onInteraction()
                    startX = params.x
                    startY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchStartX
                    val dy = event.rawY - touchStartY
                    if (!isDragging && (abs(dx) > dragThresholdPx || abs(dy) > dragThresholdPx)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val bounds = resolveUsableBounds()
                        val viewW = targetView.width.takeIf { it > 0 } ?: targetView.measuredWidth
                        val viewH = targetView.height.takeIf { it > 0 } ?: targetView.measuredHeight
                        val maxX = (bounds.maxX - viewW).coerceAtLeast(bounds.minX)
                        val maxY = (bounds.maxY - viewH).coerceAtLeast(bounds.minY)
                        params.x = (startX + dx.toInt()).coerceIn(bounds.minX, maxX)
                        params.y = (startY + dy.toInt()).coerceIn(bounds.minY, maxY)
                        lastY = params.y
                        updateLayoutSafely(targetView, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        v.performClick()
                        onTap?.invoke()
                    } else if (snapOnRelease) {
                        animateSnapToEdge(targetView, params)
                    } else {
                        updateSnappedSide(targetView, params)
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (isDragging && snapOnRelease) {
                        animateSnapToEdge(targetView, params)
                    }
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    fun detach() {
        cancelSnapAnimator()
        attachedView = null
        activeParams = null
    }

    private fun animateSnapToEdge(view: View, params: WindowManager.LayoutParams) {
        val bounds = resolveUsableBounds()
        val viewW = view.width.takeIf { it > 0 } ?: view.measuredWidth
        val maxX = (bounds.maxX - viewW).coerceAtLeast(bounds.minX)
        val center = params.x + viewW / 2
        val midScreen = (bounds.minX + bounds.maxX) / 2
        snappedToEnd = center >= midScreen
        val targetX = if (snappedToEnd) maxX else bounds.minX
        val fromX = params.x
        if (fromX == targetX) return

        cancelSnapAnimator()
        snapAnimator = ValueAnimator.ofInt(fromX, targetX).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val value = animator.animatedValue as? Int ?: return@addUpdateListener
                params.x = value
                updateLayoutSafely(view, params)
            }
            start()
        }
    }

    private fun updateSnappedSide(view: View, params: WindowManager.LayoutParams) {
        val bounds = resolveUsableBounds()
        val viewW = view.width.takeIf { it > 0 } ?: view.measuredWidth
        val center = params.x + viewW / 2
        snappedToEnd = center >= (bounds.minX + bounds.maxX) / 2
    }

    private fun cancelSnapAnimator() {
        snapAnimator?.cancel()
        snapAnimator = null
    }

    private fun updateLayoutSafely(view: View, params: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow) return
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { timber.log.Timber.tag(TAG).w(it, "Failed updating coach overlay layout") }
    }

    private fun resolveUsableBounds(): UsableBounds {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val width = metrics.bounds.width()
            val height = metrics.bounds.height()
            return UsableBounds(
                minX = insets.left + edgeMarginPx,
                maxX = (width - insets.right - edgeMarginPx).coerceAtLeast(insets.left + edgeMarginPx),
                minY = insets.top + edgeMarginPx,
                maxY = (height - insets.bottom - edgeMarginPx).coerceAtLeast(insets.top + edgeMarginPx)
            )
        }
        val dm = context.resources.displayMetrics
        val statusBarPx = (STATUS_BAR_FALLBACK_DP * density).toInt()
        val navBarPx = (NAV_BAR_FALLBACK_DP * density).toInt()
        return UsableBounds(
            minX = edgeMarginPx,
            maxX = (dm.widthPixels - edgeMarginPx).coerceAtLeast(edgeMarginPx),
            minY = statusBarPx + edgeMarginPx,
            maxY = (dm.heightPixels - navBarPx - edgeMarginPx).coerceAtLeast(statusBarPx + edgeMarginPx)
        )
    }

    private data class UsableBounds(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    )

    companion object {
        private const val TAG = "Hisn_CoachTouch"
        private const val DRAG_THRESHOLD_DP = 10f
        private const val EDGE_MARGIN_DP = 8f
        private const val INITIAL_Y_DP = 160f
        private const val SNAP_DURATION_MS = 220L
        private const val STATUS_BAR_FALLBACK_DP = 28f
        private const val NAV_BAR_FALLBACK_DP = 48f
    }
}
