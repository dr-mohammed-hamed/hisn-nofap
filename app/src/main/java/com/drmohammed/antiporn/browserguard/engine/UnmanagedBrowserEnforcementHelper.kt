package com.drmohammed.antiporn.browserguard.engine

import android.content.Context
import androidx.core.content.edit
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.banking.BankingAppRegistry
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserReaction
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.policy.BrowserComplianceClassifier
import com.drmohammed.antiporn.core.policy.BrowserComplianceTier
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Manages opt-in DPM suspension (`SUSPEND_BROWSER`) for unmanaged browsers and keeps
 * [UnmanagedBrowserUrlGuardModule]'s discovered browser list synchronized.
 */
object UnmanagedBrowserEnforcementHelper {

    private const val TAG = "AntiPorn_UnmanagedEnf"
    private const val PREFS_NAME = "hisn_unmanaged_browser_guard"
    private const val KEY_SUSPENDED_PKGS = "suspended_pkgs"

    private val prefsLock = Any()
    private val reconcileLock = Any()

    /**
     * Refreshes the in-memory unmanaged browser cache and policy without calling DPM suspension.
     * Safe for non-Device-Owner devices.
     */
    fun refreshMemoryState(context: Context, policy: DevicePolicyBundle) {
        val appContext = context.applicationContext ?: context
        UnmanagedBrowserUrlGuardModule.getInstance().refreshInstalledBrowsers(appContext)
        UnmanagedBrowserUrlGuardModule.getInstance().onPolicyUpdated(policy)
    }

    fun reconcile(context: Context, policy: DevicePolicyBundle) {
        val appContext = context.applicationContext ?: context
        synchronized(reconcileLock) {
            if (ProtectionTransitionGuard.isTeardownInProgress) return
            refreshMemoryState(appContext, policy)

            val isUrlGuardActive = policy.unmanagedBrowserGuardConfig.isEffectivelyActiveForUrlGuard(policy)
            val unmanagedPkgs = BrowserComplianceClassifier.discoverAll(appContext, includeManifestCheck = false)
                .filter { it.tier == BrowserComplianceTier.UNMANAGED }
                .map { it.packageName }
                .filterNot { AppPolicyRegistry.isImmune(it) || BankingAppRegistry.isAllowed(it) }
                .toSet()

            val shouldSuspend = if (isUrlGuardActive) {
                unmanagedPkgs.filter { pkg ->
                    policy.unmanagedBrowserGuardConfig.reactionFor(pkg) == UnmanagedBrowserReaction.SUSPEND_BROWSER
                }.toSet()
            } else {
                emptySet()
            }

            val currentSuspended = synchronized(prefsLock) { readSuspendedPackages(appContext) }
            val toSuspend = shouldSuspend - currentSuspended
            val toUnsuspend = currentSuspended - shouldSuspend

            val suspendMessage = runCatching {
                appContext.getString(R.string.unmanaged_browser_suspended_message)
            }.onFailure {
                Timber.tag(TAG).d(it, "Failed resolving suspended message string")
            }.getOrDefault("Suspended by Hisn browser guard")

            val added = LinkedHashSet<String>()
            for (pkg in toSuspend) {
                if (ProtectionTransitionGuard.isTeardownInProgress) break
                val result = SafeDpmGateway.setPackageSuspendedWithMessageBlocking(
                    context = appContext,
                    packageName = pkg,
                    message = suspendMessage,
                    tag = BlackBoxRecorder.TAG_SHIELD
                )
                if (result.isSuccess && result.getOrNull() == true) {
                    added.add(pkg)
                } else {
                    Timber.tag(TAG).w("Failed suspending unmanaged browser %s", pkg)
                }
            }

            val failedUnsuspend = LinkedHashSet<String>()
            if (toUnsuspend.isNotEmpty()) {
                // Release tracking before evaluating UnsuspendSafetyGuard so this guard does not self-block.
                synchronized(prefsLock) {
                    val fresh = readSuspendedPackages(appContext) - toUnsuspend
                    writeSuspendedPackages(appContext, fresh + added, commit = true)
                }
                val safeToUnsuspend = UnsuspendSafetyGuard.filterSafeToUnsuspend(
                    context = appContext,
                    candidates = toUnsuspend,
                    policy = policy
                )
                if (safeToUnsuspend.isNotEmpty()) {
                    val result = SafeDpmGateway.setPackagesSuspendedBlocking(
                        context = appContext,
                        packages = safeToUnsuspend.toTypedArray(),
                        suspended = false,
                        tag = BlackBoxRecorder.TAG_SHIELD
                    )
                    if (result.isSuccess) {
                        val failed = result.getOrNull()?.toSet() ?: emptySet()
                        failedUnsuspend.addAll(safeToUnsuspend.filter { it in failed })
                    } else {
                        Timber.tag(TAG).w("Failed unsuspending unmanaged browsers %s", safeToUnsuspend)
                        failedUnsuspend.addAll(safeToUnsuspend)
                    }
                }
            }

            synchronized(prefsLock) {
                val updated = LinkedHashSet<String>(readSuspendedPackages(appContext))
                updated.removeAll(toUnsuspend)
                updated.addAll(added)
                updated.addAll(failedUnsuspend)
                writeSuspendedPackages(appContext, updated, commit = false)
            }
        }
    }

    fun onPackageRemoved(context: Context, packageName: String, policy: DevicePolicyBundle) {
        val appContext = context.applicationContext ?: context
        synchronized(reconcileLock) {
            synchronized(prefsLock) {
                val current = readSuspendedPackages(appContext)
                if (packageName in current) {
                    writeSuspendedPackages(appContext, current - packageName, commit = false)
                }
            }
            UnmanagedBrowserUrlGuardModule.getInstance().onPackageRemoved(packageName)
            refreshMemoryState(appContext, policy)
        }
    }

    fun isSuspendedByUnmanagedGuard(context: Context, packageName: String): Boolean {
        val appContext = context.applicationContext ?: context
        return synchronized(prefsLock) {
            packageName in readSuspendedPackages(appContext)
        }
    }

    fun teardown(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(reconcileLock) {
            val tracked = synchronized(prefsLock) { readSuspendedPackages(appContext) }
            if (tracked.isNotEmpty()) {
                val result = SafeDpmGateway.setPackagesSuspendedBlocking(
                    context = appContext,
                    packages = tracked.toTypedArray(),
                    suspended = false,
                    tag = BlackBoxRecorder.TAG_SHIELD
                )
                if (result is com.drmohammed.antiporn.telemetry.DpmExecutionResult.Failure) {
                    Timber.tag(TAG).w(result.cause, "Failed unsuspending unmanaged browsers during teardown: %s", result.message)
                }
            }
            synchronized(prefsLock) {
                writeSuspendedPackages(appContext, emptySet(), commit = true)
            }
            UnmanagedBrowserUrlGuardModule.getInstance().resetForTeardown()
        }
    }

    private fun readSuspendedPackages(context: Context): Set<String> {
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getStringSet(KEY_SUSPENDED_PKGS, emptySet())?.toSet() ?: emptySet()
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed reading suspended unmanaged browser prefs")
        }.getOrDefault(emptySet())
    }

    private fun writeSuspendedPackages(context: Context, packages: Set<String>, commit: Boolean) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit(commit = commit) {
                putStringSet(KEY_SUSPENDED_PKGS, packages)
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed writing suspended unmanaged browser prefs")
        }
    }
}
