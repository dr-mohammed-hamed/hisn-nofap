package com.drmohammed.antiporn.provisioning.coach.capture

import android.content.Context
import android.graphics.Bitmap
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import timber.log.Timber

sealed interface CaptureOutcome {
    data class Captured(val bitmap: Bitmap) : CaptureOutcome
    data object ConsentLaunched : CaptureOutcome
    data object FallbackToPicker : CaptureOutcome
    data object Failed : CaptureOutcome
}

/**
 * Coordinates Dual Capture for the Floating Activation Coach:
 * - Method A1: Accessibility `takeScreenshot` (API 30+, zero prompt)
 * - Method A2: Dedicated [CoachScreenCaptureService] (`mediaProjection`, one-time consent)
 * - Method B: Zero-permission [CoachPhotoPickerActivity] (`PickVisualMedia`)
 */
object CoachCaptureRouter {

    private const val TAG = "Hisn_CoachCapRouter"

    suspend fun captureAuto(
        context: Context,
        timeoutMs: Long = CoachAccessibilityCapture.DEFAULT_TIMEOUT_MS
    ): CaptureOutcome {
        if (CoachAccessibilityCapture.isAvailable()) {
            val a11yBitmap = CoachAccessibilityCapture.captureOrNull(timeoutMs)
            if (a11yBitmap != null) {
                return CaptureOutcome.Captured(a11yBitmap)
            }
            Timber.tag(TAG).d("Accessibility capture unavailable/failed; falling through")
        }

        if (CoachScreenCaptureService.isSessionActive()) {
            val frame = CoachScreenCaptureService.captureFrame(
                timeoutMs = maxOf(timeoutMs, CoachScreenCaptureService.DEFAULT_CAPTURE_TIMEOUT_MS)
            )
            return if (frame != null) {
                CaptureOutcome.Captured(frame)
            } else {
                CaptureOutcome.Failed
            }
        }

        if (ScreenAiProjectionService.isRunning) {
            Timber.tag(TAG).i("Modesty AI MediaProjection is active; routing to Photo Picker to avoid conflict")
            return CaptureOutcome.FallbackToPicker
        }

        return runCatching {
            CoachCaptureConsentActivity.launch(context)
            CaptureOutcome.ConsentLaunched
        }.getOrElse { err ->
            Timber.tag(TAG).w(err, "Could not launch capture consent activity; falling back to picker")
            CaptureOutcome.FallbackToPicker
        }
    }

    fun launchPhotoPicker(context: Context): Boolean = runCatching {
        CoachPhotoPickerActivity.launch(context)
        true
    }.getOrElse { err ->
        Timber.tag(TAG).w(err, "Could not launch coach photo picker")
        false
    }
}
