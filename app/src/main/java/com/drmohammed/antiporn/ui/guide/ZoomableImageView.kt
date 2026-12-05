package com.drmohammed.antiporn.ui.guide

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fullscreen-friendly ImageView supporting pinch-to-zoom, animated double-tap zoom,
 * inertial single-finger panning, rotation-safe zoom preservation, and directional
 * ViewPager2 swipe-conflict prevention.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private val imageRect = RectF()
    private val flingScroller = OverScroller(context)

    private var baseScale = 1.0f
    private var currentScale = MIN_SCALE

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastFlingX = 0
    private var lastFlingY = 0

    private var zoomAnimator: ValueAnimator? = null

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!flingScroller.computeScrollOffset()) return
            val currX = flingScroller.currX
            val currY = flingScroller.currY
            val dx = (currX - lastFlingX).toFloat()
            val dy = (currY - lastFlingY).toFloat()
            lastFlingX = currX
            lastFlingY = currY

            if (dx != 0f || dy != 0f) {
                drawMatrix.postTranslate(dx, dy)
                clampTranslation()
                imageMatrix = drawMatrix
            }
            if (!flingScroller.isFinished) {
                postOnAnimation(this)
            }
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (drawable == null || !detector.scaleFactor.isFinite() || detector.scaleFactor <= 0f) {
                    return false
                }
                cancelAnimations()
                val targetScale = (currentScale * detector.scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
                val factor = targetScale / currentScale
                if (factor == 1.0f) return true
                currentScale = targetScale
                drawMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                clampTranslation()
                imageMatrix = drawMatrix
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                performClick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (drawable == null || scaleDetector.isInProgress) return false
                val targetScale = if (isZoomed()) MIN_SCALE else DOUBLE_TAP_SCALE
                animateZoomTo(targetScale, e.x, e.y)
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (!isZoomed() || scaleDetector.isInProgress || drawable == null) return false
                startFling(velocityX, velocityY)
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    fun isZoomed(): Boolean = currentScale > ZOOM_THRESHOLD

    fun resetZoom() {
        cancelAnimations()
        configureBaseMatrix()
    }

    override fun setImageBitmap(bm: Bitmap?) {
        cancelAnimations()
        super.setImageBitmap(bm)
        configureBaseMatrix()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        cancelAnimations()
        super.setImageDrawable(drawable)
        configureBaseMatrix()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelAnimations()
        val d = drawable
        if (d != null && oldw > 0 && oldh > 0 && isZoomed()) {
            preserveZoomOnResize(d, oldw, oldh)
        } else {
            configureBaseMatrix()
        }
    }

    override fun onDetachedFromWindow() {
        cancelAnimations()
        super.onDetachedFromWindow()
    }

    private fun cancelAnimations() {
        zoomAnimator?.cancel()
        zoomAnimator = null
        removeCallbacks(flingRunnable)
        if (!flingScroller.isFinished) {
            flingScroller.forceFinished(true)
        }
    }

    private fun animateZoomTo(targetScale: Float, focusX: Float, focusY: Float) {
        cancelAnimations()
        val startScale = currentScale
        if (startScale == targetScale) return

        zoomAnimator = ValueAnimator.ofFloat(startScale, targetScale).apply {
            duration = DOUBLE_TAP_ANIM_DURATION_MS
            interpolator = DecelerateInterpolator()
            var cancelled = false
            addUpdateListener { animator ->
                val animatedScale = animator.animatedValue as? Float ?: return@addUpdateListener
                val factor = animatedScale / currentScale
                if (factor != 1.0f) {
                    currentScale = animatedScale
                    drawMatrix.postScale(factor, factor, focusX, focusY)
                    clampTranslation()
                    imageMatrix = drawMatrix
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    if (targetScale <= MIN_SCALE) {
                        configureBaseMatrix()
                    } else {
                        currentScale = targetScale
                        clampTranslation()
                        imageMatrix = drawMatrix
                    }
                }
            })
            start()
        }
    }

    private fun startFling(velocityX: Float, velocityY: Float) {
        if (!updateImageRect()) return
        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val maxDx = (paddingLeft - imageRect.left).coerceAtLeast(0f).roundToInt()
        val minDx = ((paddingLeft + viewWidth) - imageRect.right).coerceAtMost(0f).roundToInt()
        val maxDy = (paddingTop - imageRect.top).coerceAtLeast(0f).roundToInt()
        val minDy = ((paddingTop + viewHeight) - imageRect.bottom).coerceAtMost(0f).roundToInt()
        if (minDx >= maxDx && minDy >= maxDy) return

        removeCallbacks(flingRunnable)
        lastFlingX = 0
        lastFlingY = 0
        flingScroller.forceFinished(true)
        flingScroller.fling(
            0, 0,
            velocityX.roundToInt(), velocityY.roundToInt(),
            minDx, maxDx, minDy, maxDy
        )
        postOnAnimation(flingRunnable)
    }

    private fun preserveZoomOnResize(d: Drawable, oldw: Int, oldh: Int) {
        val drawableWidth = d.intrinsicWidth.toFloat()
        val drawableHeight = d.intrinsicHeight.toFloat()
        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (drawableWidth <= 0f || drawableHeight <= 0f || viewWidth <= 0f || viewHeight <= 0f) {
            configureBaseMatrix()
            return
        }

        imageRect.set(0f, 0f, drawableWidth, drawableHeight)
        drawMatrix.mapRect(imageRect)
        val normX = if (imageRect.width() > 0f) ((oldw / 2f) - imageRect.left) / imageRect.width() else 0.5f
        val normY = if (imageRect.height() > 0f) ((oldh / 2f) - imageRect.top) / imageRect.height() else 0.5f

        val savedScale = currentScale
        baseScale = min(viewWidth / drawableWidth, viewHeight / drawableHeight)
        val totalScale = baseScale * savedScale

        drawMatrix.reset()
        drawMatrix.postScale(totalScale, totalScale)
        val dx = (paddingLeft + viewWidth / 2f) - (drawableWidth * totalScale * normX)
        val dy = (paddingTop + viewHeight / 2f) - (drawableHeight * totalScale * normY)
        drawMatrix.postTranslate(dx, dy)

        clampTranslation()
        imageMatrix = drawMatrix
    }

    private fun configureBaseMatrix() {
        currentScale = MIN_SCALE
        drawMatrix.reset()

        val d = drawable
        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (d == null || viewWidth <= 0f || viewHeight <= 0f) {
            imageMatrix = drawMatrix
            return
        }

        val drawableWidth = d.intrinsicWidth.toFloat()
        val drawableHeight = d.intrinsicHeight.toFloat()
        if (drawableWidth <= 0f || drawableHeight <= 0f) {
            imageMatrix = drawMatrix
            return
        }

        baseScale = min(viewWidth / drawableWidth, viewHeight / drawableHeight)
        val dx = paddingLeft + (viewWidth - drawableWidth * baseScale) / 2f
        val dy = paddingTop + (viewHeight - drawableHeight * baseScale) / 2f
        drawMatrix.postScale(baseScale, baseScale)
        drawMatrix.postTranslate(dx, dy)
        updateImageRect()
        imageMatrix = drawMatrix
    }

    private fun updateImageRect(): Boolean {
        val d = drawable ?: return false
        val drawableWidth = d.intrinsicWidth.toFloat()
        val drawableHeight = d.intrinsicHeight.toFloat()
        if (drawableWidth <= 0f || drawableHeight <= 0f) return false
        imageRect.set(0f, 0f, drawableWidth, drawableHeight)
        drawMatrix.mapRect(imageRect)
        return true
    }

    private fun clampTranslation() {
        if (!updateImageRect()) return
        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val deltaX = when {
            imageRect.width() <= viewWidth -> paddingLeft + (viewWidth - imageRect.width()) / 2f - imageRect.left
            imageRect.left > paddingLeft -> paddingLeft - imageRect.left
            imageRect.right < paddingLeft + viewWidth -> (paddingLeft + viewWidth) - imageRect.right
            else -> 0f
        }
        val deltaY = when {
            imageRect.height() <= viewHeight -> paddingTop + (viewHeight - imageRect.height()) / 2f - imageRect.top
            imageRect.top > paddingTop -> paddingTop - imageRect.top
            imageRect.bottom < paddingTop + viewHeight -> (paddingTop + viewHeight) - imageRect.bottom
            else -> 0f
        }

        if (deltaX != 0f || deltaY != 0f) {
            drawMatrix.postTranslate(deltaX, deltaY)
            updateImageRect()
        }
    }

    override fun performClick(): Boolean = super.performClick()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelAnimations()
        }

        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                lastTouchY = event.y
                if (isZoomed()) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelAnimations()
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (event.pointerCount == 1 && isZoomed()) {
                    handleSingleFingerPan(event)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> handlePointerUp(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun handleSingleFingerPan(event: MotionEvent) {
        val pointerIndex = event.findPointerIndex(activePointerId)
        if (pointerIndex < 0) return
        val x = event.getX(pointerIndex)
        val y = event.getY(pointerIndex)
        val dx = x - lastTouchX
        val dy = y - lastTouchY
        lastTouchX = x
        lastTouchY = y

        if (!updateImageRect()) return
        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val releaseToParent = GuideZoomMath.shouldReleaseTouchToParent(
            dx = dx,
            dy = dy,
            imageLeft = imageRect.left,
            imageRight = imageRect.right,
            contentLeft = paddingLeft.toFloat(),
            contentWidth = viewWidth,
            edgeEpsilonPx = EDGE_EPSILON_PX
        )
        drawMatrix.postTranslate(dx, dy)
        clampTranslation()
        imageMatrix = drawMatrix
        parent?.requestDisallowInterceptTouchEvent(!releaseToParent)
    }

    private fun handlePointerUp(event: MotionEvent) {
        val pointerIndex = event.actionIndex
        val pointerId = event.getPointerId(pointerIndex)
        if (pointerId == activePointerId) {
            val newIndex = if (pointerIndex == 0) 1 else 0
            if (newIndex < event.pointerCount) {
                activePointerId = event.getPointerId(newIndex)
                lastTouchX = event.getX(newIndex)
                lastTouchY = event.getY(newIndex)
            } else {
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        } else {
            val activeIdx = event.findPointerIndex(activePointerId)
            if (activeIdx >= 0) {
                lastTouchX = event.getX(activeIdx)
                lastTouchY = event.getY(activeIdx)
            }
        }
    }

    private companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 3.5f
        const val DOUBLE_TAP_SCALE = 2.2f
        const val ZOOM_THRESHOLD = 1.02f
        const val EDGE_EPSILON_PX = 1f
        const val DOUBLE_TAP_ANIM_DURATION_MS = 200L
    }
}
