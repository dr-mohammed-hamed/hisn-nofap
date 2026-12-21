package com.drmohammed.antiporn.ui.guide

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Lifecycle-safe, zero-dependency animated guide renderer.
 *
 * - API 28+: Uses hardware-accelerated [ImageDecoder] + [AnimatedImageDrawable].
 * - API 24–27: Uses [Movie] wrapped in a lightweight [Animatable] drawable.
 * - Decodes off the main thread and automatically stops/clears drawables on detach to prevent leaks.
 */
class AnimatedGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private var scope: CoroutineScope? = null
    private var loadJob: Job? = null
    private var currentSource: GuideMediaSource? = null
    private var isStarted: Boolean = false
    private var hasFailedCurrentSource: Boolean = false
    private var reducedMotionCached: Boolean = false
    private var onLoadFailedListener: (() -> Unit)? = null

    fun setOnLoadFailedListener(listener: (() -> Unit)?) {
        onLoadFailedListener = listener
    }

    fun setMediaSource(source: GuideMediaSource) {
        if (currentSource == source && drawable != null) {
            startAnimation()
            return
        }
        currentSource = source
        hasFailedCurrentSource = false
        loadJob?.cancel()
        stopDrawable(drawable)
        setImageDrawable(null)

        val activeScope = ensureScope()
        val appCtx = context.applicationContext ?: context
        loadJob = activeScope.launch {
            val (decoded, reducedMotion) = withContext(Dispatchers.IO) {
                decodeDrawableSafely(appCtx, source) to isReducedMotionEnabled(appCtx)
            }
            if (currentSource != source) return@launch
            reducedMotionCached = reducedMotion
            if (decoded != null) {
                hasFailedCurrentSource = false
                setImageDrawable(decoded)
                if (isAttachedToWindowCompat() && isStarted && !reducedMotion) {
                    startDrawable(decoded)
                }
            } else {
                hasFailedCurrentSource = true
                onLoadFailedListener?.invoke()
            }
        }
    }

    fun startAnimation() {
        isStarted = true
        if (!isAttachedToWindowCompat()) return
        val current = drawable ?: return
        if (!reducedMotionCached) {
            startDrawable(current)
        }
    }

    fun stopAnimation() {
        isStarted = false
        stopDrawable(drawable)
    }

    fun release() {
        loadJob?.cancel()
        loadJob = null
        scope?.cancel()
        scope = null
        stopAnimation()
        setImageDrawable(null)
        currentSource = null
        hasFailedCurrentSource = false
        onLoadFailedListener = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureScope()
        val pendingSource = currentSource
        if (pendingSource != null && drawable == null && !hasFailedCurrentSource && loadJob?.isActive != true) {
            setMediaSource(pendingSource)
        } else if (isStarted && !reducedMotionCached) {
            startDrawable(drawable)
        }
    }

    override fun onDetachedFromWindow() {
        stopDrawable(drawable)
        setImageDrawable(null)
        loadJob?.cancel()
        loadJob = null
        scope?.cancel()
        scope = null
        super.onDetachedFromWindow()
    }

    private fun ensureScope(): CoroutineScope {
        val existing = scope
        if (existing != null) return existing
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }
    }

    private fun isAttachedToWindowCompat(): Boolean = isAttachedToWindow

    @androidx.annotation.WorkerThread
    private fun decodeDrawableSafely(ctx: Context, source: GuideMediaSource): Drawable? {
        return try {
            when (source) {
                is GuideMediaSource.RawRes -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val imgSource = android.graphics.ImageDecoder.createSource(ctx.resources, source.resId)
                        android.graphics.ImageDecoder.decodeDrawable(imgSource).apply {
                            if (this is AnimatedImageDrawable) {
                                repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                            }
                        }
                    } else {
                        decodeLegacyMovieDrawable(ctx, source.resId)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed decoding animated guide media: %s", source)
            null
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).e(oom, "OOM decoding animated guide media: %s", source)
            null
        }
    }

    @androidx.annotation.WorkerThread
    @Suppress("DEPRECATION")
    private fun decodeLegacyMovieDrawable(ctx: Context, resId: Int): Drawable? {
        val movie = ctx.resources.openRawResource(resId).use { stream ->
            Movie.decodeStream(stream)
        }
        return if (movie != null && movie.width() > 0 && movie.height() > 0) {
            MovieDrawable(movie)
        } else {
            ctx.resources.openRawResource(resId).use { fallbackStream ->
                Drawable.createFromStream(fallbackStream, null)
            }
        }
    }

    private fun startDrawable(target: Drawable?) {
        when (target) {
            is Animatable -> if (!target.isRunning) target.start()
        }
    }

    private fun stopDrawable(target: Drawable?) {
        when (target) {
            is Animatable -> if (target.isRunning) target.stop()
        }
    }

    private fun isReducedMotionEnabled(ctx: Context): Boolean {
        val scale = try {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading ANIMATOR_DURATION_SCALE")
            1.0f
        }
        return scale <= 0f
    }

    @Suppress("DEPRECATION")
    private class MovieDrawable(private val movie: Movie) : Drawable(), Animatable, Runnable {
        private var running = false
        private var startTimeMs = 0L
        private val durationMs = movie.duration().takeIf { it > 0 } ?: 1000

        override fun getIntrinsicWidth(): Int = movie.width()
        override fun getIntrinsicHeight(): Int = movie.height()

        override fun draw(canvas: Canvas) {
            val bounds = bounds
            if (bounds.width() <= 0 || bounds.height() <= 0) return

            val now = SystemClock.uptimeMillis()
            if (startTimeMs == 0L) startTimeMs = now
            val relTime = if (running) ((now - startTimeMs) % durationMs).toInt() else 0
            movie.setTime(relTime)

            val mw = movie.width().coerceAtLeast(1)
            val mh = movie.height().coerceAtLeast(1)
            val scale = minOf(bounds.width().toFloat() / mw, bounds.height().toFloat() / mh)
            val dx = bounds.left + (bounds.width() - mw * scale) / 2f
            val dy = bounds.top + (bounds.height() - mh * scale) / 2f

            canvas.save()
            canvas.translate(dx, dy)
            canvas.scale(scale, scale)
            movie.draw(canvas, 0f, 0f)
            canvas.restore()
        }

        override fun run() {
            if (!running) return
            invalidateSelf()
            scheduleSelf(this, SystemClock.uptimeMillis() + FRAME_INTERVAL_MS)
        }

        override fun start() {
            if (running) return
            running = true
            startTimeMs = SystemClock.uptimeMillis()
            scheduleSelf(this, startTimeMs)
        }

        override fun stop() {
            if (!running) return
            running = false
            unscheduleSelf(this)
        }

        override fun isRunning(): Boolean = running
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val TAG = "AnimatedGuideView"
        private const val FRAME_INTERVAL_MS = 50L // 20 fps
    }
}
