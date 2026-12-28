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

    fun isGranted(context: Context): Boolean {
        val permission = requiredPermission(context) ?: return true
        return try {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            Timber.tag("Hisn_LocalNetPerm").w(e, "Failed checking permission: $permission")
            false
        }
    }
}
