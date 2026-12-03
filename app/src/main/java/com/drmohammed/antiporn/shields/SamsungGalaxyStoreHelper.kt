package com.drmohammed.antiporn.shields

import android.content.Context
import android.content.RestrictionEntry
import android.content.RestrictionsManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Helper for managing Galaxy Store visibility on Samsung Android 16 (One UI 8.5+ / Knox 3.13+)
 * Device Owner devices via Knox Service Plugin (KSP) Managed Configurations.
 */
object SamsungGalaxyStoreHelper {

    private const val TAG = "SamsungGalaxyStoreHelper"

    const val KSP_PACKAGE = "com.samsung.android.knox.kpu"
    const val GALAXY_STORE_PACKAGE = "com.sec.android.app.samsungapps"
    const val KSP_PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=com.samsung.android.knox.kpu"
    private const val ONE_UI_8_5_SEM_PLATFORM_INT = 170500

    private val reconcileLock = Any()

    /**
     * Checks whether the current device is affected by Samsung's Knox 3.13+ / One UI 8.5+
     * default hiding of Galaxy Store on Device Owner devices.
     */
    fun isDeviceAffectedByKnoxGalaxyStoreLock(context: Context): Boolean {
        if (!OemProvisioningHelper.isSamsung()) return false
        if (Build.VERSION.SDK_INT < 36) return false

        val semPlatformInt = runCatching {
            Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
        }.getOrNull()

        if (semPlatformInt != null && semPlatformInt >= ONE_UI_8_5_SEM_PLATFORM_INT) {
            return true
        }

        if (Build.VERSION.SDK_INT >= 37) {
            return true
        }

        return isGalaxyStoreLockedInLauncher(context)
    }

    private fun isGalaxyStoreLockedInLauncher(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        val isPresent = try {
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
            Timber.tag(TAG).w(e, "Failed checking Galaxy Store package presence")
            false
        }

        if (!isPresent) return false

        val isHidden = SafeDpmGateway.isApplicationHiddenBlocking(context, GALAXY_STORE_PACKAGE)
            .getOrNull() == true
        if (isHidden) return false

        val enabledState = runCatching { pm.getApplicationEnabledSetting(GALAXY_STORE_PACKAGE) }
            .onFailure { Timber.tag(TAG).w(it, "Failed checking Galaxy Store enabled state") }
            .getOrNull()
        val isEnabled = enabledState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if (!isEnabled) return false

        return pm.getLaunchIntentForPackage(GALAXY_STORE_PACKAGE) == null
    }

    /**
     * Checks whether Knox Service Plugin (KSP) is installed on the device.
     */
    fun isKspInstalled(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(KSP_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(KSP_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking KSP installation state")
            false
        }
    }

    /**
     * Reconciles the Galaxy Store visibility policy via KSP Managed Configurations.
     */
    fun reconcilePolicy(context: Context, showGalaxyStore: Boolean) {
        val appContext = context.applicationContext
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return
        if (!isDeviceAffectedByKnoxGalaxyStoreLock(appContext)) return

        synchronized(reconcileLock) {
            if (!isKspInstalled(appContext)) {
                Timber.tag(TAG).i("KSP ($KSP_PACKAGE) is not installed; skipping Galaxy Store policy push (show=$showGalaxyStore)")
                BlackBoxRecorder.recordDpm(
                    context = appContext,
                    action = "KSP_GALAXY_STORE_POLICY_SKIPPED",
                    latencyMs = 0L,
                    isSuccess = true,
                    details = "reason=ksp_not_installed, showGalaxyStore=$showGalaxyStore"
                )
                return
            }

            val startMs = SystemClock.elapsedRealtime()
            try {
                val rm = appContext.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager
                val entries = rm?.getManifestRestrictions(KSP_PACKAGE).orEmpty()
                val buildResult = buildKspRestrictionsBundle(entries, showGalaxyStore)

                val dpmResult = SafeDpmGateway.setApplicationRestrictionsBlocking(
                    appContext,
                    KSP_PACKAGE,
                    buildResult.bundle
                )
                val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)

                if (dpmResult.isSuccess) {
                    Timber.tag(TAG).i("Applied KSP Galaxy Store policy: show=$showGalaxyStore, keys=${buildResult.usedKeys}")
                    BlackBoxRecorder.recordDpm(
                        context = appContext,
                        action = "KSP_GALAXY_STORE_POLICY_APPLIED",
                        latencyMs = latencyMs,
                        isSuccess = true,
                        details = "pkg=$KSP_PACKAGE, show=$showGalaxyStore, keys=${buildResult.usedKeys}, value=${buildResult.selectedValue}"
                    )
                } else {
                    val errMsg = (dpmResult as? DpmExecutionResult.Failure)?.message ?: "unknown error"
                    Timber.tag(TAG).w("Failed applying KSP Galaxy Store policy: $errMsg")
                    BlackBoxRecorder.recordDpm(
                        context = appContext,
                        action = "KSP_GALAXY_STORE_POLICY_FAILED",
                        latencyMs = latencyMs,
                        isSuccess = false,
                        details = "pkg=$KSP_PACKAGE, show=$showGalaxyStore, keys=${buildResult.usedKeys}",
                        error = errMsg
                    )
                }
            } catch (e: Exception) {
                val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                Timber.tag(TAG).e(e, "Exception while reconciling KSP Galaxy Store policy")
                BlackBoxRecorder.recordDpm(
                    context = appContext,
                    action = "KSP_GALAXY_STORE_POLICY_ERROR",
                    latencyMs = latencyMs,
                    isSuccess = false,
                    details = "pkg=$KSP_PACKAGE, show=$showGalaxyStore",
                    error = e.message ?: e::class.java.simpleName
                )
            }
        }
    }

    internal data class KspBundleBuildResult(
        val bundle: Bundle,
        val usedKeys: String,
        val selectedValue: String
    )

    @VisibleForTesting
    internal fun buildKspRestrictionsBundle(
        entries: List<RestrictionEntry>,
        showGalaxyStore: Boolean
    ): KspBundleBuildResult {
        val rootBundle = Bundle()
        val usedKeys = mutableListOf<String>()

        // 1. Set profileName (with state-dependent suffix so KSP re-applies on toggle)
        val profileEntry = findProfileNameEntry(entries)
        val profileKey = profileEntry?.key?.takeIf { it.isNotBlank() } ?: "profileName"
        val profileValue = if (showGalaxyStore) "Hisn_GalaxyStore_Show_v1" else "Hisn_GalaxyStore_Hide_v1"
        rootBundle.putString(profileKey, profileValue)
        usedKeys.add(profileKey)

        // 2. Locate Show Galaxy Store entry and its parent bundle chain
        val targetMatch = findGalaxyStoreEntryWithPath(entries, emptyList())
        val targetKey = targetMatch?.targetEntry?.key?.takeIf { it.isNotBlank() }
        if (targetMatch != null && targetKey != null) {
            val (path, targetEntry, siblingEntries) = targetMatch
            val selectedValue = resolveChoiceValue(targetEntry, showGalaxyStore)

            val leafBundle = Bundle()
            // Enable application management controls in the same bundle
            val enableEntry = findEnableControlsEntry(siblingEntries, targetKey)
            val enableKey = enableEntry?.key?.takeIf { it.isNotBlank() } ?: "enableAppManagement"
            leafBundle.putBoolean(enableKey, true)
            usedKeys.add("$enableKey=true")

            if (targetEntry.type == RestrictionEntry.TYPE_BOOLEAN) {
                leafBundle.putBoolean(targetKey, showGalaxyStore)
            } else {
                leafBundle.putString(targetKey, selectedValue)
            }
            usedKeys.add("${path.joinToString(".")}.$targetKey=$selectedValue")

            // Wrap leafBundle inside ancestor bundles from innermost to outermost
            var currentBundle = leafBundle
            for (i in path.indices.reversed()) {
                val wrapper = Bundle()
                wrapper.putBundle(path[i], currentBundle)
                currentBundle = wrapper
            }
            rootBundle.putAll(currentBundle)

            return KspBundleBuildResult(
                bundle = rootBundle,
                usedKeys = usedKeys.joinToString(","),
                selectedValue = selectedValue
            )
        }

        // Fallback if manifest restrictions could not be parsed
        val fallbackValue = if (showGalaxyStore) "Show" else "None"
        val appManagementBundle = Bundle().apply {
            putBoolean("enableAppManagement", true)
            putString("showGalaxyStore", fallbackValue)
        }
        val doPoliciesBundle = Bundle().apply {
            putBundle("appManagement", appManagementBundle)
        }
        rootBundle.putBundle("doPolicies", doPoliciesBundle)
        usedKeys.add("fallback:doPolicies.appManagement.showGalaxyStore=$fallbackValue")

        return KspBundleBuildResult(
            bundle = rootBundle,
            usedKeys = usedKeys.joinToString(","),
            selectedValue = fallbackValue
        )
    }

    private fun findProfileNameEntry(entries: List<RestrictionEntry>): RestrictionEntry? {
        for (entry in entries) {
            val key = entry.key.orEmpty()
            val title = entry.title.orEmpty()
            if (key.equals("profileName", ignoreCase = true) ||
                key.equals("profile_name", ignoreCase = true) ||
                (key.contains("profile", ignoreCase = true) && key.contains("name", ignoreCase = true)) ||
                (title.contains("profile", ignoreCase = true) && title.contains("name", ignoreCase = true))
            ) {
                return entry
            }
        }
        return null
    }

    private data class GalaxyStoreEntryMatch(
        val bundlePath: List<String>,
        val targetEntry: RestrictionEntry,
        val siblingEntries: List<RestrictionEntry>
    )

    private fun findGalaxyStoreEntryWithPath(
        entries: List<RestrictionEntry>,
        currentPath: List<String>
    ): GalaxyStoreEntryMatch? {
        for (entry in entries) {
            val key = entry.key.orEmpty()
            val title = entry.title.orEmpty()
            val isGalaxyStoreEntry = isGalaxyStoreKeyOrTitle(key) || isGalaxyStoreKeyOrTitle(title)
            if (isGalaxyStoreEntry && entry.type != RestrictionEntry.TYPE_BUNDLE && entry.type != RestrictionEntry.TYPE_BUNDLE_ARRAY) {
                return GalaxyStoreEntryMatch(
                    bundlePath = currentPath,
                    targetEntry = entry,
                    siblingEntries = entries
                )
            }

            val children = entry.restrictions?.toList().orEmpty()
            if (children.isNotEmpty()) {
                val nextPath = if (key.isNotBlank()) currentPath + key else currentPath
                val match = findGalaxyStoreEntryWithPath(children, nextPath)
                if (match != null) return match
            }
        }
        return null
    }

    @VisibleForTesting
    internal fun isGalaxyStoreKeyOrTitle(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return lower.contains("galaxystore") ||
            lower.contains("galaxy store") ||
            lower.contains("galaxy_store") ||
            lower.contains("samsungapps")
    }

    private fun findEnableControlsEntry(
        siblings: List<RestrictionEntry>,
        targetKey: String?
    ): RestrictionEntry? {
        return siblings.firstOrNull { entry ->
            entry.key != targetKey &&
                entry.type == RestrictionEntry.TYPE_BOOLEAN &&
                (
                    entry.key?.contains("enable", ignoreCase = true) == true ||
                        entry.title?.contains("enable", ignoreCase = true) == true
                    )
        } ?: siblings.firstOrNull { entry ->
            entry.key != targetKey && entry.type == RestrictionEntry.TYPE_BOOLEAN
        }
    }

    @VisibleForTesting
    internal fun resolveChoiceValue(entry: RestrictionEntry, showGalaxyStore: Boolean): String {
        val values = entry.choiceValues?.filterNotNull().orEmpty()
        val labels = entry.choiceEntries?.filterNotNull().orEmpty()
        return resolveChoiceValues(values, labels, showGalaxyStore)
    }

    @VisibleForTesting
    internal fun resolveChoiceValues(
        values: List<String>,
        labels: List<String>,
        showGalaxyStore: Boolean
    ): String {
        if (showGalaxyStore) {
            for (i in values.indices) {
                val v = values[i]
                val l = labels.getOrNull(i).orEmpty()
                if (v.equals("Show", ignoreCase = true) || l.equals("Show", ignoreCase = true)) {
                    return v
                }
            }
            for (i in values.indices) {
                val v = values[i]
                val l = labels.getOrNull(i).orEmpty()
                if (v.contains("show", ignoreCase = true) || l.contains("show", ignoreCase = true)) {
                    return v
                }
            }
            return "Show"
        } else {
            val hideCandidates = listOf("none", "hide", "default", "do not", "disable")
            for (candidate in hideCandidates) {
                for (i in values.indices) {
                    val v = values[i]
                    val l = labels.getOrNull(i).orEmpty()
                    if (v.equals(candidate, ignoreCase = true) || l.equals(candidate, ignoreCase = true)) {
                        return v
                    }
                }
            }
            for (candidate in hideCandidates) {
                for (i in values.indices) {
                    val v = values[i]
                    val l = labels.getOrNull(i).orEmpty()
                    if (v.contains(candidate, ignoreCase = true) || l.contains(candidate, ignoreCase = true)) {
                        return v
                    }
                }
            }
            return values.firstOrNull() ?: "None"
        }
    }
}
