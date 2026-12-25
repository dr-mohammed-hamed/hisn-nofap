package com.drmohammed.antiporn.provisioning.coach.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Dedicated foreground service (`mediaProjection`) for on-demand single-shot
 * screenshots during Device Owner activation.
 *
 * Strictly calls [startForeground] with [ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION]
 * BEFORE calling [MediaProjectionManager.getMediaProjection] (Android 14+ requirement).
 *
 * Android 14+ compliance: Creates ONE [ImageReader] + ONE [VirtualDisplay] per projection
 * session and reuses them for all subsequent captures (calling `createVirtualDisplay` multiple
 * times throws `SecurityException` on Android 14/15/16). Zero-polling: no
 * [ImageReader.OnImageAvailableListener] is attached while idle.
 */
class CoachScreenCaptureService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureMutex = Mutex()
    private val displayLock = Any()
    private val threadLock = Any()
    @Volatile
    private var isDestroyedFlag = false
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    @Volatile
    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var imageReader: ImageReader? = null
    @Volatile
    private var captureWidth: Int = 0
    @Volatile
    private var captureHeight: Int = 0

    private val idleTimeoutRunnable = Runnable {
        Timber.tag(TAG).i("Idle timeout reached; stopping coach screen capture service")
        cleanupProjectionAndStop()
    }

    private fun stateStore(): ActivationCoachStateStore? =
        GlobalContext.getOrNull()?.getOrNull()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef = WeakReference(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promoteToForeground()) {
            cleanupProjectionAndStop()
            return START_NOT_STICKY
        }

        if (intent == null || intent.action == ACTION_STOP) {
            cleanupProjectionAndStop()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = extractParcelableIntent(intent, EXTRA_DATA)
        val captureImmediately = intent.getBooleanExtra(EXTRA_CAPTURE_IMMEDIATELY, false)

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            releaseProjection()
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            val projection = try {
                mgr?.getMediaProjection(resultCode, resultData)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to obtain MediaProjection")
                null
            }
            if (projection == null) {
                cleanupProjectionAndStop()
                return START_NOT_STICKY
            }
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projectionCallback !== this) return
                    Timber.tag(TAG).i("MediaProjection stopped by system or user")
                    cleanupProjectionAndStop()
                }
            }
            projection.registerCallback(cb, mainHandler)
            mediaProjection = projection
            projectionCallback = cb
            val displayReady = initializeVirtualDisplay(projection)
            if (!displayReady) {
                cleanupProjectionAndStop()
                return START_NOT_STICKY
            }
            stateStore()?.setMediaProjectionActive(true)
            resetIdleTimer()

            if (captureImmediately) {
                sendBroadcast(Intent(ACTION_CAPTURE_READY).setPackage(packageName))
            }
        } else if (mediaProjection == null) {
            cleanupProjectionAndStop()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        releaseProjection()
        quitCaptureThread()
        if (activeServiceRef?.get() === this) {
            activeServiceRef = null
        }
        stateStore()?.setMediaProjectionActive(false)
        super.onDestroy()
    }

    private fun initializeVirtualDisplay(projection: MediaProjection): Boolean = synchronized(displayLock) {
        if (virtualDisplay != null && imageReader != null) return true
        val (width, height, densityDpi) = resolveDisplayMetrics()
        if (width <= 0 || height <= 0) {
            Timber.tag(TAG).w("Invalid display metrics for VirtualDisplay: ${width}x${height}")
            return false
        }
        val handler = ensureCaptureHandler() ?: return false
        return try {
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val vd = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            if (vd == null) {
                runCatching { reader.close() }
                    .onFailure { Timber.tag(TAG).w(it, "Failed closing unused ImageReader") }
                false
            } else {
                imageReader = reader
                virtualDisplay = vd
                captureWidth = width
                captureHeight = height
                true
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed creating single-session VirtualDisplay")
            releaseVirtualDisplayAndReader()
            false
        }
    }

    suspend fun captureSingleFrame(timeoutMs: Long = DEFAULT_CAPTURE_TIMEOUT_MS): Bitmap? =
        captureMutex.withLock {
            val projection = mediaProjection ?: return@withLock null
            resetIdleTimer()
            if (!initializeVirtualDisplay(projection)) return@withLock null
            val snapshot = synchronized(displayLock) {
                val reader = imageReader
                val width = captureWidth
                val height = captureHeight
                if (reader == null || width <= 0 || height <= 0) null else Triple(reader, width, height)
            } ?: return@withLock null
            val (reader, width, height) = snapshot
            val handler = ensureCaptureHandler() ?: return@withLock null

            try {
                // Fast path: grab the latest already-pushed frame without attaching a listener.
                val immediateBitmap = tryAcquireLatestBitmap(reader, width, height)
                val bitmap = immediateBitmap ?: withTimeoutOrNull(timeoutMs) {
                    awaitSingleBitmap(reader, width, height, handler)
                }
                if (bitmap != null && isLikelyBlankFrame(bitmap)) {
                    Timber.tag(TAG).w("Captured frame appears blank/near-black (possible FLAG_SECURE or single-app trap)")
                    bitmap.takeIf { !it.isRecycled }?.recycle()
                    return@withLock null
                }
                bitmap
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Single-shot MediaProjection capture failed")
                null
            } finally {
                // Zero-polling guarantee: never leave an OnImageAvailableListener attached while idle.
                runCatching { reader.setOnImageAvailableListener(null, null) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed clearing ImageReader listener") }
            }
        }

    private fun tryAcquireLatestBitmap(reader: ImageReader, width: Int, height: Int): Bitmap? {
        var image: Image? = null
        return try {
            image = reader.acquireLatestImage() ?: return null
            copyImageToBitmap(image, width, height)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed acquiring latest buffered image")
            null
        } finally {
            runCatching { image?.close() }
                .onFailure { Timber.tag(TAG).w(it, "Failed closing buffered ImageReader image") }
        }
    }

    private fun isLikelyBlankFrame(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        val samples = 8
        val stepX = (bitmap.width / samples).coerceAtLeast(1)
        val stepY = (bitmap.height / samples).coerceAtLeast(1)
        var nonDarkCount = 0
        for (y in stepY / 2 until bitmap.height step stepY) {
            for (x in stepX / 2 until bitmap.width step stepX) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = (pixel ushr 24) and 0xFF
                val red = (pixel ushr 16) and 0xFF
                val green = (pixel ushr 8) and 0xFF
                val blue = pixel and 0xFF
                if (alpha > 16 && (red > 10 || green > 10 || blue > 10)) {
                    nonDarkCount++
                    if (nonDarkCount >= 2) return false
                }
            }
        }
        return true
    }

    private suspend fun awaitSingleBitmap(
        reader: ImageReader,
        width: Int,
        height: Int,
        handler: Handler
    ): Bitmap? = suspendCancellableCoroutine { cont ->
        val completed = AtomicBoolean(false)
        reader.setOnImageAvailableListener({ ir ->
            if (completed.get()) return@setOnImageAvailableListener
            var image: Image? = null
            try {
                image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                val bitmap = copyImageToBitmap(image, width, height)
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(bitmap)
                } else {
                    bitmap?.takeIf { !it.isRecycled }?.recycle()
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed to read ImageReader frame")
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(null)
                }
            } finally {
                runCatching { image?.close() }
                    .onFailure { Timber.tag(TAG).w(it, "Failed closing ImageReader image") }
            }
        }, handler)
        cont.invokeOnCancellation {
            completed.set(true)
            runCatching { reader.setOnImageAvailableListener(null, null) }
                .onFailure { Timber.tag(TAG).w(it, "Failed clearing listener on cancellation") }
        }
    }

    private fun copyImageToBitmap(image: Image, width: Int, height: Int): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || width <= 0 || height <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        if (rowPadding <= 0) {
            val requiredBytes = width.toLong() * height.toLong() * 4L
            if (buffer.remaining().toLong() < requiredBytes) return null
            var bmp: Bitmap? = null
            return try {
                bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(buffer)
                bmp
            } catch (oom: OutOfMemoryError) {
                bmp?.takeIf { !it.isRecycled }?.recycle()
                Timber.tag(TAG).w(oom, "OOM copying capture frame")
                null
            } catch (e: Exception) {
                bmp?.takeIf { !it.isRecycled }?.recycle()
                Timber.tag(TAG).w(e, "Failed copying capture frame")
                null
            }
        }
        val paddedWidth = width + rowPadding / pixelStride
        if (paddedWidth <= 0) return null
        val requiredPaddedBytes = paddedWidth.toLong() * height.toLong() * 4L
        if (buffer.remaining().toLong() < requiredPaddedBytes) return null
        var padded: Bitmap? = null
        return try {
            padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            Bitmap.createBitmap(padded, 0, 0, width, height)
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).w(oom, "OOM copying padded capture frame")
            null
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed copying padded capture frame")
            null
        } finally {
            padded?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    private fun promoteToForeground(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationRegistry.FGS_ACTIVATION_COACH_CAPTURE_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NotificationRegistry.FGS_ACTIVATION_COACH_CAPTURE_ID, notification)
        }
        true
    } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Failed to promote CoachScreenCaptureService to foreground")
        false
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, CoachScreenCaptureService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH)
            .setSmallIcon(R.drawable.ic_stat_hisn)
            .setContentTitle(getString(R.string.coach_notif_capture_title))
            .setContentText(getString(R.string.coach_notif_capture_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, getString(R.string.coach_notif_stop), stopPi)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH) != null) return
        val channel = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH,
            getString(R.string.coach_notif_title),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun resolveDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val densityDpi = resources.displayMetrics.densityDpi.coerceAtLeast(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            return Triple(bounds.width(), bounds.height(), densityDpi)
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        return Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi.coerceAtLeast(1))
    }

    private fun ensureCaptureHandler(): Handler? = synchronized(threadLock) {
        if (isDestroyedFlag) return null
        val existing = captureHandler
        if (existing != null && captureThread?.isAlive == true) return existing
        val thread = HandlerThread("HisnCoachCapture").apply { start() }
        captureThread = thread
        Handler(thread.looper).also { captureHandler = it }
    }

    private fun quitCaptureThread() = synchronized(threadLock) {
        isDestroyedFlag = true
        captureHandler = null
        captureThread?.quitSafely()
        captureThread = null
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.postDelayed(idleTimeoutRunnable, IDLE_TIMEOUT_MS)
    }

    private fun releaseVirtualDisplayAndReader() = synchronized(displayLock) {
        val vd = virtualDisplay
        val reader = imageReader
        virtualDisplay = null
        imageReader = null
        captureWidth = 0
        captureHeight = 0
        runCatching { reader?.setOnImageAvailableListener(null, null) }
            .onFailure { Timber.tag(TAG).w(it, "Failed clearing ImageReader listener") }
        runCatching { vd?.release() }
            .onFailure { Timber.tag(TAG).w(it, "Failed releasing VirtualDisplay") }
        runCatching { reader?.close() }
            .onFailure { Timber.tag(TAG).w(it, "Failed closing ImageReader") }
    }

    private fun releaseProjection() {
        releaseVirtualDisplayAndReader()
        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                runCatching { proj.unregisterCallback(cb) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed unregistering MediaProjection callback") }
            }
            runCatching { proj.stop() }
                .onFailure { Timber.tag(TAG).w(it, "Failed stopping MediaProjection") }
        }
    }

    private fun cleanupProjectionAndStop() {
        releaseProjection()
        stateStore()?.setMediaProjectionActive(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun extractParcelableIntent(intent: Intent, key: String): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(key)
        }

    companion object {
        private const val TAG = "Hisn_CoachCaptureSvc"
        private const val VIRTUAL_DISPLAY_NAME = "HisnCoachCapture"
        private const val IDLE_TIMEOUT_MS = 15L * 60L * 1000L
        const val DEFAULT_CAPTURE_TIMEOUT_MS = 3_000L

        const val ACTION_START = "com.drmohammed.antiporn.provisioning.coach.action.CAPTURE_START"
        const val ACTION_STOP = "com.drmohammed.antiporn.provisioning.coach.action.CAPTURE_STOP"
        const val ACTION_CAPTURE_READY = "com.drmohammed.antiporn.provisioning.coach.action.CAPTURE_READY"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_DATA = "extra_data"
        private const val EXTRA_CAPTURE_IMMEDIATELY = "extra_capture_immediately"

        @Volatile
        private var activeServiceRef: WeakReference<CoachScreenCaptureService>? = null

        fun start(context: Context, resultCode: Int, data: Intent, captureImmediately: Boolean = true): Boolean {
            val appCtx = context.applicationContext ?: context
            val intent = Intent(appCtx, CoachScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_CAPTURE_IMMEDIATELY, captureImmediately)
            }
            return try {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed starting CoachScreenCaptureService")
                false
            }
        }

        fun stop(context: Context) {
            val active = activeServiceRef?.get()
            if (active != null) {
                active.mainHandler.post { active.cleanupProjectionAndStop() }
                return
            }
            val appCtx = context.applicationContext ?: context
            runCatching { appCtx.stopService(Intent(appCtx, CoachScreenCaptureService::class.java)) }
                .onFailure { Timber.tag(TAG).w(it, "Failed stopping CoachScreenCaptureService") }
        }

        fun isSessionActive(): Boolean = activeServiceRef?.get()?.mediaProjection != null

        suspend fun captureFrame(timeoutMs: Long = DEFAULT_CAPTURE_TIMEOUT_MS): Bitmap? {
            val service = activeServiceRef?.get() ?: return null
            return service.captureSingleFrame(timeoutMs)
        }
    }
}
