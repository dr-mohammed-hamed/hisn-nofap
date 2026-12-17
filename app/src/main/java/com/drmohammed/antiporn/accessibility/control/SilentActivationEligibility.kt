package com.drmohammed.antiporn.accessibility.control

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.telemetry.SafeDpmGateway

@VisibleForTesting
internal data class SilentActivationEligibilityDeps(
    val sdkInt: (() -> Int)? = null,
    val isDeviceOwner: ((Context) -> Boolean)? = null,
    val canWriteSecureSettings: ((Context) -> Boolean)? = null,
    val isTeardownInProgress: (() -> Boolean)? = null
)

/**
 * Single source of truth determining whether the device is eligible for the
 * self-service Silent Activation Upgrade flow.
 */
object SilentActivationEligibility {

    @VisibleForTesting
    @Volatile
    internal var deps = SilentActivationEligibilityDeps()

    /**
     * Returns `true` only when:
     * 1. Android API >= 30 (Android 11+, Wireless Debugging available),
     * 2. The app is Device Owner (explicitly NOT Profile Owner),
     * 3. `WRITE_SECURE_SETTINGS` is not already granted, and
     * 4. No Device Owner teardown is currently in progress.
     */
    fun isEligible(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val currentDeps = deps

        val sdk = currentDeps.sdkInt?.invoke() ?: Build.VERSION.SDK_INT
        if (sdk < Build.VERSION_CODES.R) return false

        val teardownActive = currentDeps.isTeardownInProgress?.invoke()
            ?: ProtectionTransitionGuard.isTeardownInProgress
        if (teardownActive) return false

        val isDo = currentDeps.isDeviceOwner?.invoke(appCtx)
            ?: SafeDpmGateway.isDeviceOwner(appCtx)
        if (!isDo) return false

        val hasSecureSettings = currentDeps.canWriteSecureSettings?.invoke(appCtx)
            ?: AccessibilitySelfActivator.canWriteSecureSettings(appCtx)
        return !hasSecureSettings
    }

    @VisibleForTesting
    fun resetForTesting() {
        deps = SilentActivationEligibilityDeps()
    }
}
