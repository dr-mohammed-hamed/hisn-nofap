package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Universal self-healing engine for pre-installed OEM app stores and system components.
 *
 * Guarantees that pre-installed OEM App Stores (Samsung Galaxy Store, Xiaomi GetApps,
 * Huawei AppGallery, Oppo/Realme Market, etc.) remain enabled and operational on
 * managed devices, self-healing any past enterprise provisioning omissions or inadvertent
 * suspensions in the background without user intervention.
 */
object SystemAppsHealingManager {

    private const val TAG = "AntiPorn_SystemAppsHealing"
    private const val SIX_HOURS_MS = 6L * 60L * 60L * 1000L

    private val lastMarketIntentHealElapsedMs = AtomicLong(Long.MIN_VALUE)

    private fun safeElapsedRealtimeMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: RuntimeException) {
        System.currentTimeMillis()
    }

    private val healingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @VisibleForTesting
    internal val isHealingRunning = AtomicBoolean(false)
    private val healSyncLock = Any()

    @VisibleForTesting
    internal fun isAppAlreadyEnabled(
        context: Context,
        pm: PackageManager,
        pkg: String,
        precheckedHidden: Boolean? = null
    ): Boolean {
        return try {
            val isHidden = precheckedHidden
                ?: (SafeDpmGateway.isApplicationHiddenBlocking(context, pkg).getOrNull() == true)
            if (isHidden) return false
            val setting = pm.getApplicationEnabledSetting(pkg)
            val settingEnabled = setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
                setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val appInfo = pm.getApplicationInfo(pkg, 0)
            val isInstalled = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED) != 0
            val hasLauncher = pm.getLaunchIntentForPackage(pkg) != null
            settingEnabled && appInfo.enabled && isInstalled && hasLauncher
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Explicit list of known pre-installed OEM App Store package names across major manufacturers.
     */
    val PREINSTALLED_OEM_STORES = setOf(
        "com.sec.android.app.samsungapps", // Samsung Galaxy Store
        "com.xiaomi.mipicks",              // Xiaomi GetApps
        "com.huawei.appmarket",            // Huawei AppGallery
        "com.oppo.market",                 // Oppo Market
        "com.heytap.market",               // Realme / Oppo App Market
        "com.vivo.appstore",               // Vivo App Store
        "com.hihonor.appmarket",           // Honor App Market
        "com.transsion.palmstore"          // Transsion Palm Store
    )

    /**
     * Triggers asynchronous self-healing in the background without blocking callers or UI thread.
     */
    fun healPreInstalledStoresAsync(context: Context, force: Boolean = false) {
        if (!isHealingRunning.compareAndSet(false, true)) {
            Timber.tag(TAG).d("Store self-healing already in progress; skipping duplicate trigger.")
            return
        }
        val appContext = context.applicationContext
        healingScope.launch {
            try {
                healPreInstalledStoresSafely(appContext, force = force)
            } finally {
                isHealingRunning.set(false)
            }
        }
    }

    @VisibleForTesting
    internal fun isPackagePresent(pm: PackageManager, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unexpected error checking package presence for $packageName: ${e.message}")
            false
        }
    }

    /**
     * Executes safe, idempotent self-healing of pre-installed system stores:
     * 1. Dynamic intent-based re-enablement via CATEGORY_APP_MARKET
     * 2. Direct package-based re-enablement for all known OEM stores
     * 3. Clean daytime unsuspend if not within active curfew hours
     */
    fun healPreInstalledStoresSafely(context: Context, force: Boolean = false) = synchronized(healSyncLock) {
        try {
            if (!SafeDpmGateway.isDeviceOwner(context)) {
                Timber.tag(TAG).d("Device Owner not active; skipping store self-healing.")
                return
            }

            val pm = context.packageManager ?: return

            // 1. Dynamic intent-based enablement
            val nowElapsed = safeElapsedRealtimeMs()
            val prevElapsed = lastMarketIntentHealElapsedMs.get()
            val shouldHealMarketIntent = force || prevElapsed == Long.MIN_VALUE || (nowElapsed - prevElapsed > SIX_HOURS_MS)
            if (shouldHealMarketIntent) {
                try {
                    val marketIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MARKET)
                    SafeDpmGateway.enableSystemAppBlocking(context, marketIntent)
                    lastMarketIntentHealElapsedMs.set(nowElapsed)
                    val resolved = pm.queryIntentActivities(
                        marketIntent,
                        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_UNINSTALLED_PACKAGES
                    )
                    for (info in resolved.orEmpty()) {
                        val pkg = info.activityInfo?.packageName
                        if (!pkg.isNullOrBlank() && pkg != context.packageName) {
                            if (!isAppAlreadyEnabled(context, pm, pkg)) {
                                SafeDpmGateway.enableSystemAppBlocking(context, pkg)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Timber.tag(TAG).w(t, "Dynamic market intent resolution skipped: ${t.message}")
                }
            }

            // 2. Direct package enablement for known OEM stores
            val policyForHealGuard = try {
                com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context).getCurrentPolicy()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed loading policy during OEM store healing; failing closed")
                null
            }
            for (pkg in PREINSTALLED_OEM_STORES) {
                if (!isPackagePresent(pm, pkg)) continue
                val hiddenCheck = SafeDpmGateway.isApplicationHiddenBlocking(context, pkg)
                if (!hiddenCheck.isSuccess) {
                    Timber.tag(TAG).w("Skipping OEM store heal for %s: could not read hidden state", pkg)
                    continue
                }
                val isHidden = hiddenCheck.getOrNull() == true
                if (isHidden && shouldPreserveHiddenStore(context, pkg, policyForHealGuard)) {
                    Timber.tag(TAG).d("Skipping OEM store unhide for %s: intentionally frozen or fallback-hidden.", pkg)
                    continue
                }
                if (pkg == com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.GALAXY_STORE_PACKAGE &&
                    com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.isDeviceAffectedByKnoxGalaxyStoreLock(context)
                ) {
                    if (shouldSkipKnoxLockedGalaxyStoreHeal(pm, pkg, isHidden)) {
                        continue
                    }
                }
                if (shouldSkipSystemDisabledStoreHeal(pm, pkg, isHidden)) {
                    Timber.tag(TAG).d("Skipping OEM store heal for $pkg: disabled by ROM or user while installed and unhidden.")
                    continue
                }
                if (!force && isAppAlreadyEnabled(context, pm, pkg, precheckedHidden = isHidden)) continue
                try {
                    SafeDpmGateway.enableSystemAppBlocking(context, pkg)
                    if (isHidden || SafeDpmGateway.isApplicationHiddenBlocking(context, pkg).getOrNull() == true) {
                        SafeDpmGateway.setApplicationHiddenBlocking(context, pkg, false)
                    }
                    if (pm.getLaunchIntentForPackage(pkg) == null) {
                        val hiddenAfter = SafeDpmGateway.isApplicationHiddenBlocking(context, pkg).getOrNull()
                        val enabledAfter = runCatching { pm.getApplicationEnabledSetting(pkg) }.getOrNull()
                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordDpm(
                            context = context,
                            action = "OEM_STORE_HEAL_POST_CHECK",
                            latencyMs = 0L,
                            isSuccess = false,
                            details = "pkg=$pkg, hidden=$hiddenAfter, enabledState=$enabledAfter, launchIntent=null"
                        )
                    }
                } catch (t: Throwable) {
                    Timber.tag(TAG).d(t, "Skipping OEM store enablement for $pkg")
                }
            }

            // 3. Clear any lingering suspension if curfew is NOT currently active
            val isCurfewCurrentlyBlocking = try {
                CurfewEnforcer.isEffectiveBlockActive(context)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed evaluating curfew block state; preserving store suspension state")
                true
            }

            if (!isCurfewCurrentlyBlocking) {
                val policy = try {
                    com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context).getCurrentPolicy()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed loading policy during OEM store healing; skipping unsuspend")
                    null
                }
                if (policy != null) {
                    for (pkg in PREINSTALLED_OEM_STORES) {
                        if (!isPackagePresent(pm, pkg)) continue
                        try {
                            val isSuspended = SafeDpmGateway.isPackageSuspendedBlocking(context, pkg).getOrNull() == true
                            if (!isSuspended) continue
                            val decision = com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard.evaluateUnsuspend(
                                context = context,
                                packageName = pkg,
                                policy = policy,
                                isCurfewOrFortressBlockingPkg = { false }
                            )
                            if (decision is com.drmohammed.antiporn.core.freeze.UnsuspendDecision.Allowed) {
                                SafeDpmGateway.setPackagesSuspendedBlocking(context, arrayOf(pkg), false)
                                Timber.tag(TAG).i("Self-healing: Cleared legacy/stuck suspension for $pkg")
                            } else {
                                Timber.tag(TAG).d("Self-healing: Preserving suspension for $pkg ($decision)")
                            }
                        } catch (t: Throwable) {
                            Timber.tag(TAG).w(t, "Failed to check/clear suspension for $pkg: ${t.message}")
                        }
                    }
                }
            }

            Timber.tag(TAG).i("Pre-installed OEM stores self-healing completed successfully.")
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Unexpected error during stores self-healing")
        }
    }

    private fun getInstalledStoreEnabledState(pm: PackageManager, pkg: String): Int? {
        val enabledState = runCatching { pm.getApplicationEnabledSetting(pkg) }
            .onFailure { Timber.tag(TAG).w(it, "Failed checking enabled state for $pkg") }
            .getOrNull() ?: return null
        val isInstalledForUser0 = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking FLAG_INSTALLED for $pkg")
            false
        }
        return if (isInstalledForUser0) enabledState else null
    }

    @VisibleForTesting
    internal fun shouldPreserveHiddenStore(
        context: Context,
        pkg: String,
        policy: com.drmohammed.antiporn.core.model.DevicePolicyBundle?,
        unapprovedPackages: Set<String> = emptySet()
    ): Boolean {
        if (policy == null) return true
        if (policy.customBlacklistPackages.any { it.equals(pkg, ignoreCase = true) }) return true
        if (unapprovedPackages.any { it.equals(pkg, ignoreCase = true) }) return true
        if (com.drmohammed.antiporn.core.freeze.FallbackHiddenPackageStore.contains(context, pkg)) return true
        return com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard
            .hasActiveTemporaryFreeze(context, pkg)
    }

    @VisibleForTesting
    internal fun shouldSkipKnoxLockedGalaxyStoreHeal(
        pm: PackageManager,
        pkg: String,
        isHidden: Boolean
    ): Boolean {
        if (isHidden) return false
        val enabledState = getInstalledStoreEnabledState(pm, pkg) ?: return false
        return enabledState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    /**
     * Returns true when an OEM store is already installed for user 0 and NOT hidden by Device Owner,
     * yet explicitly disabled by the OEM ROM or user (`DISABLED`, `DISABLED_USER`, `DISABLED_UNTIL_USED`).
     * `DevicePolicyManager.enableSystemApp()` only restores uninstalled-for-user packages and cannot
     * flip component disabled states, so retrying produces futile DPM calls and repeated `[FAIL]` logs.
     */
    @VisibleForTesting
    internal fun shouldSkipSystemDisabledStoreHeal(
        pm: PackageManager,
        pkg: String,
        isHidden: Boolean
    ): Boolean {
        if (isHidden) return false
        val enabledState = getInstalledStoreEnabledState(pm, pkg) ?: return false
        return enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
    }
}
