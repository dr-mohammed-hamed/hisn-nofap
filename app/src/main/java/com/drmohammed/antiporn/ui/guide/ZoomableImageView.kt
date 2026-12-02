package com.drmohammed.antiporn.ui.guide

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
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * Fullscreen-friendly ImageView supporting pinch-to-zoom, double-tap zoom,
 * bounded single-finger panning, rotation-safe zoom preservation, and ViewPager2 swipe-conflict prevention.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private val imageRect = RectF()

    private var baseScale = 1.0f
    private var currentScale = MIN_SCALE

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (drawable == null) return false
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
                if (currentScale > ZOOM_THRESHOLD) {
                    resetZoom()
                } else {
                    val factor = DOUBLE_TAP_SCALE / currentScale
                    currentScale = DOUBLE_TAP_SCALE
                    drawMatrix.postScale(factor, factor, e.x, e.y)
                    clampTranslation()
                    imageMatrix = drawMatrix
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        configureBaseMatrix()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        configureBaseMatrix()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val d = drawable
        if (d != null && oldw > 0 && oldh > 0 && currentScale > ZOOM_THRESHOLD) {
            preserveZoomOnResize(d, oldw, oldh)
        } else {
            configureBaseMatrix()
        }
    }

    fun resetZoom() {
        configureBaseMatrix()
    }

    private fun preserveZoomOnResize(d: Drawable, oldw: Int, oldh: Int) {
        val drawableWidth = d.intrinsicWidth.toFloat()
        val drawableHeight = d.intrinsicHeight.toFloat()
        if (drawableWidth <= 0f || drawableHeight <= 0f) {
            configureBaseMatrix()
            return
        }

        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) {
            configureBaseMatrix()
            return
        }

        // Capture the normalized image coordinate currently at the center of the old viewport
        imageRect.set(0f, 0f, drawableWidth, drawableHeight)
        drawMatrix.mapRect(imageRect)
        val oldCenterX = oldw / 2f
        val oldCenterY = oldh / 2f
        val normX = if (imageRect.width() > 0f) (oldCenterX - imageRect.left) / imageRect.width() else 0.5f
        val normY = if (imageRect.height() > 0f) (oldCenterY - imageRect.top) / imageRect.height() else 0.5f

        val savedScale = currentScale
        baseScale = min(viewWidth / drawableWidth, viewHeight / drawableHeight)
        val totalScale = baseScale * savedScale

        drawMatrix.reset()
        drawMatrix.postScale(totalScale, totalScale)

        val newCenterX = paddingLeft + viewWidth / 2f
        val newCenterY = paddingTop + viewHeight / 2f
        val dx = newCenterX - (drawableWidth * totalScale * normX)
        val dy = newCenterY - (drawableHeight * totalScale * normY)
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
        imageMatrix = drawMatrix
    }

    private fun clampTranslation() {
        val d = drawable ?: return
        val drawableWidth = d.intrinsicWidth.toFloat()
        val drawableHeight = d.intrinsicHeight.toFloat()
        if (drawableWidth <= 0f || drawableHeight <= 0f) return

        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
        val viewHeight = (height - paddingTop - paddingBottom).toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        imageRect.set(0f, 0f, drawableWidth, drawableHeight)
        drawMatrix.mapRect(imageRect)

        val deltaX = when {
            imageRect.width() <= viewWidth -> {
                paddingLeft + (viewWidth - imageRect.width()) / 2f - imageRect.left
            }
            imageRect.left > paddingLeft -> paddingLeft - imageRect.left
            imageRect.right < paddingLeft + viewWidth -> (paddingLeft + viewWidth) - imageRect.right
            else -> 0f
        }

        val deltaY = when {
            imageRect.height() <= viewHeight -> {
                paddingTop + (viewHeight - imageRect.height()) / 2f - imageRect.top
            }
            imageRect.top > paddingTop -> paddingTop - imageRect.top
            imageRect.bottom < paddingTop + viewHeight -> (paddingTop + viewHeight) - imageRect.bottom
            else -> 0f
        }

        if (deltaX != 0f || deltaY != 0f) {
            drawMatrix.postTranslate(deltaX, deltaY)
            drawMatrix.mapRect(imageRect)
        }
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)

        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                lastTouchY = event.y
                if (currentScale > ZOOM_THRESHOLD) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (event.pointerCount == 1 && currentScale > ZOOM_THRESHOLD) {
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex >= 0) {
                        val x = event.getX(pointerIndex)
                        val y = event.getY(pointerIndex)
                        val dx = x - lastTouchX
                        val dy = y - lastTouchY
                        lastTouchX = x
                        lastTouchY = y

                        val viewWidth = (width - paddingLeft - paddingRight).toFloat()
                        val atLeftEdge = dx > 0f && imageRect.left >= paddingLeft - EDGE_EPSILON_PX
                        val atRightEdge = dx < 0f && imageRect.right <= paddingLeft + viewWidth + EDGE_EPSILON_PX
                        val cannotPanHorizontally = imageRect.width() <= viewWidth || atLeftEdge || atRightEdge

                        drawMatrix.postTranslate(dx, dy)
                        clampTranslation()
                        imageMatrix = drawMatrix

                        parent?.requestDisallowInterceptTouchEvent(!cannotPanHorizontally)
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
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

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        return true
    }

    private companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 3.5f
        const val DOUBLE_TAP_SCALE = 2.2f
        const val ZOOM_THRESHOLD = 1.02f
        const val EDGE_EPSILON_PX = 1f
    }
}
