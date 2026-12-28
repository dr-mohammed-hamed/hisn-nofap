package com.drmohammed.antiporn.ai.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Helper encapsulating WindowManager layout params, permission checks, and screen-bounds resolution
 * for [ScreenBlurOverlayManager].
 */
internal object OverlayWindowHelper {

    fun resolveDesiredWindowType(
        a11y: HisnAccessibilityService?,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Int = when {
        a11y != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        sdkInt >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else -> {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
    }

    fun resolveScreenBoundsPx(
        context: Context,
        screenSizeProvider: (() -> Pair<Int, Int>)?
    ): Pair<Int, Int> {
        screenSizeProvider?.let { return it() }
        return try {
            val dm = context.resources.displayMetrics
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                dm.widthPixels to dm.heightPixels
            } else {
                ScreenBlurOverlayManager.FALLBACK_SCREEN_WIDTH_PX to ScreenBlurOverlayManager.FALLBACK_SCREEN_HEIGHT_PX
            }
        } catch (_: Throwable) {
            ScreenBlurOverlayManager.FALLBACK_SCREEN_WIDTH_PX to ScreenBlurOverlayManager.FALLBACK_SCREEN_HEIGHT_PX
        }
    }

    fun canDrawOverlays(
        context: Context,
        checker: ((Context) -> Boolean)?
    ): Boolean {
        if (checker != null) return checker(context)
        return try {
            if (Settings.canDrawOverlays(context)) {
                true
            } else {
                tryAutoGrantDeviceOwner(context)
                Settings.canDrawOverlays(context)
            }
        } catch (e: Exception) {
            logE("Error checking Settings.canDrawOverlays", e)
            false
        }
    }

    private fun tryAutoGrantDeviceOwner(context: Context) {
        try {
            if (SafeDpmGateway.isDeviceOwner(context)) {
                SafeDpmGateway.setPermissionGrantStateBlocking(
                    context = context,
                    packageName = context.packageName,
                    permission = android.Manifest.permission.SYSTEM_ALERT_WINDOW,
                    grantState = android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        } catch (e: Throwable) {
            logW("Failed to auto-grant overlay permission via DeviceOwner", e)
        }
    }

    fun createLayoutParams(
        windowType: Int,
        sdkInt: Int,
        mandatoryFlags: Int
    ): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            mandatoryFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.width = WindowManager.LayoutParams.MATCH_PARENT
            this.height = WindowManager.LayoutParams.MATCH_PARENT
            this.type = windowType
            this.flags = mandatoryFlags
            this.format = PixelFormat.TRANSLUCENT
            if (sdkInt >= Build.VERSION_CODES.R) {
                this.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                this.fitInsetsTypes = 0
                this.fitInsetsSides = 0
            } else if (sdkInt >= Build.VERSION_CODES.P) {
                this.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // Always enforce solid 1.0f alpha to prevent visual leakage of sensitive regions.
            this.alpha = 1.0f
        }
        try {
            params.gravity = Gravity.TOP or Gravity.START
        } catch (e: Throwable) {
            logW("Overlay property setup ignored: ${e.message}")
        }
        try {
            params.title = "AntiPornScreenBlurOverlay"
        } catch (e: Throwable) {
            logW("Overlay property setup ignored: ${e.message}")
        }
        return params
    }

    private fun logW(msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Timber.tag(ScreenBlurOverlayManager.TAG).w(tr, msg)
            else Timber.tag(ScreenBlurOverlayManager.TAG).w(msg)
        } catch (_: Throwable) {}
    }

    private fun logE(msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Timber.tag(ScreenBlurOverlayManager.TAG).e(tr, msg)
            else Timber.tag(ScreenBlurOverlayManager.TAG).e(msg)
        } catch (_: Throwable) {}
    }
}
