package com.drmohammed.antiporn.core.util

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Single Source of Truth (SSOT) checker for `PACKAGE_USAGE_STATS` (`OPSTR_GET_USAGE_STATS`) AppOp.
 */
object UsageStatsAccessChecker {

    private const val TAG = "AntiPorn_UsageStats"

    @VisibleForTesting
    @Volatile
    internal var checkOpModeOverride: ((Context) -> Int)? = null

    @Suppress("DEPRECATION")
    fun hasUsageStatsPermission(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return try {
            val mode = checkOpModeOverride?.invoke(appContext) ?: run {
                val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                    ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        appContext.packageName
                    )
                } else {
                    appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        appContext.packageName
                    )
                }
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Failed checking OPSTR_GET_USAGE_STATS via AppOpsManager")
            false
        }
    }
}
