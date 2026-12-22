package com.drmohammed.antiporn.provisioning.coach.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Method A1 (zero-prompt) single-shot screenshot capture using [HisnAccessibilityService]
 * on Android 11+ (API 30+). Always closes the [HardwareBuffer] and recycles the temporary
 * hardware bitmap in a `finally` block.
 */
object CoachAccessibilityCapture {

    private const val TAG = "Hisn_CoachA11yCap"
    const val DEFAULT_TIMEOUT_MS = 2_500L

    fun isAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && HisnAccessibilityService.instance != null

    suspend fun captureOrNull(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val service = HisnAccessibilityService.instance ?: return null
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    val callback = object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val copied = copyAndCloseHardwareBuffer(screenshot)
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(copied)
                            } else {
                                copied?.takeIf { !it.isRecycled }?.recycle()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Timber.tag(TAG).w("takeScreenshot failed with code=%d", errorCode)
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(null)
                            }
                        }
                    }

                    try {
                        service.takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            ContextCompat.getMainExecutor(service),
                            callback
                        )
                    } catch (se: SecurityException) {
                        Timber.tag(TAG).w(se, "SecurityException invoking takeScreenshot")
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(null)
                        }
                    } catch (re: RuntimeException) {
                        Timber.tag(TAG).w(re, "RuntimeException invoking takeScreenshot")
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(null)
                        }
                    }
                }
            }
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "Unexpected failure during accessibility screenshot")
            null
        }
    }

    private fun copyAndCloseHardwareBuffer(
        screenshot: AccessibilityService.ScreenshotResult
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val buffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        return try {
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
            hardwareBitmap = wrapped
            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (oom: OutOfMemoryError) {
            Timber.tag(TAG).w(oom, "Out of memory copying accessibility screenshot")
            null
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "Failed to copy accessibility screenshot buffer")
            null
        } finally {
            hardwareBitmap?.takeIf { !it.isRecycled }?.recycle()
            runCatching { buffer.close() }
                .onFailure { Timber.tag(TAG).w(it, "Failed closing screenshot HardwareBuffer") }
        }
    }
}
