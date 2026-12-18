package com.drmohammed.antiporn.ai.core.capture

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.os.Build
import androidx.annotation.RequiresApi
import timber.log.Timber
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Hardware-accelerated downscaler for Android 14+ (API 34+) Accessibility `ScreenshotResult`
 * [HardwareBuffer] frames.
 *
 * Renders the full-resolution `HARDWARE` buffer down to `(targetW, targetH)` (`<= maxDim`) on GPU
 * via a persistent, reusable [RenderNode] + [HardwareBuffer] + [HardwareBufferRenderer], then
 * copies only the small downscaled buffer to CPU `ARGB_8888` into the caller-provided pooled
 * target [Bitmap]. Falls back transparently to CPU `copy(ARGB_8888)` + [Canvas] scaling on
 * unsupported drivers or pre-API 34 environments.
 */
class HardwareBufferDownscaler : AutoCloseable {

    data class DownscaleOutput(
        val bitmap: Bitmap,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val usedGpuDownscale: Boolean
    )

    private val lock = Any()
    private var closed = false

    private var cachedWidth = 0
    private var cachedHeight = 0
    @SuppressLint("NewApi")
    private var renderNode: RenderNode? = null
    @SuppressLint("NewApi")
    private var outputHardwareBuffer: HardwareBuffer? = null
    @SuppressLint("NewApi")
    private var hardwareBufferRenderer: HardwareBufferRenderer? = null

    private val scalePaint by lazy {
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
        }
    }

    @Volatile
    private var gpuDownscaleDisabledAfterError = false

    @RequiresApi(Build.VERSION_CODES.Q)
    fun downscale(
        hwBuffer: HardwareBuffer?,
        colorSpace: ColorSpace?,
        maxDim: Int,
        acquireTargetBitmap: (targetW: Int, targetH: Int) -> Bitmap?
    ): DownscaleOutput? {
        if (maxDim <= 0) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (hwBuffer == null) return null
        if (synchronized(lock) { closed }) return null

        val srcWidth = hwBuffer.width
        val srcHeight = hwBuffer.height
        if (srcWidth <= 0 || srcHeight <= 0) return null

        val (targetW, targetH) = computeScaledDimensions(srcWidth, srcHeight, maxDim)
        if (targetW <= 0 || targetH <= 0) return null

        val srcHardwareBitmap = try {
            Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
        } catch (t: Throwable) {
            safeLogW("Bitmap.wrapHardwareBuffer failed: ${t.message}")
            null
        } ?: return null

        return try {
            if (!gpuDownscaleDisabledAfterError &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                val gpuBitmap = tryGpuDownscale(
                    srcHardwareBitmap = srcHardwareBitmap,
                    colorSpace = colorSpace,
                    targetW = targetW,
                    targetH = targetH,
                    acquireTargetBitmap = acquireTargetBitmap
                )
                if (gpuBitmap != null) {
                    return DownscaleOutput(
                        bitmap = gpuBitmap,
                        sourceWidth = srcWidth,
                        sourceHeight = srcHeight,
                        usedGpuDownscale = true
                    )
                }
            }

            val cpuBitmap = fallbackCpuDownscale(
                srcHardwareBitmap = srcHardwareBitmap,
                targetW = targetW,
                targetH = targetH,
                acquireTargetBitmap = acquireTargetBitmap
            ) ?: return null

            DownscaleOutput(
                bitmap = cpuBitmap,
                sourceWidth = srcWidth,
                sourceHeight = srcHeight,
                usedGpuDownscale = false
            )
        } finally {
            safeRecycle(srcHardwareBitmap)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun tryGpuDownscale(
        srcHardwareBitmap: Bitmap,
        colorSpace: ColorSpace?,
        targetW: Int,
        targetH: Int,
        acquireTargetBitmap: (targetW: Int, targetH: Int) -> Bitmap?
    ): Bitmap? {
        var renderedHwWrapper: Bitmap? = null
        var swSmallCopy: Bitmap? = null
        val renderFenceRef = AtomicReference<SyncFence?>(null)
        val timedOut = AtomicBoolean(false)
        return try {
            synchronized(lock) {
                if (closed) return null
                ensureGpuResourcesLocked(targetW, targetH)
                val node = renderNode ?: return null
                val renderer = hardwareBufferRenderer ?: return null
                val outBuffer = outputHardwareBuffer ?: return null

                node.setPosition(0, 0, targetW, targetH)
                val canvas = node.beginRecording(targetW, targetH)
                try {
                    val dstRect = RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())
                    canvas.drawBitmap(srcHardwareBitmap, null, dstRect, scalePaint)
                } finally {
                    node.endRecording()
                }

                val latch = CountDownLatch(1)
                val renderStatusRef = AtomicInteger(HardwareBufferRenderer.RenderResult.ERROR_UNKNOWN)
                val request = renderer.obtainRenderRequest()
                if (colorSpace != null) {
                    request.setColorSpace(colorSpace)
                }
                request.draw(DIRECT_EXECUTOR) { result ->
                    val fence = result.fence
                    renderStatusRef.set(result.status)
                    if (timedOut.get()) {
                        safeCloseFence(fence)
                    } else {
                        val previous = renderFenceRef.getAndSet(fence)
                        if (previous != null && previous !== fence) {
                            safeCloseFence(previous)
                        }
                        if (timedOut.get()) {
                            safeCloseFence(renderFenceRef.getAndSet(null))
                        }
                    }
                    latch.countDown()
                }

                val completed = latch.await(RENDER_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                val renderStatus = renderStatusRef.get()
                if (!completed || renderStatus != HardwareBufferRenderer.RenderResult.SUCCESS) {
                    timedOut.set(true)
                    safeCloseFence(renderFenceRef.getAndSet(null))
                    safeLogW("HardwareBufferRenderer draw did not succeed (completed=$completed, status=$renderStatus)")
                    return null
                }

                val fence = renderFenceRef.getAndSet(null)
                if (fence != null) {
                    try {
                        if (fence.isValid) {
                            val signaled = fence.await(Duration.ofMillis(RENDER_WAIT_TIMEOUT_MS))
                            if (!signaled) {
                                safeLogW("HardwareBufferRenderer SyncFence timed out")
                                return null
                            }
                        }
                    } finally {
                        safeCloseFence(fence)
                    }
                }

                if (closed) return null
                renderedHwWrapper = Bitmap.wrapHardwareBuffer(outBuffer, colorSpace) ?: return null
                swSmallCopy = renderedHwWrapper.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            }

            val cpuBitmap = swSmallCopy ?: return null
            val targetBitmap = acquireTargetBitmap(targetW, targetH) ?: return null
            if (targetBitmap.isRecycled) return null
            Canvas(targetBitmap).drawBitmap(cpuBitmap, 0f, 0f, scalePaint)
            targetBitmap
        } catch (t: Throwable) {
            gpuDownscaleDisabledAfterError = true
            safeLogW("GPU HardwareBuffer downscale failed; falling back to CPU: ${t.message}")
            releaseGpuResources()
            null
        } finally {
            timedOut.set(true)
            safeCloseFence(renderFenceRef.getAndSet(null))
            safeRecycle(swSmallCopy)
            safeRecycle(renderedHwWrapper)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun ensureGpuResourcesLocked(targetW: Int, targetH: Int) {
        val currentBuffer = outputHardwareBuffer
        val currentRenderer = hardwareBufferRenderer
        val needsRecreate = cachedWidth != targetW ||
            cachedHeight != targetH ||
            currentBuffer == null ||
            currentBuffer.isClosed ||
            currentRenderer == null ||
            currentRenderer.isClosed

        if (!needsRecreate) return

        releaseGpuResourcesLocked()

        val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        require(HardwareBuffer.isSupported(targetW, targetH, HardwareBuffer.RGBA_8888, 1, usage)) {
            "HardwareBuffer RGBA_8888 ${targetW}x${targetH} unsupported for GPU downscale"
        }

        val node = renderNode ?: RenderNode("HisnDownscaleNode").also { renderNode = it }
        val buffer = HardwareBuffer.create(targetW, targetH, HardwareBuffer.RGBA_8888, 1, usage)
        val renderer = try {
            HardwareBufferRenderer(buffer).apply {
                setContentRoot(node)
            }
        } catch (t: Throwable) {
            try {
                buffer.close()
            } catch (e: Exception) {
                safeLogW("Failed closing HardwareBuffer after renderer setup error: ${e.message}")
            }
            throw t
        }

        outputHardwareBuffer = buffer
        hardwareBufferRenderer = renderer
        cachedWidth = targetW
        cachedHeight = targetH
    }

    private fun fallbackCpuDownscale(
        srcHardwareBitmap: Bitmap,
        targetW: Int,
        targetH: Int,
        acquireTargetBitmap: (targetW: Int, targetH: Int) -> Bitmap?
    ): Bitmap? {
        val softwareCopy = try {
            srcHardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (t: Throwable) {
            safeLogW("Fallback hardwareBitmap.copy(ARGB_8888) failed: ${t.message}")
            null
        } ?: return null

        return try {
            val targetBitmap = acquireTargetBitmap(targetW, targetH) ?: return null
            if (targetBitmap.isRecycled) return null
            val dstRect = RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())
            Canvas(targetBitmap).drawBitmap(softwareCopy, null, dstRect, scalePaint)
            targetBitmap
        } finally {
            safeRecycle(softwareCopy)
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            releaseGpuResourcesLocked()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    renderNode?.discardDisplayList()
                } catch (e: Exception) {
                    safeLogW("Failed discarding RenderNode display list: ${e.message}")
                }
            }
            renderNode = null
        }
    }

    private fun releaseGpuResources() {
        synchronized(lock) {
            releaseGpuResourcesLocked()
        }
    }

    private fun releaseGpuResourcesLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                hardwareBufferRenderer?.close()
            } catch (e: Exception) {
                safeLogW("Failed closing HardwareBufferRenderer: ${e.message}")
            }
        }
        hardwareBufferRenderer = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                outputHardwareBuffer?.close()
            } catch (e: Exception) {
                safeLogW("Failed closing output HardwareBuffer: ${e.message}")
            }
        }
        outputHardwareBuffer = null
        cachedWidth = 0
        cachedHeight = 0
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun safeCloseFence(fence: SyncFence?) {
        if (fence == null) return
        try {
            fence.close()
        } catch (e: Exception) {
            safeLogW("Failed closing SyncFence: ${e.message}")
        }
    }

    private fun safeRecycle(bitmap: Bitmap?) {
        if (bitmap == null) return
        try {
            if (!bitmap.isRecycled) bitmap.recycle()
        } catch (e: Exception) {
            safeLogW("Failed recycling bitmap: ${e.message}")
        }
    }

    private fun safeLogW(msg: String) {
        try {
            Timber.tag(TAG).w(msg)
        } catch (_: RuntimeException) {
        } catch (_: LinkageError) {
        }
    }

    companion object {
        private const val TAG = "HardwareBufDownscaler"
        private const val RENDER_WAIT_TIMEOUT_MS = 500L
        private val DIRECT_EXECUTOR = Executor { command -> command.run() }

        internal fun computeScaledDimensions(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
            if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 0 to 0
            val scale = minOf(1.0f, maxDim.toFloat() / maxOf(srcW, srcH).toFloat())
            val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
            val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
            return targetW to targetH
        }
    }
}
