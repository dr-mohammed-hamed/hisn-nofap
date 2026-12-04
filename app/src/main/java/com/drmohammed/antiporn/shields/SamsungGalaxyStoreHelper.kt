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

        val myGeneration = reconcileGeneration.incrementAndGet()
        synchronized(reconcileLock) {
            if (reconcileGeneration.get() != myGeneration) {
                Timber.tag(TAG).d("Skipping superseded KSP Galaxy Store reconcile (gen=$myGeneration)")
                return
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
                return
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

                if (alreadyMatches && !needsRetryPush) {
                    Timber.tag(TAG).d("KSP Galaxy Store policy already matches desired state (show=$showGalaxyStore); skipping write")
                    return
                }

                val buildResult = if (needsRetryPush) {
                    val retrySuffix = "_r${retryCounter.incrementAndGet()}"
                    Timber.tag(TAG).i("KSP bundle matches but Galaxy Store still locked; bumping profileName suffix=$retrySuffix")
                    buildKspRestrictionsBundle(entries, showGalaxyStore, retrySuffix)
                } else {
                    initialBuild
                }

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
            }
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
        profileNameSuffix: String = ""
    ): KspBundleBuildResult {
        val nodes = entries.map { it.toKspNode() }
        val mapResult = buildKspPolicyMap(nodes, showGalaxyStore, profileNameSuffix)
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
        profileNameSuffix: String = ""
    ): KspPolicyMapResult = KspPolicySchemaMapper.buildKspPolicyMap(nodes, showGalaxyStore, profileNameSuffix)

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
        val desiredKeys = desired.keySet().filter { it != ignoredRootKey }
        for (key in desiredKeys) {
            if (!existing.containsKey(key)) return false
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
