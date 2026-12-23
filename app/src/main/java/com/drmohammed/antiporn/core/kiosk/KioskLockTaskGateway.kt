package com.drmohammed.antiporn.core.kiosk

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Isolated gateway for Android Device Owner LockTask operations.
 * All DevicePolicyManager calls route exclusively through [SafeDpmGateway].
 */
object KioskLockTaskGateway {

    private const val TAG = "AntiPorn_KioskGateway"

    fun resolveLockTaskPackageAllowlist(context: Context, config: KioskConfig): Array<String> {
        val packages = linkedSetOf<String>()
        context.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { packages.add(it) }
        config.allowedPackages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { packages.add(it) }

        if (config.allowEmergencyDialer) {
            resolveDialerPackages(context).forEach { packages.add(it) }
        }
        return packages.toTypedArray()
    }

    fun applyLockTaskPolicy(context: Context, config: KioskConfig): Boolean {
        val appContext = context.applicationContext ?: context
        if (!SafeDpmGateway.isDeviceOwner(appContext)) {
            Timber.tag(TAG).w("Cannot apply LockTask policy: app is not Device Owner")
            return false
        }
        val allowlist = resolveLockTaskPackageAllowlist(appContext, config)
        val allowlistSet = allowlist.toSet()
        val desiredFeatures = computeDesiredFeatures(config)
        val result = SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = TAG,
            actionName = "APPLY_LOCK_TASK_POLICY",
            metadata = "owner=${config.ownerTag}, id=${config.sessionId}, count=${allowlist.size}",
            requireDeviceOwner = true,
            recordSuccess = true
        ) { dpm, admin ->
            val shouldWritePackages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                dpm.getLockTaskPackages(admin).toSet() != allowlistSet
            } else {
                true
            }
            if (shouldWritePackages) {
                dpm.setLockTaskPackages(admin, allowlist)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (dpm.getLockTaskFeatures(admin) != desiredFeatures) {
                    dpm.setLockTaskFeatures(admin, desiredFeatures)
                }
            }
            true
        }
        return result.isSuccess && result.getOrNull() == true
    }

    fun clearLockTaskPolicy(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return true
        val result = SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = TAG,
            actionName = "CLEAR_LOCK_TASK_POLICY",
            metadata = null,
            requireDeviceOwner = true,
            recordSuccess = true
        ) { dpm, admin ->
            val shouldClearPackages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                dpm.getLockTaskPackages(admin).isNotEmpty()
            } else {
                true
            }
            if (shouldClearPackages) {
                dpm.setLockTaskPackages(admin, emptyArray())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (dpm.getLockTaskFeatures(admin) != DevicePolicyManager.LOCK_TASK_FEATURE_NONE) {
                    dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
                }
            }
            true
        }
        return result.isSuccess && result.getOrNull() == true
    }

    fun hasOrphanedLockTaskPackages(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val appContext = context.applicationContext ?: context
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return false
        val result = SafeDpmGateway.executeRawBlocking(
            context = appContext,
            tag = TAG,
            actionName = "READ_LOCK_TASK_PACKAGES",
            metadata = null,
            requireDeviceOwner = true,
            recordSuccess = false
        ) { dpm, admin ->
            dpm.getLockTaskPackages(admin).isNotEmpty()
        }
        return result.getOrNull() == true
    }

    fun isInLockTaskMode(context: Context): Boolean {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching false
            am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed checking lockTaskModeState")
        }.getOrDefault(false)
    }

    fun computeDesiredFeatures(config: KioskConfig): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return 0
        var features = DevicePolicyManager.LOCK_TASK_FEATURE_NONE
        if (config.allowSystemInfo) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
        }
        if (config.allowGlobalActions) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
        }
        if (config.allowKeyguard) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
        }
        return features
    }

    fun resolveDialerPackages(context: Context): Set<String> {
        val packages = linkedSetOf<String>()
        runCatching {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage?.trim()?.takeIf { it.isNotEmpty() }?.let {
                packages.add(it)
            }
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed resolving Telecom default dialer package")
        }
        runCatching {
            val dialIntent = Intent(Intent.ACTION_DIAL)
            context.packageManager
                .resolveActivity(dialIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { packages.add(it) }
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed resolving ACTION_DIAL package")
        }
        return packages
    }
}
