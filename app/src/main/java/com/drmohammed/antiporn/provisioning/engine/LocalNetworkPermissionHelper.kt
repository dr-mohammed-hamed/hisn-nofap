package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * Resolves runtime local-network discovery permissions required by NsdManager on Android 17+ (API 37+)
 * when targeting API 37+. Uses raw permission string for API 37+ ACCESS_LOCAL_NETWORK so compilation
 * stays independent of compileSdk 37.
 */
/**
 * Outcome of checking whether the app itself must request the runtime local-network permission.
 * Distinct from an actual [DiscoveryStopReason.PERMISSION_DENIED] emitted by `NsdManager`.
 */
enum class LocalNetworkPermissionPolicyStatus {
    NOT_REQUIRED,
    GRANTED,
    DENIED
}

object LocalNetworkPermissionHelper {

    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val API_37 = 37

    @VisibleForTesting
    internal fun requiredPermissionForSdk(sdkInt: Int, targetSdk: Int): String? =
        if (sdkInt >= API_37 && targetSdk >= API_37) PERMISSION_ACCESS_LOCAL_NETWORK else null

    fun requiredPermission(context: Context): String? {
        val targetSdk = context.applicationInfo?.targetSdkVersion ?: 0
        return requiredPermissionForSdk(Build.VERSION.SDK_INT, targetSdk)
    }

    fun policyStatus(context: Context): LocalNetworkPermissionPolicyStatus {
        val permission = requiredPermission(context) ?: return LocalNetworkPermissionPolicyStatus.NOT_REQUIRED
        return if (isPermissionGranted(context, permission)) {
            LocalNetworkPermissionPolicyStatus.GRANTED
        } else {
            LocalNetworkPermissionPolicyStatus.DENIED
        }
    }

    fun isGranted(context: Context): Boolean {
        val permission = requiredPermission(context) ?: return true
        return isPermissionGranted(context, permission)
    }

    private fun isPermissionGranted(context: Context, permission: String): Boolean = try {
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        Timber.tag("Hisn_LocalNetPerm").w(e, "Failed checking permission: $permission")
        false
    }
}
