package com.drmohammed.antiporn.telemetry

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Captures standardized, low-noise Android Enterprise health invariants for Black Box reports.
 * Follows an anomaly-only model: healthy devices emit concise single-line summaries, while
 * stuck setup flags, unexpected restrictions, or disabled/hidden system packages surface immediately.
 */
data class DeviceEnterpriseHealthSnapshot(
    val userSetupComplete: Int?,
    val deviceProvisioned: Int?,
    val activeUserRestrictions: List<String>,
    val screenCaptureDisabled: Boolean?,
    val defaultHomePackage: String?,
    val externalStorageState: String,
    val isCurfewActive: Boolean,
    val dpmHiddenPackages: List<String>,
    val suspendedPackages: List<String>,
    val disabledSystemPackages: List<String>,
    val packageReadErrors: Int = 0
) {
    fun formatProvisioningStateLine(): String {
        val warn = if (userSetupComplete == 0 || deviceProvisioned == 0) "[WARN] " else ""
        return "${warn}user_setup_complete=${userSetupComplete ?: "unknown"}, device_provisioned=${deviceProvisioned ?: "unknown"}"
    }

    fun formatRestrictionsLine(): String {
        val restrictionsText = if (activeUserRestrictions.isEmpty()) {
            "NONE"
        } else {
            activeUserRestrictions.joinToString(", ")
        }
        val captureText = screenCaptureDisabled?.toString() ?: "unknown"
        return "screenCaptureDisabled=$captureText, restrictions=[$restrictionsText]"
    }

    fun formatLauncherAndStorageLine(): String {
        val home = defaultHomePackage?.takeIf { it.isNotBlank() } ?: "NONE"
        val storageWarn = if (externalStorageState != Environment.MEDIA_MOUNTED) "[WARN] " else ""
        return "home=$home, storage=${storageWarn}$externalStorageState"
    }

    fun formatPackageAnomaliesLine(maxItemsPerBucket: Int = MAX_REPORTED_PACKAGES): String {
        val hiddenPart = formatBucket("dpmHidden", dpmHiddenPackages, maxItemsPerBucket)
        val suspendedPart = if (isCurfewActive) {
            "curfewSuspended=${suspendedPackages.size}"
        } else {
            formatBucket("unexpectedSuspended", suspendedPackages, maxItemsPerBucket)
        }
        val disabledSysPart = formatBucket("disabledSystem", disabledSystemPackages, maxItemsPerBucket)
        val base = "$hiddenPart ; $suspendedPart ; $disabledSysPart"
        return if (packageReadErrors > 0) "$base ; readErrors=$packageReadErrors" else base
    }

    private fun formatBucket(label: String, items: List<String>, cap: Int): String {
        if (items.isEmpty()) return "$label=0"
        val shown = items.take(cap).joinToString(", ")
        val suffix = if (items.size > cap) ", +${items.size - cap} more" else ""
        return "$label=${items.size} [$shown$suffix]"
    }

    companion object {
        const val MAX_REPORTED_PACKAGES = 15
    }
}

object DeviceEnterpriseHealthDiagnostics {

    private const val TAG = "AntiPorn_EnterpriseDiag"

    internal data class PackageInspectionRow(
        val packageName: String,
        val isSystem: Boolean,
        val isEnabled: Boolean,
        val isInstalledForUser: Boolean,
        val isDpmHidden: Boolean,
        val isDpmSuspended: Boolean
    )

    fun capture(
        context: Context,
        isCurfewActive: Boolean
    ): DeviceEnterpriseHealthSnapshot {
        val appContext = context.applicationContext ?: context
        val isDo = SafeDpmGateway.isDeviceOwner(appContext)

        val setupComplete = runCatching {
            Settings.Secure.getInt(appContext.contentResolver, "user_setup_complete")
        }.onFailure {
            Timber.tag(TAG).d(it, "Unable to read user_setup_complete")
        }.getOrNull()

        val provisioned = runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.DEVICE_PROVISIONED)
        }.onFailure {
            Timber.tag(TAG).d(it, "Unable to read device_provisioned")
        }.getOrNull()

        val activeRestrictions = if (isDo) {
            runCatching {
                val bundle = SafeDpmGateway.getUserRestrictionsBlocking(appContext).getOrNull()
                bundle?.keySet()
                    ?.filter { key -> bundle.getBoolean(key, false) }
                    ?.sorted()
                    .orEmpty()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val screenCaptureDisabled = if (isDo) {
            SafeDpmGateway.isScreenCaptureDisabledBlocking(appContext).getOrNull()
        } else {
            null
        }

        val defaultHome = resolveDefaultHomePackage(appContext.packageManager)
        val storageState = runCatching { Environment.getExternalStorageState() }
            .getOrDefault("unknown")

        val (rows, readErrors) = inspectInstalledPackages(appContext, isDo)
        return buildSnapshot(
            userSetupComplete = setupComplete,
            deviceProvisioned = provisioned,
            activeUserRestrictions = activeRestrictions,
            screenCaptureDisabled = screenCaptureDisabled,
            defaultHomePackage = defaultHome,
            externalStorageState = storageState,
            isCurfewActive = isCurfewActive,
            packages = rows,
            packageReadErrors = readErrors
        )
    }

    @VisibleForTesting
    internal fun buildSnapshot(
        userSetupComplete: Int?,
        deviceProvisioned: Int?,
        activeUserRestrictions: List<String>,
        screenCaptureDisabled: Boolean?,
        defaultHomePackage: String?,
        externalStorageState: String,
        isCurfewActive: Boolean,
        packages: List<PackageInspectionRow>,
        packageReadErrors: Int = 0
    ): DeviceEnterpriseHealthSnapshot {
        val dpmHidden = mutableListOf<String>()
        val suspended = mutableListOf<String>()
        val disabledSystem = mutableListOf<String>()

        for (row in packages) {
            if (row.isDpmHidden) {
                dpmHidden.add(row.packageName)
            }
            if (row.isDpmSuspended) {
                suspended.add(row.packageName)
            }
            if (row.isSystem && (!row.isEnabled || !row.isInstalledForUser) && !row.isDpmHidden) {
                disabledSystem.add(row.packageName)
            }
        }

        return DeviceEnterpriseHealthSnapshot(
            userSetupComplete = userSetupComplete,
            deviceProvisioned = deviceProvisioned,
            activeUserRestrictions = activeUserRestrictions.sorted(),
            screenCaptureDisabled = screenCaptureDisabled,
            defaultHomePackage = defaultHomePackage,
            externalStorageState = externalStorageState,
            isCurfewActive = isCurfewActive,
            dpmHiddenPackages = dpmHidden.sorted(),
            suspendedPackages = suspended.sorted(),
            disabledSystemPackages = disabledSystem.sorted(),
            packageReadErrors = packageReadErrors
        )
    }

    private fun resolveDefaultHomePackage(pm: PackageManager): String? {
        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(homeIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved?.activityInfo?.packageName
        }.getOrNull()
    }

    private fun inspectInstalledPackages(context: Context, isDo: Boolean): Pair<List<PackageInspectionRow>, Int> {
        val pm = context.packageManager
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed inspecting installed packages for diagnostics")
        }.getOrNull() ?: return emptyList<PackageInspectionRow>() to 1

        var readErrors = 0
        val rows = installed.mapNotNull { info ->
            val pkg = info.packageName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isInstalled = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            val isDpmHidden = if (isDo) {
                val res = SafeDpmGateway.isApplicationHiddenBlocking(context, pkg)
                if (!res.isSuccess) readErrors++
                res.getOrNull() == true
            } else {
                false
            }
            val isDpmSuspended = if (isDo && isInstalled && info.enabled && !isDpmHidden) {
                val res = SafeDpmGateway.isPackageSuspendedBlocking(context, pkg)
                if (!res.isSuccess) readErrors++
                res.getOrNull() == true
            } else {
                false
            }
            PackageInspectionRow(
                packageName = pkg,
                isSystem = isSystem,
                isEnabled = info.enabled,
                isInstalledForUser = isInstalled,
                isDpmHidden = isDpmHidden,
                isDpmSuspended = isDpmSuspended
            )
        }
        return rows to readErrors
    }
}
