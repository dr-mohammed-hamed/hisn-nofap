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
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    private val reconcileGeneration = AtomicLong(0L)
    private val retryCounter = AtomicLong(0L)
    private val pendingDebugPush = AtomicBoolean(false)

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
    fun reconcilePolicy(
        context: Context,
        showGalaxyStore: Boolean,
        forceDebugMode: Boolean = false
    ) {
        reconcilePolicyInternal(context, showGalaxyStore, forceDebugMode)
    }

    /**
     * If Galaxy Store is already launchable and KSP still has debug/verbose mode stored in its
     * restrictions bundle, pushes a clean non-debug policy and clears any temporary DNS bypass.
     */
    fun clearDebugModeIfStoreVisible(context: Context, policyShowGalaxyStore: Boolean): Boolean {
        if (!policyShowGalaxyStore) return false
        val appContext = context.applicationContext ?: context
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return false
        if (!isKspInstalled(appContext)) return false
        val storeLaunchable = runCatching {
            appContext.packageManager?.getLaunchIntentForPackage(GALAXY_STORE_PACKAGE) != null
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed checking Galaxy Store launch intent")
        }.getOrDefault(false)
        if (!storeLaunchable) return false

        KspDnsBypassManager.clear(appContext, reconcileVpn = true)
        val existingBundle = SafeDpmGateway.getApplicationRestrictionsBlocking(appContext, KSP_PACKAGE)
            .getOrNull()
        val diag = SamsungKspDiagnostics.extractBundleDiagnostics(existingBundle)
        if (diag.debugMode != true) return false

        Timber.tag(TAG).i("Galaxy Store is now launchable; disabling KSP debugMode cleanly")
        return reconcilePolicyInternal(appContext, showGalaxyStore = true, forceDebugMode = false)
    }

    private fun reconcilePolicyInternal(
        context: Context,
        showGalaxyStore: Boolean,
        forceDebugMode: Boolean
    ): Boolean {
        val appContext = context.applicationContext ?: context
        if (!SafeDpmGateway.isDeviceOwner(appContext)) return false
        if (!isDeviceAffectedByKnoxGalaxyStoreLock(appContext)) return false

        if (forceDebugMode) pendingDebugPush.set(true)
        val myGeneration = reconcileGeneration.incrementAndGet()
        synchronized(reconcileLock) {
            val effectiveDebugMode = forceDebugMode || pendingDebugPush.getAndSet(false)
            if (!effectiveDebugMode && reconcileGeneration.get() != myGeneration) {
                Timber.tag(TAG).d("Skipping superseded KSP Galaxy Store reconcile (gen=$myGeneration)")
                return false
            }
            if (!isKspInstalled(appContext)) {
                Timber.tag(TAG).i("KSP ($KSP_PACKAGE) is not installed; skipping Galaxy Store policy push (show=$showGalaxyStore)")
                BlackBoxRecorder.recordDpm(
                    context = appContext,
                    action = "KSP_GALAXY_STORE_POLICY_SKIPPED",
                    latencyMs = 0L,
                    isSuccess = true,
                    details = "reason=ksp_not_installed, showGalaxyStore=$showGalaxyStore"
                )
                return false
            }

            val startMs = SystemClock.elapsedRealtime()
            try {
                val rm = appContext.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager
                val entries = runCatching { rm?.getManifestRestrictions(KSP_PACKAGE) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed reading KSP manifest restrictions; using fallback schema") }
                    .getOrNull()
                    .orEmpty()

                val initialBuild = buildKspRestrictionsBundle(entries, showGalaxyStore)
                val existingBundle = SafeDpmGateway.getApplicationRestrictionsBlocking(appContext, KSP_PACKAGE)
                    .getOrNull()
                val profileKey = initialBuild.bundle.keySet().firstOrNull {
                    it.contains("profile", ignoreCase = true)
                } ?: "profileName"

                val alreadyMatches = existingBundle != null &&
                    bundlesMatchIgnoringKey(existingBundle, initialBuild.bundle, profileKey)
                val needsRetryPush = alreadyMatches && showGalaxyStore && isGalaxyStoreLockedInLauncher(appContext)
                val shouldSkip = !effectiveDebugMode && alreadyMatches && !needsRetryPush

                if (shouldSkip) {
                    Timber.tag(TAG).d("KSP Galaxy Store policy already matches desired state (show=$showGalaxyStore); skipping write")
                    return true
                }

                val existingProfileName = existingBundle?.getString(profileKey).orEmpty()
                val nextSeq = retryCounter.incrementAndGet()
                val monotonicTail = SystemClock.elapsedRealtime() % 100000L
                val freshSuffix = if (effectiveDebugMode) "_dbg_${monotonicTail}_$nextSeq" else "_${monotonicTail}_$nextSeq"
                val candidateBuild = buildKspRestrictionsBundle(
                    entries = entries,
                    showGalaxyStore = showGalaxyStore,
                    profileNameSuffix = freshSuffix,
                    enableDebugMode = effectiveDebugMode
                )
                val buildResult = if (candidateBuild.bundle.getString(profileKey) == existingProfileName) {
                    buildKspRestrictionsBundle(
                        entries = entries,
                        showGalaxyStore = showGalaxyStore,
                        profileNameSuffix = "${freshSuffix}b",
                        enableDebugMode = effectiveDebugMode
                    )
                } else {
                    candidateBuild
                }

                val dpmResult = SafeDpmGateway.setApplicationRestrictionsBlocking(
                    appContext,
                    KSP_PACKAGE,
                    buildResult.bundle
                )
                val latencyMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)

                if (dpmResult.isSuccess) {
                    val kspStopped = isPackageStopped(appContext, KSP_PACKAGE)
                    val storeLaunchable = runCatching {
                        appContext.packageManager?.getLaunchIntentForPackage(GALAXY_STORE_PACKAGE) != null
                    }.onFailure { Timber.tag(TAG).w(it, "Failed checking Galaxy Store launch intent") }
                        .getOrDefault(false)
                    val actionName = if (effectiveDebugMode) {
                        "KSP_GALAXY_STORE_DIAGNOSTIC_PUSH"
                    } else {
                        "KSP_GALAXY_STORE_POLICY_APPLIED"
                    }
                    Timber.tag(TAG).i("Applied KSP Galaxy Store policy: show=$showGalaxyStore, debug=$effectiveDebugMode, keys=${buildResult.usedKeys}")
                    BlackBoxRecorder.recordDpm(
                        context = appContext,
                        action = actionName,
                        latencyMs = latencyMs,
                        isSuccess = true,
                        details = "pkg=$KSP_PACKAGE, show=$showGalaxyStore, debug=$effectiveDebugMode, kspStopped=$kspStopped, storeLaunchable=$storeLaunchable, keys=${buildResult.usedKeys}, value=${buildResult.selectedValue}"
                    )
                    return true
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
                    return false
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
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
                return false
            }
        }
    }

    /**
     * Triggers an explicit diagnostic push with KSP debugMode=true and a fresh profileName.
     */
    fun triggerDiagnosticPush(context: Context, showGalaxyStore: Boolean): Boolean {
        val appContext = context.applicationContext ?: context
        val pushed = reconcilePolicyInternal(appContext, showGalaxyStore, forceDebugMode = true)
        return pushed && isKspInstalled(appContext)
    }

    internal fun isPackageStopped(context: Context, packageName: String): Boolean {
        val pm = context.packageManager ?: return false
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            info != null && (info.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking stopped state for $packageName")
            false
        }
    }

    internal data class KspBundleBuildResult(
        val bundle: Bundle,
        val usedKeys: String,
        val selectedValue: String
    )

    internal data class KspRestrictionNode(
        val key: String,
        val title: String = "",
        val type: Int = RestrictionEntry.TYPE_STRING,
        val choiceValues: List<String> = emptyList(),
        val choiceEntries: List<String> = emptyList(),
        val children: List<KspRestrictionNode> = emptyList()
    )

    internal data class KspPolicyMapResult(
        val payload: Map<String, Any>,
        val usedKeys: String,
        val selectedValue: String
    )

    @VisibleForTesting
    internal fun buildKspRestrictionsBundle(
        entries: List<RestrictionEntry>,
        showGalaxyStore: Boolean,
        profileNameSuffix: String = "",
        enableDebugMode: Boolean = false
    ): KspBundleBuildResult {
        val nodes = entries.map { it.toKspNode() }
        val mapResult = buildKspPolicyMap(nodes, showGalaxyStore, profileNameSuffix, enableDebugMode)
        return KspBundleBuildResult(
            bundle = mapToBundle(mapResult.payload),
            usedKeys = mapResult.usedKeys,
            selectedValue = mapResult.selectedValue
        )
    }

    @VisibleForTesting
    internal fun buildKspPolicyMap(
        nodes: List<KspRestrictionNode>,
        showGalaxyStore: Boolean,
        profileNameSuffix: String = "",
        enableDebugMode: Boolean = false
    ): KspPolicyMapResult = KspPolicySchemaMapper.buildKspPolicyMap(nodes, showGalaxyStore, profileNameSuffix, enableDebugMode)

    @VisibleForTesting
    internal fun isGalaxyStoreKeyOrTitle(text: String): Boolean =
        KspPolicySchemaMapper.isGalaxyStoreKeyOrTitle(text)

    @VisibleForTesting
    internal fun resolveEnableControlsKey(
        siblings: List<KspRestrictionNode>,
        excludedKey: String?,
        parentBundleKey: String?
    ): String = KspPolicySchemaMapper.resolveEnableControlsKey(siblings, excludedKey, parentBundleKey)

    @VisibleForTesting
    internal fun resolveChoiceValues(
        values: List<String>,
        labels: List<String>,
        showGalaxyStore: Boolean
    ): String = KspPolicySchemaMapper.resolveChoiceValues(values, labels, showGalaxyStore)

    private fun RestrictionEntry.toKspNode(): KspRestrictionNode = KspRestrictionNode(
        key = key.orEmpty(),
        title = title.orEmpty(),
        type = type,
        choiceValues = choiceValues?.filterNotNull().orEmpty(),
        choiceEntries = choiceEntries?.filterNotNull().orEmpty(),
        children = restrictions?.filterNotNull()?.map { it.toKspNode() }.orEmpty()
    )

    @Suppress("DEPRECATION")
    private fun bundlesMatchIgnoringKey(
        existing: Bundle,
        desired: Bundle,
        ignoredRootKey: String
    ): Boolean {
        val existingKeys = existing.keySet().filter { it != ignoredRootKey }.toSet()
        val desiredKeys = desired.keySet().filter { it != ignoredRootKey }.toSet()
        if (existingKeys != desiredKeys) return false
        for (key in desiredKeys) {
            val expectedVal = desired.get(key)
            val actualVal = existing.get(key)
            val matches = when {
                expectedVal is Bundle && actualVal is Bundle -> bundlesMatchIgnoringKey(actualVal, expectedVal, "")
                else -> expectedVal == actualVal
            }
            if (!matches) return false
        }
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun mapToBundle(map: Map<String, Any>): Bundle {
        val bundle = Bundle()
        for ((k, v) in map) {
            when (v) {
                is Boolean -> bundle.putBoolean(k, v)
                is String -> bundle.putString(k, v)
                is Int -> bundle.putInt(k, v)
                is Map<*, *> -> bundle.putBundle(k, mapToBundle(v as Map<String, Any>))
                else -> Timber.tag(TAG).w("Unsupported KSP bundle value type for key=%s: %s", k, v::class.java.simpleName)
            }
        }
        return bundle
    }
}
