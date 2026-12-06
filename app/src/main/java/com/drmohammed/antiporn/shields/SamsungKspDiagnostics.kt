package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

data class SamsungKspDiagnosticSnapshot(
    val isSamsung: Boolean,
    val affectedByKnoxLock: Boolean,
    val semPlatformInt: Int?,
    val policyShowGalaxyStore: Boolean,
    val kspInstalled: Boolean,
    val kspVersion: String,
    val kspStopped: Boolean?,
    val kspBatteryExempt: Boolean?,
    val kspStoredProfile: String,
    val kspStoredShowValue: String,
    val kspStoredDebugMode: Boolean?,
    val storePresent: Boolean,
    val storeInstalledForUser0: Boolean,
    val storeHidden: Boolean?,
    val storeEnabledSetting: Int?,
    val storeLaunchable: Boolean
) {
    fun formatKspStatusLine(): String {
        if (!kspInstalled) {
            return "NOT_INSTALLED (affected=$affectedByKnoxLock, semPlatform=${semPlatformInt ?: "null"}, policyShow=$policyShowGalaxyStore)"
        }
        return "installed=true, ver=$kspVersion, stopped=${kspStopped ?: "unknown"}, batteryExempt=${kspBatteryExempt ?: "unknown"}, profile=$kspStoredProfile, val=$kspStoredShowValue, debug=${kspStoredDebugMode ?: false}, semPlatform=${semPlatformInt ?: "null"}, policyShow=$policyShowGalaxyStore"
    }

    fun formatGalaxyStoreLine(): String {
        return "present=$storePresent, installedUser0=$storeInstalledForUser0, hidden=${storeHidden ?: "unknown"}, enabledSetting=${storeEnabledSetting ?: "unknown"}, launchable=$storeLaunchable"
    }
}

object SamsungKspDiagnostics {
    private const val TAG = "SamsungKspDiagnostics"

    internal data class KspBundleDiagnostics(
        val profileName: String,
        val showValue: String,
        val debugMode: Boolean?
    )

    fun capture(context: Context, policyShowGalaxyStore: Boolean): SamsungKspDiagnosticSnapshot {
        val appContext = context.applicationContext ?: context
        val isSamsung = OemProvisioningHelper.isSamsung()
        val pm = appContext.packageManager
        val semPlatformInt = runCatching {
            Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
        }.onFailure {
            if (it !is NoSuchFieldException) Timber.tag(TAG).w(it, "Failed reading SEM_PLATFORM_INT")
        }.getOrNull()
        val affected = SamsungGalaxyStoreHelper.isDeviceAffectedByKnoxGalaxyStoreLock(appContext)
        val kspPkg = SamsungGalaxyStoreHelper.KSP_PACKAGE
        val storePkg = SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE

        val kspInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm?.getPackageInfo(kspPkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm?.getPackageInfo(kspPkg, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking KSP package info")
            null
        }
        val kspInstalled = kspInfo != null
        val kspVersion = if (kspInfo != null) {
            val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                kspInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                kspInfo.versionCode.toLong()
            }
            "${kspInfo.versionName ?: "?"} ($vCode)"
        } else {
            "NONE"
        }
        val kspStopped = if (kspInstalled) {
            SamsungGalaxyStoreHelper.isPackageStopped(appContext, kspPkg)
        } else {
            null
        }
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val kspBatteryExempt = if (kspInstalled && powerManager != null) {
            runCatching { powerManager.isIgnoringBatteryOptimizations(kspPkg) }
                .onFailure { Timber.tag(TAG).w(it, "Failed checking KSP battery exemption") }
                .getOrNull()
        } else {
            null
        }

        val existingBundle = if (kspInstalled && SafeDpmGateway.isDeviceOwner(appContext)) {
            SafeDpmGateway.getApplicationRestrictionsBlocking(appContext, kspPkg).getOrNull()
        } else {
            null
        }
        val bundleDiag = extractBundleDiagnostics(existingBundle)

        val storePresent = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm?.getPackageInfo(
                    storePkg,
                    PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                ) != null
            } else {
                @Suppress("DEPRECATION")
                pm?.getPackageInfo(storePkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) != null
            }
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking Galaxy Store presence")
            false
        }
        val storeInstalledForUser0 = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm?.getApplicationInfo(storePkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm?.getApplicationInfo(storePkg, 0)
            }
            info != null && (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking Galaxy Store FLAG_INSTALLED")
            false
        }
        val storeHidden = if (storePresent && SafeDpmGateway.isDeviceOwner(appContext)) {
            SafeDpmGateway.isApplicationHiddenBlocking(appContext, storePkg).getOrNull()
        } else {
            null
        }
        val storeEnabledSetting = if (storePresent) {
            runCatching { pm?.getApplicationEnabledSetting(storePkg) }
                .onFailure { Timber.tag(TAG).w(it, "Failed checking Galaxy Store enabled setting") }
                .getOrNull()
        } else {
            null
        }
        val storeLaunchable = runCatching {
            pm?.getLaunchIntentForPackage(storePkg) != null
        }.onFailure { Timber.tag(TAG).w(it, "Failed checking Galaxy Store launch intent") }
            .getOrDefault(false)

        return SamsungKspDiagnosticSnapshot(
            isSamsung = isSamsung,
            affectedByKnoxLock = affected,
            semPlatformInt = semPlatformInt,
            policyShowGalaxyStore = policyShowGalaxyStore,
            kspInstalled = kspInstalled,
            kspVersion = kspVersion,
            kspStopped = kspStopped,
            kspBatteryExempt = kspBatteryExempt,
            kspStoredProfile = bundleDiag.profileName,
            kspStoredShowValue = bundleDiag.showValue,
            kspStoredDebugMode = bundleDiag.debugMode,
            storePresent = storePresent,
            storeInstalledForUser0 = storeInstalledForUser0,
            storeHidden = storeHidden,
            storeEnabledSetting = storeEnabledSetting,
            storeLaunchable = storeLaunchable
        )
    }

    internal fun extractBundleDiagnostics(bundle: Bundle?): KspBundleDiagnostics {
        if (bundle == null) return KspBundleDiagnostics("NONE", "NONE", null)
        return extractBundleDiagnosticsFromMap(bundleToMap(bundle))
    }

    private const val MAX_RECURSION_DEPTH = 16

    @Suppress("DEPRECATION")
    private fun bundleToMap(bundle: Bundle, depth: Int = 0): Map<String, Any?> {
        if (depth > MAX_RECURSION_DEPTH) return emptyMap()
        val result = LinkedHashMap<String, Any?>()
        for (key in bundle.keySet()) {
            val value = bundle.get(key)
            result[key] = if (value is Bundle) bundleToMap(value, depth + 1) else value
        }
        return result
    }

    internal fun extractBundleDiagnosticsFromMap(root: Map<String, Any?>): KspBundleDiagnostics {
        if (root.isEmpty()) return KspBundleDiagnostics("NONE", "NONE", null)

        val profileName = (root["profileName"] as? String)
            ?: (root["profile_name"] as? String)
            ?: root.entries.firstOrNull { (k, v) ->
                v is String && k.contains("profile", ignoreCase = true) && k.contains("name", ignoreCase = true)
            }?.value as? String
            ?: "NONE"

        val doPolicies = root["doPolicies"] as? Map<*, *>
        val doAppMgmt = doPolicies?.get("doAppMgmt") as? Map<*, *>
        val primaryShow = doAppMgmt?.get("doAppMgmtShowGalaxyStoreApp")?.toString()
        val showValue = primaryShow ?: findShowGalaxyStoreValueRecursive(root) ?: "NONE"

        val rootVerbose = asBooleanLenient(root["verboseMode"]) ?: asBooleanLenient(root["verbose_mode"])
        val rootDebug = asBooleanLenient(root["debugMode"]) ?: asBooleanLenient(root["debug_mode"])
        val debugMode = listOfNotNull(rootVerbose, rootDebug)
            .takeIf { it.isNotEmpty() }
            ?.any { it }
            ?: findDebugModeRecursive(root)

        return KspBundleDiagnostics(
            profileName = profileName,
            showValue = showValue,
            debugMode = debugMode
        )
    }

    private fun findShowGalaxyStoreValueRecursive(map: Map<*, *>, depth: Int = 0): String? {
        if (depth > MAX_RECURSION_DEPTH) return null
        for ((k, v) in map) {
            val key = k as? String ?: continue
            if (v is Map<*, *>) {
                val nested = findShowGalaxyStoreValueRecursive(v, depth + 1)
                if (nested != null) return nested
            } else if (v != null && KspPolicySchemaMapper.isGalaxyStoreKeyOrTitle(key)) {
                return v.toString()
            }
        }
        return null
    }

    private fun findDebugModeRecursive(map: Map<*, *>, depth: Int = 0): Boolean? {
        if (depth > MAX_RECURSION_DEPTH) return null
        var found: Boolean? = null
        for ((k, v) in map) {
            val key = k as? String ?: continue
            val candidate = if (v is Map<*, *>) {
                findDebugModeRecursive(v, depth + 1)
            } else if (isDebugModeKey(key)) {
                asBooleanLenient(v)
            } else {
                null
            }
            if (candidate == true) return true
            if (candidate != null && found == null) {
                found = candidate
            }
        }
        return found
    }

    private fun isDebugModeKey(key: String): Boolean {
        return key.equals("verboseMode", ignoreCase = true) ||
            key.equals("verbose_mode", ignoreCase = true) ||
            key.equals("debugMode", ignoreCase = true) ||
            key.equals("debug_mode", ignoreCase = true) ||
            (key.contains("debug", ignoreCase = true) && key.contains("mode", ignoreCase = true))
    }

    private fun asBooleanLenient(value: Any?): Boolean? {
        return when (value) {
            is Boolean -> value
            is String -> when {
                value.equals("true", ignoreCase = true) -> true
                value.equals("false", ignoreCase = true) -> false
                else -> null
            }
            else -> null
        }
    }
}
