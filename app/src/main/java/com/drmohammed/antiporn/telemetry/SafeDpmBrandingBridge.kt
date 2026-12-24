package com.drmohammed.antiporn.telemetry

import android.content.Context
import android.os.Build

/**
 * Domain bridge providing type-safe Android Enterprise operations for Device Owner
 * branding, lock screen info, and short/long support messages.
 *
 * All setters accept nullable [CharSequence] so the same gateway methods support
 * both applying localized messages and clearing them cleanly during teardown.
 */
interface SafeDpmBrandingBridge : SafeDpmBaseGateway {

    fun setOrganizationNameBlocking(
        context: Context,
        title: CharSequence?,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setOrganizationNameBlocking",
        metadata = "cleared=${title == null}",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            dpm.setOrganizationName(admin, title)
        }
    }

    fun setDeviceOwnerLockScreenInfoBlocking(
        context: Context,
        info: CharSequence?,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setDeviceOwnerLockScreenInfoBlocking",
        metadata = "cleared=${info == null}",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.setDeviceOwnerLockScreenInfo(admin, info)
    }

    fun setShortSupportMessageBlocking(
        context: Context,
        message: CharSequence?,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setShortSupportMessageBlocking",
        metadata = "cleared=${message == null}",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.setShortSupportMessage(admin, message)
    }

    fun getShortSupportMessageBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<CharSequence?> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getShortSupportMessageBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getShortSupportMessage(admin)
    }

    fun setLongSupportMessageBlocking(
        context: Context,
        message: CharSequence?,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setLongSupportMessageBlocking",
        metadata = "cleared=${message == null}",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.setLongSupportMessage(admin, message)
    }
}
