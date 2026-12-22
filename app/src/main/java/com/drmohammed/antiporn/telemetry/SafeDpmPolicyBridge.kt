package com.drmohammed.antiporn.telemetry

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.Bundle

/**
 * Domain bridge providing type-safe Android Enterprise operations for system restrictions,
 * DNS security, VPN lockdown, and clock/timezone policy enforcement.
 */
interface SafeDpmPolicyBridge : SafeDpmBaseGateway {

    suspend fun addUserRestriction(
        context: Context,
        userRestriction: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "addUserRestriction",
        metadata = "restriction=$userRestriction"
    ) { dpm, admin ->
        dpm.addUserRestriction(admin, userRestriction)
    }

    fun addUserRestrictionBlocking(
        context: Context,
        userRestriction: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "addUserRestrictionBlocking",
        metadata = "restriction=$userRestriction"
    ) { dpm, admin ->
        dpm.addUserRestriction(admin, userRestriction)
    }

    suspend fun clearUserRestriction(
        context: Context,
        userRestriction: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "clearUserRestriction",
        metadata = "restriction=$userRestriction"
    ) { dpm, admin ->
        dpm.clearUserRestriction(admin, userRestriction)
    }

    fun clearUserRestrictionBlocking(
        context: Context,
        userRestriction: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "clearUserRestrictionBlocking",
        metadata = "restriction=$userRestriction"
    ) { dpm, admin ->
        dpm.clearUserRestriction(admin, userRestriction)
    }

    suspend fun getUserRestrictions(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Bundle?> = execute(
        context = context,
        tag = tag,
        actionName = "getUserRestrictions",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getUserRestrictions(admin)
    }

    fun getUserRestrictionsBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Bundle?> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getUserRestrictionsBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getUserRestrictions(admin)
    }

    fun hasUserRestriction(
        context: Context,
        userRestriction: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): Boolean {
        return try {
            val bundle = getUserRestrictionsBlocking(context, tag).getOrNull()
            bundle?.getBoolean(userRestriction, false) == true
        } catch (e: Exception) {
            android.util.Log.w("AntiPorn_DpmGateway", "Error checking user restriction $userRestriction", e)
            false
        }
    }

    fun isScreenCaptureDisabledBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "isScreenCaptureDisabledBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getScreenCaptureDisabled(admin)
    }

    private fun validatePrivateDnsResult(resultCode: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            resultCode != DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR &&
            resultCode != DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING &&
            resultCode != DevicePolicyManager.PRIVATE_DNS_SET_ERROR_FAILURE_SETTING
        ) {
            throw IllegalStateException("DPM private DNS configuration failed with unexpected error code: $resultCode")
        }
        return resultCode
    }

    fun formatPrivateDnsErrorLabel(statusCode: Int, sdkInt: Int = Build.VERSION.SDK_INT): String? {
        if (sdkInt < Build.VERSION_CODES.Q) return null
        return when (statusCode) {
            DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR -> null
            DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING ->
                "PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING ($statusCode)"
            DevicePolicyManager.PRIVATE_DNS_SET_ERROR_FAILURE_SETTING ->
                "PRIVATE_DNS_SET_ERROR_FAILURE_SETTING ($statusCode)"
            else -> "PRIVATE_DNS_SET_UNKNOWN_ERROR ($statusCode)"
        }
    }

    private fun recordPrivateDnsDpmTelemetry(
        context: Context,
        tag: String,
        actionName: String,
        res: DpmExecutionResult<Int>,
        targetMeta: String
    ) {
        if (res is DpmExecutionResult.Success) {
            val statusCode = res.data
            val isNoError = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                statusCode == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
            BlackBoxRecorder.record(
                context = context,
                tag = tag,
                actionName = actionName,
                isSuccess = isNoError,
                executionTimeMs = res.executionTimeMs,
                errorDetails = formatPrivateDnsErrorLabel(statusCode),
                metadata = "$targetMeta, code=$statusCode"
            )
        }
    }

    suspend fun setGlobalPrivateDns(
        context: Context,
        host: String?,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = execute(
        context = context,
        tag = tag,
        actionName = "setGlobalPrivateDns",
        metadata = "host=$host",
        recordSuccess = false
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = if (host.isNullOrBlank()) {
                dpm.setGlobalPrivateDnsModeOpportunistic(admin)
            } else {
                dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
            }
            validatePrivateDnsResult(status)
        } else {
            0
        }
    }.also { res ->
        recordPrivateDnsDpmTelemetry(context, tag, "setGlobalPrivateDns", res, "host=$host")
    }

    fun setGlobalPrivateDnsBlocking(
        context: Context,
        host: String?,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setGlobalPrivateDnsBlocking",
        metadata = "host=$host",
        recordSuccess = false
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = if (host.isNullOrBlank()) {
                dpm.setGlobalPrivateDnsModeOpportunistic(admin)
            } else {
                dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
            }
            validatePrivateDnsResult(status)
        } else {
            0
        }
    }.also { res ->
        recordPrivateDnsDpmTelemetry(context, tag, "setGlobalPrivateDnsBlocking", res, "host=$host")
    }

    suspend fun setGlobalPrivateDnsOpportunistic(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = execute(
        context = context,
        tag = tag,
        actionName = "setGlobalPrivateDnsOpportunistic",
        metadata = "mode=opportunistic",
        recordSuccess = false
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            validatePrivateDnsResult(dpm.setGlobalPrivateDnsModeOpportunistic(admin))
        } else {
            0
        }
    }.also { res ->
        recordPrivateDnsDpmTelemetry(context, tag, "setGlobalPrivateDnsOpportunistic", res, "mode=opportunistic")
    }

    fun setGlobalPrivateDnsOpportunisticBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setGlobalPrivateDnsOpportunisticBlocking",
        metadata = "mode=opportunistic",
        recordSuccess = false
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            validatePrivateDnsResult(dpm.setGlobalPrivateDnsModeOpportunistic(admin))
        } else {
            0
        }
    }.also { res ->
        recordPrivateDnsDpmTelemetry(context, tag, "setGlobalPrivateDnsOpportunisticBlocking", res, "mode=opportunistic")
    }

    fun getAutoTimeRequiredBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getAutoTimeRequiredBlocking",
        recordSuccess = recordSuccess
    ) { dpm, _ ->
        @Suppress("DEPRECATION")
        dpm.autoTimeRequired
    }

    suspend fun getGlobalPrivateDnsMode(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Int> = execute(
        context = context,
        tag = tag,
        actionName = "getGlobalPrivateDnsMode",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.getGlobalPrivateDnsMode(admin)
        } else {
            -1
        }
    }

    fun getGlobalPrivateDnsModeBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Int> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getGlobalPrivateDnsModeBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.getGlobalPrivateDnsMode(admin)
        } else {
            -1
        }
    }

    suspend fun getGlobalPrivateDnsHost(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<String?> = execute(
        context = context,
        tag = tag,
        actionName = "getGlobalPrivateDnsHost",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.getGlobalPrivateDnsHost(admin)
        } else {
            null
        }
    }

    fun getGlobalPrivateDnsHostBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<String?> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getGlobalPrivateDnsHostBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.getGlobalPrivateDnsHost(admin)
        } else {
            null
        }
    }

    suspend fun setAlwaysOnVpnPackage(
        context: Context,
        vpnPackage: String?,
        lockdown: Boolean,
        bypassedPackages: Set<String>? = null,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setAlwaysOnVpnPackage",
        metadata = "vpn=$vpnPackage, lockdown=$lockdown"
    ) { dpm, admin ->
        val effectiveBypassed = if (lockdown) bypassedPackages else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && effectiveBypassed != null) {
            dpm.setAlwaysOnVpnPackage(admin, vpnPackage, lockdown, effectiveBypassed)
        } else {
            dpm.setAlwaysOnVpnPackage(admin, vpnPackage, lockdown)
        }
    }

    fun setAlwaysOnVpnPackageBlocking(
        context: Context,
        vpnPackage: String?,
        lockdown: Boolean,
        bypassedPackages: Set<String>? = null,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setAlwaysOnVpnPackageBlocking",
        metadata = "vpn=$vpnPackage, lockdown=$lockdown"
    ) { dpm, admin ->
        val effectiveBypassed = if (lockdown) bypassedPackages else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && effectiveBypassed != null) {
            dpm.setAlwaysOnVpnPackage(admin, vpnPackage, lockdown, effectiveBypassed)
        } else {
            dpm.setAlwaysOnVpnPackage(admin, vpnPackage, lockdown)
        }
    }

    suspend fun getAlwaysOnVpnPackage(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<String?> = execute(
        context = context,
        tag = tag,
        actionName = "getAlwaysOnVpnPackage",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getAlwaysOnVpnPackage(admin)
    }

    fun getAlwaysOnVpnPackageBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<String?> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getAlwaysOnVpnPackageBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.getAlwaysOnVpnPackage(admin)
    }

    suspend fun isAlwaysOnVpnLockdownEnabled(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = execute(
        context = context,
        tag = tag,
        actionName = "isAlwaysOnVpnLockdownEnabled",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.isAlwaysOnVpnLockdownEnabled(admin)
        } else {
            false
        }
    }

    fun isAlwaysOnVpnLockdownEnabledBlocking(
        context: Context,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "isAlwaysOnVpnLockdownEnabledBlocking",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.isAlwaysOnVpnLockdownEnabled(admin)
        } else {
            false
        }
    }

    suspend fun setTimeZone(
        context: Context,
        timeZoneId: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setTimeZone",
        metadata = "tz=$timeZoneId"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dpm.setTimeZone(admin, timeZoneId)
        }
    }

    fun setTimeZoneBlocking(
        context: Context,
        timeZoneId: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setTimeZoneBlocking",
        metadata = "tz=$timeZoneId"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dpm.setTimeZone(admin, timeZoneId)
        }
    }

    suspend fun setAutoTimeRequired(
        context: Context,
        required: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setAutoTimeRequired",
        metadata = "required=$required"
    ) { dpm, admin ->
        @Suppress("DEPRECATION")
        dpm.setAutoTimeRequired(admin, required)
    }

    fun setAutoTimeRequiredBlocking(
        context: Context,
        required: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setAutoTimeRequiredBlocking",
        metadata = "required=$required"
    ) { dpm, admin ->
        @Suppress("DEPRECATION")
        dpm.setAutoTimeRequired(admin, required)
    }

    suspend fun setAutoTimeEnabled(
        context: Context,
        enabled: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setAutoTimeEnabled",
        metadata = "enabled=$enabled"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dpm.setAutoTimeEnabled(admin, enabled)
        }
    }

    fun setAutoTimeEnabledBlocking(
        context: Context,
        enabled: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setAutoTimeEnabledBlocking",
        metadata = "enabled=$enabled"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dpm.setAutoTimeEnabled(admin, enabled)
        }
    }

    suspend fun setAutoTimeZoneEnabled(
        context: Context,
        enabled: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setAutoTimeZoneEnabled",
        metadata = "enabled=$enabled"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dpm.setAutoTimeZoneEnabled(admin, enabled)
        }
    }

    fun setAutoTimeZoneEnabledBlocking(
        context: Context,
        enabled: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setAutoTimeZoneEnabledBlocking",
        metadata = "enabled=$enabled"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            dpm.setAutoTimeZoneEnabled(admin, enabled)
        }
    }

    fun setGlobalSettingBlocking(
        context: Context,
        setting: String,
        value: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setGlobalSettingBlocking",
        metadata = "setting=$setting"
    ) { dpm, admin ->
        @Suppress("DEPRECATION")
        dpm.setGlobalSetting(admin, setting, value)
    }
}
