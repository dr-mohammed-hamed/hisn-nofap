package com.drmohammed.antiporn.shields

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Isolated Device Owner helper for enforcing and verifying Hotspot & Internet Tethering
 * restrictions (Wi-Fi Hotspot, USB, Bluetooth, and Ethernet tethering).
 *
 * NEVER touches DISALLOW_DEBUGGING_FEATURES, DISALLOW_CONFIG_DEVELOPER_OPTIONS,
 * or DISALLOW_USB_FILE_TRANSFER.
 */
object TetheringRestrictionHelper {

    private const val TAG = "AntiPorn_Tethering"

    /**
     * Returns the exact UserManager restrictions required for the given Android API level.
     * - API 21+: DISALLOW_CONFIG_TETHERING (blocks Wi-Fi hotspot, USB, Bluetooth, Ethernet tethering)
     * - API 33+: DISALLOW_WIFI_TETHERING (additional Wi-Fi hotspot lock against OEM shortcuts)
     */
    fun getRequiredRestrictions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> {
        val keys = mutableListOf(UserManager.DISALLOW_CONFIG_TETHERING)
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            keys.add(UserManager.DISALLOW_WIFI_TETHERING)
        }
        return keys
    }

    /**
     * Pure compliance evaluator used by [SystemTamperShield] and unit tests.
     * - When [shouldBlock] is true: all required restrictions must be active.
     * - When [shouldBlock] is false: none of the required restrictions may remain active.
     */
    internal fun isCompliant(
        activeRestrictions: Map<String, Boolean>,
        shouldBlock: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        val required = getRequiredRestrictions(sdkInt)
        return if (shouldBlock) {
            required.all { activeRestrictions[it] == true }
        } else {
            required.none { activeRestrictions[it] == true }
        }
    }

    fun isCompliant(
        restrictions: Bundle?,
        shouldBlock: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        val required = getRequiredRestrictions(sdkInt)
        val map = required.associateWith { key -> restrictions?.getBoolean(key, false) == true }
        return isCompliant(map, shouldBlock, sdkInt)
    }

    /**
     * Synchronous check-before-write enforcement invoked inside [SystemTamperShield.apply].
     * Caller must verify Device Owner status before calling.
     */
    fun applyBlocking(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        shouldBlock: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ) {
        val restrictions = try {
            dpm.getUserRestrictions(admin)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading current user restrictions for tethering")
            null
        }

        for (key in getRequiredRestrictions(sdkInt)) {
            val isCurrentlySet: Boolean? = restrictions?.getBoolean(key, false)
            if (shouldBlock && isCurrentlySet != true) {
                try {
                    dpm.addUserRestriction(admin, key)
                    Timber.tag(TAG).i("Applied tethering restriction: %s", key)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Could not add tethering restriction %s", key)
                }
            } else if (!shouldBlock && isCurrentlySet != false) {
                try {
                    dpm.clearUserRestriction(admin, key)
                    Timber.tag(TAG).i("Cleared tethering restriction: %s", key)
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Could not clear tethering restriction %s", key)
                }
            }
        }
    }

    /**
     * Asynchronous reconciliation via [SafeDpmGateway] invoked from [PolicyEnforcementHandler].
     */
    suspend fun reconcileAsync(context: Context, shouldBlock: Boolean) {
        try {
            val appContext = context.applicationContext
            val restrictions = SafeDpmGateway.getUserRestrictions(
                context = appContext,
                tag = BlackBoxRecorder.TAG_SHIELD
            ).getOrNull()

            for (key in getRequiredRestrictions()) {
                val isCurrentlySet: Boolean? = restrictions?.getBoolean(key, false)
                if (shouldBlock && isCurrentlySet != true) {
                    val result = SafeDpmGateway.addUserRestriction(
                        context = appContext,
                        userRestriction = key,
                        tag = BlackBoxRecorder.TAG_SHIELD
                    )
                    if (result.isSuccess) {
                        Timber.tag(TAG).i("Enforced %s via SafeDpmGateway", key)
                    } else {
                        val msg = (result as? DpmExecutionResult.Failure)?.message ?: "unknown error"
                        Timber.tag(TAG).w("Failed enforcing %s: %s", key, msg)
                    }
                } else if (!shouldBlock && isCurrentlySet != false) {
                    val result = SafeDpmGateway.clearUserRestriction(
                        context = appContext,
                        userRestriction = key,
                        tag = BlackBoxRecorder.TAG_SHIELD
                    )
                    if (result.isSuccess) {
                        Timber.tag(TAG).i("Cleared %s via SafeDpmGateway", key)
                    } else {
                        val msg = (result as? DpmExecutionResult.Failure)?.message ?: "unknown error"
                        Timber.tag(TAG).w("Failed clearing %s: %s", key, msg)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed reconciling tethering restrictions")
        }
    }

    /**
     * Checks whether all required tethering restrictions are currently active on the device.
     * Safe for background evaluation (used by [ActiveShieldsEvaluator]).
     */
    fun isActivelyRestricted(context: Context): Boolean {
        val restrictions = SafeDpmGateway.getUserRestrictionsBlocking(
            context = context.applicationContext,
            tag = BlackBoxRecorder.TAG_SHIELD,
            recordSuccess = false
        ).getOrNull()
        return isCompliant(restrictions = restrictions, shouldBlock = true)
    }
}
