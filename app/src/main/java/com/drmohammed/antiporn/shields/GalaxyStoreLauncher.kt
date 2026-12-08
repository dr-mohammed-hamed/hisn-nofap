package com.drmohammed.antiporn.shields

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import timber.log.Timber

enum class GalaxyStoreLaunchOutcome {
    LAUNCHED,
    BLOCKED_BY_CURFEW,
    NOT_INSTALLED,
    FAILED
}

data class GalaxyStoreLaunchResult(
    val outcome: GalaxyStoreLaunchOutcome,
    val strategyUsed: String = ""
)

/**
 * Multi-strategy launcher for Samsung Galaxy Store on One UI 8.5+ / Android 16-17 Device Owner
 * devices where Samsung hides the standard CATEGORY_LAUNCHER entry.
 */
object GalaxyStoreLauncher {

    private const val TAG = "GalaxyStoreLauncher"
    const val GALAXY_STORE_PACKAGE = SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE

    internal val DEEP_LINK_STRATEGIES: List<Pair<String, String>> = listOf(
        "deeplink_mainpage" to "samsungapps://MainPage",
        "deeplink_update_apps" to "samsungapps://UpdateApps",
        "deeplink_my_apps" to "samsungapps://MyApps",
        "deeplink_product_detail" to "samsungapps://ProductDetail/com.samsung.android.goodlock",
        "https_appquery" to "https://apps.samsung.com/appquery/appDetail.as?appId=com.samsung.android.goodlock"
    )

    internal val KNOWN_ACTIVITY_CANDIDATES: List<String> = listOf(
        "com.sec.android.app.samsungapps.SamsungAppsMainActivity",
        "com.sec.android.app.samsungapps.Main",
        "com.sec.android.app.samsungapps.deeplink.DeepLinkActivity",
        "com.sec.android.app.samsungapps.UpdateCheckActivity"
    )

    internal val SHOW_APP_INFO_TARGET_CANDIDATES: List<String> = listOf(
        "com.samsung.android.app.notes",
        "com.sec.android.gallery3d",
        "com.sec.android.app.myfiles",
        "com.samsung.android.voc",
        "com.sec.android.app.clockpackage",
        "com.samsung.android.calendar",
        "com.samsung.android.messaging",
        "com.sec.android.app.popupcalculator",
        "com.sec.android.app.sbrowser"
    )

    fun isGalaxyStorePresent(context: Context): Boolean {
        val pm = (context.applicationContext ?: context).packageManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    GALAXY_STORE_PACKAGE,
                    PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(GALAXY_STORE_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed checking Galaxy Store presence")
            false
        }
    }

    /**
     * Determines whether the Galaxy Store shortcut card should be shown in Other Settings.
     * Call on Dispatchers.IO.
     */
    fun shouldShowGalaxyStoreCard(context: Context): Boolean {
        if (!OemProvisioningHelper.isSamsung()) return false
        if (!isGalaxyStorePresent(context)) return false
        val appContext = context.applicationContext ?: context
        if (SamsungGalaxyStoreHelper.isDeviceAffectedByKnoxGalaxyStoreLock(appContext)) return true
        return try {
            appContext.packageManager?.getLaunchIntentForPackage(GALAXY_STORE_PACKAGE) == null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed checking Galaxy Store launch intent")
            false
        }
    }

    /**
     * Checks whether Galaxy Store is currently blocked by Curfew/Fortress/Blacklist or suspended/hidden by DPM.
     * Fails closed on any error or DPM failure. Call on Dispatchers.IO.
     */
    fun isBlockedByPolicyOrSuspension(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return try {
            when (val suspendedRes = SafeDpmGateway.isPackageSuspendedBlocking(appContext, GALAXY_STORE_PACKAGE)) {
                is DpmExecutionResult.Success -> if (suspendedRes.data) return true
                is DpmExecutionResult.Failure -> {
                    Timber.tag(TAG).w("Failed checking Galaxy Store suspension; failing closed: %s", suspendedRes.message)
                    return true
                }
            }

            when (val hiddenRes = SafeDpmGateway.isApplicationHiddenBlocking(appContext, GALAXY_STORE_PACKAGE)) {
                is DpmExecutionResult.Success -> if (hiddenRes.data) return true
                is DpmExecutionResult.Failure -> {
                    Timber.tag(TAG).w("Failed checking Galaxy Store hidden state; failing closed: %s", hiddenRes.message)
                    return true
                }
            }

            val policy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
            val profile = EffectiveRestrictionResolver.resolve(appContext, policy = policy)
            profile.shouldRestrictAppStoresAndSearch ||
                profile.isPackageTargeted(GALAXY_STORE_PACKAGE, policy.customBlacklistPackages)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed resolving Galaxy Store policy/suspension; failing closed")
            true
        }
    }

    /**
     * Builds ordered candidate intents to launch Galaxy Store.
     */
    fun buildCandidateIntents(context: Context): List<Pair<String, Intent>> {
        val appContext = context.applicationContext ?: context
        val pm = appContext.packageManager
        val candidates = mutableListOf<Pair<String, Intent>>()

        // 1. Standard launch intent (if Samsung/KSP unhid it)
        try {
            pm?.getLaunchIntentForPackage(GALAXY_STORE_PACKAGE)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                candidates.add("standard_launcher" to intent)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed querying standard Galaxy Store launch intent")
        }

        // 2. AOSP App Info -> Store Details intent (unblocked on Samsung One UI 8.5+ / Android 16-17 DO)
        val showAppInfoIntent = buildShowAppInfoIntent(pm)
        val targetPkg = showAppInfoIntent.getStringExtra(Intent.EXTRA_PACKAGE_NAME).orEmpty()
        candidates.add("action_show_app_info:$targetPkg" to showAppInfoIntent)

        // 3. SamsungApps deep links & appquery URL explicitly targeted to Galaxy Store
        for ((name, uriStr) in DEEP_LINK_STRATEGIES) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                setPackage(GALAXY_STORE_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            candidates.add(name to intent)
        }

        // 3. Explicit known activity components
        for (className in KNOWN_ACTIVITY_CANDIDATES) {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(GALAXY_STORE_PACKAGE, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            candidates.add("explicit_${className.substringAfterLast('.')}" to intent)
        }

        // 4. Dynamic fallback: exported activities with no custom permission
        val exportedActivities = discoverExportedActivities(pm)
        for (className in exportedActivities) {
            if (KNOWN_ACTIVITY_CANDIDATES.contains(className)) continue
            val intent = Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(GALAXY_STORE_PACKAGE, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            candidates.add("discovered_${className.substringAfterLast('.')}" to intent)
        }

        return candidates
    }

    @VisibleForTesting
    internal fun resolveShowAppInfoTargetPackage(pm: PackageManager?): String {
        if (pm == null) return SHOW_APP_INFO_TARGET_CANDIDATES.first()
        var firstInstalledFallback: String? = null
        for (pkg in SHOW_APP_INFO_TARGET_CANDIDATES) {
            val isInstalled = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                true
            }.getOrDefault(false)
            if (!isInstalled) continue
            if (firstInstalledFallback == null) {
                firstInstalledFallback = pkg
            }
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(pkg).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(pkg)
                }
            }.getOrNull()
            if (installer == GALAXY_STORE_PACKAGE) {
                return pkg
            }
        }
        return firstInstalledFallback ?: SHOW_APP_INFO_TARGET_CANDIDATES.first()
    }

    internal fun buildShowAppInfoIntent(pm: PackageManager?): Intent {
        val targetPkg = resolveShowAppInfoTargetPackage(pm)
        val probeIntent = Intent(Intent.ACTION_SHOW_APP_INFO).setPackage(GALAXY_STORE_PACKAGE)
        val resolvedInfo = runCatching {
            if (pm == null) {
                null
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(probeIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(probeIntent, 0)
            }
        }.getOrNull()

        return Intent(Intent.ACTION_SHOW_APP_INFO).apply {
            val activityInfo = resolvedInfo?.activityInfo
            if (activityInfo != null &&
                !activityInfo.packageName.isNullOrBlank() &&
                !activityInfo.name.isNullOrBlank()
            ) {
                component = ComponentName(activityInfo.packageName, activityInfo.name)
            } else {
                setPackage(GALAXY_STORE_PACKAGE)
            }
            putExtra(Intent.EXTRA_PACKAGE_NAME, targetPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Verifies policy/suspension and attempts to launch Galaxy Store using the ordered candidate strategy list.
     * Must be called on Dispatchers.IO.
     */
    fun launchNow(context: Context): GalaxyStoreLaunchResult {
        val appContext = context.applicationContext ?: context
        if (isBlockedByPolicyOrSuspension(appContext)) {
            return GalaxyStoreLaunchResult(GalaxyStoreLaunchOutcome.BLOCKED_BY_CURFEW)
        }
        if (!isGalaxyStorePresent(appContext)) {
            return GalaxyStoreLaunchResult(GalaxyStoreLaunchOutcome.NOT_INSTALLED)
        }

        val candidates = buildCandidateIntents(appContext)
        val attemptedErrors = mutableListOf<String>()
        for ((strategy, intent) in candidates) {
            val started = try {
                appContext.startActivity(intent)
                true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                attemptedErrors.add("$strategy:${e::class.java.simpleName}")
                false
            }
            if (started) {
                Timber.tag(TAG).i("Opened Galaxy Store using strategy=%s", strategy)
                BlackBoxRecorder.recordDpm(
                    context = appContext,
                    action = "GALAXY_STORE_LAUNCH_ATTEMPT",
                    latencyMs = 0L,
                    isSuccess = true,
                    details = "strategy=$strategy"
                )
                return GalaxyStoreLaunchResult(GalaxyStoreLaunchOutcome.LAUNCHED, strategy)
            }
        }

        val summary = attemptedErrors.take(8).joinToString(",")
        Timber.tag(TAG).w("All Galaxy Store launch strategies failed: %s", summary)
        BlackBoxRecorder.recordDpm(
            context = appContext,
            action = "GALAXY_STORE_LAUNCH_ATTEMPT",
            latencyMs = 0L,
            isSuccess = false,
            details = "failed=$summary"
        )
        return GalaxyStoreLaunchResult(GalaxyStoreLaunchOutcome.FAILED, summary)
    }

    @VisibleForTesting
    internal fun discoverExportedActivities(pm: PackageManager?): List<String> {
        if (pm == null) return emptyList()
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    GALAXY_STORE_PACKAGE,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(GALAXY_STORE_PACKAGE, PackageManager.GET_ACTIVITIES)
            }
            pkgInfo.activities
                ?.filter { it.exported && it.enabled && it.permission.isNullOrBlank() }
                ?.mapNotNull { it.name?.takeIf { n -> n.isNotBlank() } }
                ?.sortedByDescending { name ->
                    when {
                        name.contains("Main", ignoreCase = true) -> 3
                        name.contains("DeepLink", ignoreCase = true) -> 2
                        name.contains("Update", ignoreCase = true) -> 1
                        else -> 0
                    }
                }
                ?.take(4)
                .orEmpty()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).d(e, "Could not inspect Galaxy Store exported activities")
            emptyList()
        }
    }
}
