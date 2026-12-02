package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Shared helper for Xiaomi Dual Apps (`com.miui.securitycore`) detection,
 * hidden-state reconciliation, compliance evaluation, and clone profile cleanup.
 */
internal object XiaomiDualAppsHelper {

    private const val TAG = "XiaomiDualAppsHelper"
    const val ENGINE_PKG = "com.miui.securitycore"

    private val reconcileLock = Any()

    fun isEnginePresent(context: Context): Boolean {
        return try {
            val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    ENGINE_PKG,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(ENGINE_PKG, flags)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking $ENGINE_PKG presence")
            false
        }
    }

    fun isHiddenStateCompliant(context: Context, isDualAppsAllowed: Boolean): Boolean {
        if (!isEnginePresent(context)) return true
        return synchronized(reconcileLock) {
            val hiddenRes = SafeDpmGateway.isApplicationHiddenBlocking(context, ENGINE_PKG)
            if (hiddenRes.isFailure) {
                val msg = (hiddenRes as? DpmExecutionResult.Failure)?.message ?: "unknown error"
                Timber.tag(TAG).w("Failed checking $ENGINE_PKG hidden state: $msg")
                false
            } else {
                (hiddenRes.getOrNull() == true) == !isDualAppsAllowed
            }
        }
    }

    fun reconcileHiddenStateBlocking(context: Context, isDualAppsAllowed: Boolean) {
        val appContext = context.applicationContext
        if (!isEnginePresent(appContext)) return

        synchronized(reconcileLock) {
            val hiddenRes = SafeDpmGateway.isApplicationHiddenBlocking(appContext, ENGINE_PKG)
            val shouldBeHidden = !isDualAppsAllowed
            val isCurrentlyHidden = hiddenRes.getOrNull() == true

            if (hiddenRes.isFailure || isCurrentlyHidden != shouldBeHidden) {
                val result = SafeDpmGateway.setApplicationHiddenBlocking(
                    appContext,
                    ENGINE_PKG,
                    shouldBeHidden
                )
                if (result.isSuccess) {
                    Timber.tag(TAG).i("Reconciled Xiaomi Dual Apps engine ($ENGINE_PKG) hidden=$shouldBeHidden")
                } else {
                    val msg = (result as? DpmExecutionResult.Failure)?.message ?: "unknown error"
                    Timber.tag(TAG).w("Failed reconciling $ENGINE_PKG hidden=$shouldBeHidden: $msg")
                }
            }
        }
    }

    fun reconcilePolicy(context: Context, isDualAppsAllowed: Boolean) {
        val appContext = context.applicationContext
        try {
            reconcileHiddenStateBlocking(appContext, isDualAppsAllowed)

            if (!isDualAppsAllowed) {
                val cloneProfiles = SecondaryProfileDetector
                    .getSecondaryProfiles(appContext)
                    .filter { it.profileType == SecondaryProfileDetector.ProfileType.CLONE_APP }
                for (profile in cloneProfiles) {
                    try {
                        val removed = SecondaryProfileDetector.removeSecondaryProfile(
                            appContext,
                            profile.userHandle
                        )
                        if (!removed) {
                            Timber.tag(TAG).w("Removal of clone profile userId=${profile.userId} returned false")
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Timber.tag(TAG).w(e, "Best-effort removal of clone profile userId=${profile.userId} failed")
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed reconciling Xiaomi Dual Apps policy")
        }
    }
}
