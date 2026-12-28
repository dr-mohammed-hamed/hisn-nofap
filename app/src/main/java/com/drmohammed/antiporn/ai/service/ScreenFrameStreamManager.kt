package com.drmohammed.antiporn.ai.service

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import com.drmohammed.antiporn.ai.core.pipeline.FrameDifferencer
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Manages the screen capture pipeline:
 * - Initializes ImageReader with physical/virtual display parity
 * - Creates VirtualDisplay from MediaProjection
 * - Enforces Level-0 Frame Differencing to drop identical static frames
 * - Computes real-time screen capture FPS
 * - Provides strict synchronized teardown to prevent native ImageReader crashes.
 */
class ScreenFrameStreamManager(
    private val context: Context,
    private val frameDifferencer: FrameDifferencer = FrameDifferencer(),
    private val onFrameAcquired: (image: Image, width: Int, height: Int) -> Unit,
    private val onStaticFrameDetected: () -> Unit = {},
    private val onHardSceneCutDetected: () -> Unit = {},
    private val onSceneChangeRatio: (Float) -> Unit = {},
    private val onDisplayMetadataChanged: (displayId: Int, rotation: Int) -> Unit = { _, _ -> }
) {
    private val streamLock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private val isProcessingFrame = AtomicBoolean(false)

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isStopping: Boolean = false
        private set

    @Volatile
    var currentFps: Float = 0f
        private set

    @Volatile
    var currentDisplayId: Int = Display.DEFAULT_DISPLAY
        private set

    @Volatile
    var currentRotation: Int = 0
        private set

    fun setVisibleMasks(masks: List<FrameDifferencer.NormalizedMaskRect>) {
        frameDifferencer.setVisibleMasks(masks)
    }

    private var frameCounter: Int = 0
    private var fpsTimerStart: Long = 0L

    private var currentMediaProjection: MediaProjection? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var currentVirtualWidth: Int = 0
    private var currentVirtualHeight: Int = 0

    fun start(mediaProjection: MediaProjection) {
        val (realWidth, realHeight, changedMetadata) = queryPhysicalScreenBounds()
        val (width, height) = computeVirtualDimensions(realWidth, realHeight)
        val listenerToRegister: DisplayManager.DisplayListener
        val handlerForListener: Handler

        synchronized(streamLock) {
            val thread = HandlerThread("AiProjectionWorker", android.os.Process.THREAD_PRIORITY_BACKGROUND)
            thread.start()
            backgroundThread = thread
            val handler = Handler(thread.looper)
            backgroundHandler = handler

            currentMediaProjection = mediaProjection
            isRunning = true
            isStopping = false
            isProcessingFrame.set(false)
            frameCounter = 0
            fpsTimerStart = 0L

            setupVirtualDisplayLocked(mediaProjection, width, height, realWidth, realHeight, handler)

            // تسجيل مستمع لتغير اتجاه الشاشة (دوران الشاشة بين Portrait و Landscape)
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        val h = synchronized(streamLock) { backgroundHandler }
                        h?.post {
                            recreateVirtualDisplayIfNeeded()
                        }
                    }
                }
            }
            displayListener = listener
            listenerToRegister = listener
            handlerForListener = handler
        }

        changedMetadata?.let { (displayId, rotation) ->
            onDisplayMetadataChanged(displayId, rotation)
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        try {
            dm?.registerDisplayListener(listenerToRegister, handlerForListener)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not register DisplayListener")
        }
    }

    private fun queryPhysicalScreenBounds(): Triple<Int, Int, Pair<Int, Int>?> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        var changedMetadata: Pair<Int, Int>? = null
        try {
            @Suppress("DEPRECATION")
            val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                runCatching { context.display }.getOrNull() ?: wm?.defaultDisplay
            } else {
                wm?.defaultDisplay
            }
            if (display != null) {
                val newDisplayId = display.displayId
                val newRotation = display.rotation
                if (newDisplayId != currentDisplayId || newRotation != currentRotation) {
                    currentDisplayId = newDisplayId
                    currentRotation = newRotation
                    changedMetadata = newDisplayId to newRotation
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed reading display metadata")
        }
        val (w, h) = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
        } else if (wm != null) {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealMetrics(dm)
            Pair(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
        } else {
            val dm = context.resources.displayMetrics
            Pair(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
        }
        return Triple(w, h, changedMetadata)
    }

    private fun computeVirtualDimensions(realWidth: Int, realHeight: Int): Pair<Int, Int> {
        val isPortrait = realHeight >= realWidth
        val shortEdge = 416.coerceAtMost(minOf(realWidth, realHeight))
        return if (isPortrait) {
            val w = shortEdge
            val h = ((realHeight.toFloat() * w) / realWidth).roundToInt().coerceAtLeast(1)
            Pair(w, h)
        } else {
            val h = shortEdge
            val w = ((realWidth.toFloat() * h) / realHeight).roundToInt().coerceAtLeast(1)
            Pair(w, h)
        }
    }

    private fun recreateVirtualDisplayIfNeeded() {
        val (realWidth, realHeight, changedMetadata) = queryPhysicalScreenBounds()
        changedMetadata?.let { (displayId, rotation) ->
            onDisplayMetadataChanged(displayId, rotation)
        }

        var hardCutDetected = false
        synchronized(streamLock) {
            if (!isRunning || isStopping) return
            val mp = currentMediaProjection ?: return
            val (newWidth, newHeight) = computeVirtualDimensions(realWidth, realHeight)
            if (newWidth == currentVirtualWidth && newHeight == currentVirtualHeight) return

            Timber.tag(TAG).i(
                "Reconfiguring VirtualDisplay on orientation change: %dx%d -> %dx%d",
                currentVirtualWidth, currentVirtualHeight, newWidth, newHeight
            )
            val handler = backgroundHandler ?: return

            val vd = virtualDisplay
            if (vd == null) {
                setupVirtualDisplayLocked(mp, newWidth, newHeight, realWidth, realHeight, handler)
                return
            }

            try {
                val density = context.resources.displayMetrics.densityDpi
                val newReader = createConfiguredImageReader(newWidth, newHeight, handler)

                try {
                    vd.resize(newWidth, newHeight, density)
                    vd.setSurface(newReader.surface)
                } catch (e: Exception) {
                    try {
                        newReader.setOnImageAvailableListener(null, null)
                        newReader.close()
                    } catch (_: Exception) {}
                    throw e
                }

                val oldReader = imageReader
                imageReader = newReader
                try {
                    oldReader?.setOnImageAvailableListener(null, null)
                    oldReader?.close()
                } catch (_: Exception) {}

                currentVirtualWidth = newWidth
                currentVirtualHeight = newHeight
                frameDifferencer.reset()
                hardCutDetected = true
                Timber.tag(TAG).i("VirtualDisplay resized successfully: %dx%d, density=%d", newWidth, newHeight, density)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to resize VirtualDisplay on orientation change")
            }
        }
        if (hardCutDetected) {
            onHardSceneCutDetected()
        }
    }

    private fun createConfiguredImageReader(
        width: Int,
        height: Int,
        handler: Handler
    ): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ imageReaderInstance ->
            if (!isRunning || isStopping) {
                try { imageReaderInstance.acquireLatestImage()?.close() } catch (e: Exception) { Timber.tag(TAG).d(e, "Non-critical cleanup") }
                return@setOnImageAvailableListener
            }

            // Drop Latest Backpressure valve
            if (!isProcessingFrame.compareAndSet(false, true)) {
                try { imageReaderInstance.acquireLatestImage()?.close() } catch (e: Exception) { Timber.tag(TAG).d(e, "Dropped frame cleanup") }
                return@setOnImageAvailableListener
            }

            val image = try {
                imageReaderInstance.acquireLatestImage()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "acquireLatestImage failed")
                null
            }

            if (image == null) {
                isProcessingFrame.set(false)
                return@setOnImageAvailableListener
            }

            try {
                trackFps()

                val planes = image.planes
                if (planes.isEmpty()) {
                    return@setOnImageAvailableListener
                }
                val plane = planes[0]
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                if (!frameDifferencer.hasScreenChanged(
                        rawBuffer = plane.buffer,
                        width = width,
                        height = height,
                        rowStride = rowStride,
                        pixelStride = pixelStride
                    )) {
                    onStaticFrameDetected()
                    return@setOnImageAvailableListener
                }

                onSceneChangeRatio(frameDifferencer.lastChangeRatio)

                if (frameDifferencer.lastHardCutDetected) {
                    onHardSceneCutDetected()
                }

                onFrameAcquired(image, width, height)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error in frame stream processing")
            } finally {
                image.close()
                isProcessingFrame.set(false)
            }
        }, handler)
        return reader
    }

    private fun setupVirtualDisplayLocked(
        mediaProjection: MediaProjection,
        width: Int,
        height: Int,
        realWidth: Int,
        realHeight: Int,
        handler: Handler
    ) {
        currentVirtualWidth = width
        currentVirtualHeight = height
        val density = context.resources.displayMetrics.densityDpi

        Timber.tag(TAG).i(
            "Setting up VirtualDisplay: physical=%dx%d, virtual=%dx%d, density=%d",
            realWidth, realHeight, width, height, density
        )

        val reader = createConfiguredImageReader(width, height, handler)
        imageReader = reader

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "ModestyAiVirtualDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun trackFps() {
        frameCounter++
        val now = SystemClock.elapsedRealtime()
        if (fpsTimerStart == 0L) {
            fpsTimerStart = now
        } else if (now - fpsTimerStart >= 1000L) {
            currentFps = (frameCounter * 1000f) / (now - fpsTimerStart)
            frameCounter = 0
            fpsTimerStart = now
        }
    }

    fun stop() {
        val listenerToUnregister: DisplayManager.DisplayListener?
        val readerToClose: ImageReader?
        val displayToRelease: VirtualDisplay?
        val worker: HandlerThread?
        val handler: Handler?

        synchronized(streamLock) {
            isRunning = false
            isStopping = true
            isProcessingFrame.set(false)
            currentFps = 0f

            listenerToUnregister = displayListener
            displayListener = null
            currentMediaProjection = null

            readerToClose = imageReader
            imageReader = null
            displayToRelease = virtualDisplay
            virtualDisplay = null

            worker = backgroundThread
            handler = backgroundHandler
            backgroundThread = null
            backgroundHandler = null
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        listenerToUnregister?.let {
            try { dm?.unregisterDisplayListener(it) } catch (_: Exception) {}
        }

        try { readerToClose?.setOnImageAvailableListener(null, null) } catch (e: Exception) { Timber.tag(TAG).d(e, "Non-critical detaching ImageReader listener") }
        try { displayToRelease?.release() } catch (e: Exception) { Timber.tag(TAG).e(e, "Error releasing virtualDisplay") }

        if (worker != null && worker.isAlive && handler != null) {
            val posted = handler.postAtFrontOfQueue {
                try {
                    readerToClose?.close()
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Error closing imageReader")
                }
                try { worker.quitSafely() } catch (e: Exception) { Timber.tag(TAG).d(e, "Non-critical quitting worker thread") }
            }
            if (!posted) {
                try { readerToClose?.close() } catch (e: Exception) { Timber.tag(TAG).e(e, "Error closing imageReader") }
                try { worker.quitSafely() } catch (e: Exception) { Timber.tag(TAG).d(e, "Non-critical quitting worker thread") }
            }
        } else {
            try { readerToClose?.close() } catch (e: Exception) { Timber.tag(TAG).e(e, "Error closing imageReader") }
        }
    }

    companion object {
        private const val TAG = "ScreenFrameStreamMgr"
    }
}
