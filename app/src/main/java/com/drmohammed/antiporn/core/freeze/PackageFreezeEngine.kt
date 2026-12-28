package com.drmohammed.antiporn.core.freeze

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import timber.log.Timber

/**
 * Outcome of attempting to freeze a single package via [PackageFreezeEngine].
 */
enum class PackageFreezeOutcome {
    ALREADY_FROZEN,
    SUSPENDED,
    HIDDEN_FALLBACK,
    FAILED;

    val isSuccess: Boolean
        get() = this != FAILED
}

/**
 * Centralized smart freeze/unfreeze engine shared by 24/7 Blacklist and all 6 temporary
 * freeze-lease shields (`waqfa`, `word_shield`, `page_shield`, `hidden_browser`,
 * `app_timer`, `app_schedule`).
 *
 * Strategy:
 * 1. Always attempts standard OS suspension (`setPackagesSuspended(true)`) first.
 * 2. Only when DPM returns [DpmExecutionResult.Success] AND explicitly rejects the package,
 *    evaluates the 5-gate [PackageFreezeFallbackPolicy] before falling back to
 *    `setApplicationHidden(true)`.
 * 3. Records fallback-hidden packages in [FallbackHiddenPackageStore] so unfreezing restores
 *    only packages hidden by this engine without disturbing manual System Apps Manager hides.
 */
object PackageFreezeEngine {

    private const val TAG = "AntiPorn_FreezeEngine"
    private val packageLocks = ConcurrentHashMap<String, Any>()

    private val defaultIsDeviceOwnerProvider: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) }
    private val defaultIsSuspendedProvider: (Context, String, String) -> DpmExecutionResult<Boolean> =
        { ctx, pkg, tag -> SafeDpmGateway.isPackageSuspendedBlocking(ctx, pkg, tag) }
    private val defaultIsHiddenProvider: (Context, String, String) -> DpmExecutionResult<Boolean> =
        { ctx, pkg, tag -> SafeDpmGateway.isApplicationHiddenBlocking(ctx, pkg, tag) }
    private val defaultSetSuspendedProvider: (Context, Array<String>, Boolean, String) -> DpmExecutionResult<Array<String>> =
        { ctx, pkgs, suspended, tag -> SafeDpmGateway.setPackagesSuspendedBlocking(ctx, pkgs, suspended, tag) }
    private val defaultSetHiddenProvider: (Context, String, Boolean, String) -> DpmExecutionResult<Boolean> =
        { ctx, pkg, hidden, tag -> SafeDpmGateway.setApplicationHiddenBlocking(ctx, pkg, hidden, tag) }
    private val defaultIsFallbackEligibleProvider: (Context, String) -> Boolean =
        { ctx, pkg -> PackageFreezeFallbackPolicy.isEligibleForHideFallback(ctx, pkg) }

    @VisibleForTesting
    internal var isDeviceOwnerProvider: (Context) -> Boolean = defaultIsDeviceOwnerProvider

    @VisibleForTesting
    internal var isSuspendedProvider: (Context, String, String) -> DpmExecutionResult<Boolean> =
        defaultIsSuspendedProvider

    @VisibleForTesting
    internal var isHiddenProvider: (Context, String, String) -> DpmExecutionResult<Boolean> =
        defaultIsHiddenProvider

    @VisibleForTesting
    internal var setSuspendedProvider: (Context, Array<String>, Boolean, String) -> DpmExecutionResult<Array<String>> =
        defaultSetSuspendedProvider

    @VisibleForTesting
    internal var setHiddenProvider: (Context, String, Boolean, String) -> DpmExecutionResult<Boolean> =
        defaultSetHiddenProvider

    @VisibleForTesting
    internal var isFallbackEligibleProvider: (Context, String) -> Boolean =
        defaultIsFallbackEligibleProvider

    @VisibleForTesting
    internal fun resetForTest() {
        isDeviceOwnerProvider = defaultIsDeviceOwnerProvider
        isSuspendedProvider = defaultIsSuspendedProvider
        isHiddenProvider = defaultIsHiddenProvider
        setSuspendedProvider = defaultSetSuspendedProvider
        setHiddenProvider = defaultSetHiddenProvider
        isFallbackEligibleProvider = defaultIsFallbackEligibleProvider
    }

    private fun lockFor(packageName: String): Any {
        val key = packageName.lowercase(Locale.ROOT)
        return packageLocks.computeIfAbsent(key) { Any() }
    }

    fun isPackageEffectivelyFrozenBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_SHIELD
    ): Boolean {
        if (packageName.isBlank()) return false
        val suspended = isSuspendedProvider(context, packageName, tag).getOrNull() == true
        if (suspended) return true
        return isHiddenProvider(context, packageName, tag).getOrNull() == true
    }

    fun freezePackageBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_SHIELD
    ): PackageFreezeOutcome {
        if (packageName.isBlank()) return PackageFreezeOutcome.FAILED
        if (!isDeviceOwnerProvider(context)) return PackageFreezeOutcome.FAILED

        return synchronized(lockFor(packageName)) {
            freezePackageLocked(context, packageName, tag)
        }
    }

    private fun freezePackageLocked(
        context: Context,
        packageName: String,
        tag: String
    ): PackageFreezeOutcome {
        // Gate 2 check: if already suspended or hidden, treat as already frozen without altering store ownership
        val alreadySuspended = isSuspendedProvider(context, packageName, tag).getOrNull() == true
        if (alreadySuspended) {
            return PackageFreezeOutcome.ALREADY_FROZEN
        }
        val initialHiddenCheck = isHiddenProvider(context, packageName, tag)
        if (!initialHiddenCheck.isSuccess) {
            Timber.tag(TAG).w("Cannot verify hidden state before freezing %s; failing closed", packageName)
            return PackageFreezeOutcome.FAILED
        }
        if (initialHiddenCheck.getOrNull() == true) {
            return PackageFreezeOutcome.ALREADY_FROZEN
        }

        val suspendRes = setSuspendedProvider(context, arrayOf(packageName), true, tag)
        // Gate 1a: Never fall back on transient DPM / Security / Binder failures
        if (!suspendRes.isSuccess) {
            Timber.tag(TAG).w("DPM suspend call failed for %s (no fallback on DPM failure)", packageName)
            return PackageFreezeOutcome.FAILED
        }
        val failedPackages = suspendRes.getOrNull().orEmpty()
        if (failedPackages.none { it.equals(packageName, ignoreCase = true) }) {
            return PackageFreezeOutcome.SUSPENDED
        }

        return applyHideFallbackLocked(context, packageName, tag)
    }

    private fun applyHideFallbackLocked(
        context: Context,
        packageName: String,
        tag: String
    ): PackageFreezeOutcome {
        // Gate 1b + Gates 3 & 4: Explicitly rejected by OS — verify eligibility before hiding
        if (!isFallbackEligibleProvider(context, packageName)) {
            Timber.tag(TAG).i("setPackagesSuspended rejected %s; package is NOT eligible for hide fallback", packageName)
            return PackageFreezeOutcome.FAILED
        }

        // Re-check hidden state right before calling setApplicationHidden to protect manual hides
        val preHideCheck = isHiddenProvider(context, packageName, tag)
        if (!preHideCheck.isSuccess) {
            Timber.tag(TAG).w("Cannot verify hidden state right before fallback hide for %s; failing closed", packageName)
            return PackageFreezeOutcome.FAILED
        }
        if (preHideCheck.getOrNull() == true) {
            return PackageFreezeOutcome.ALREADY_FROZEN
        }

        val hideRes = setHiddenProvider(context, packageName, true, tag)
        if (!hideRes.isSuccess || hideRes.getOrNull() != true) {
            Timber.tag(TAG).w("Hide fallback failed for %s", packageName)
            return PackageFreezeOutcome.FAILED
        }

        // Gate 5: Post-write verification before recording fallback ownership
        val verifiedHiddenCheck = isHiddenProvider(context, packageName, tag)
        if (!verifiedHiddenCheck.isSuccess || verifiedHiddenCheck.getOrNull() != true) {
            Timber.tag(TAG).w("Hide fallback post-check failed for %s; attempting rollback", packageName)
            val rollbackRes = setHiddenProvider(context, packageName, false, tag)
            if (!rollbackRes.isSuccess || rollbackRes.getOrNull() != true) {
                Timber.tag(TAG).e("Rollback failed after post-check failure for %s", packageName)
            }
            return PackageFreezeOutcome.FAILED
        }

        val persisted = FallbackHiddenPackageStore.add(context, packageName)
        if (!persisted) {
            Timber.tag(TAG).w("Failed persisting fallback hide ownership for %s", packageName)
        }
        Timber.tag(TAG).i("Applied hide fallback for %s after OS rejected setPackagesSuspended", packageName)
        return PackageFreezeOutcome.HIDDEN_FALLBACK
    }

    /**
     * Freezes a batch of packages using standard suspension first and applies the 5-gate
     * hide fallback only to explicitly rejected eligible packages.
     *
     * Returns the list of packages that could NOT be frozen by either method.
     */
    fun freezePackagesBlocking(
        context: Context,
        packages: List<String>,
        tag: String = BlackBoxRecorder.TAG_SHIELD
    ): List<String> {
        val uniqueTargets = packages.filter { it.isNotBlank() }.distinctBy { it.lowercase(Locale.ROOT) }
        if (uniqueTargets.isEmpty()) return emptyList()
        if (!isDeviceOwnerProvider(context)) return uniqueTargets

        val suspendRes = setSuspendedProvider(context, uniqueTargets.toTypedArray(), true, tag)
        if (!suspendRes.isSuccess) {
            return uniqueTargets
        }

        val rejected = suspendRes.getOrNull()?.toList().orEmpty()
        if (rejected.isEmpty()) return emptyList()

        val stillFailed = mutableListOf<String>()
        for (pkg in rejected) {
            val outcome = synchronized(lockFor(pkg)) {
                applyHideFallbackLocked(context, pkg, tag)
            }
            if (!outcome.isSuccess) {
                stillFailed.add(pkg)
            }
        }
        return stillFailed
    }

    /**
     * Unfreezes a single package by clearing suspension and, ONLY if the package is tracked
     * in [FallbackHiddenPackageStore], restoring visibility via `setApplicationHidden(false)`.
     */
    fun unfreezePackageBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_SHIELD
    ): Boolean {
        if (packageName.isBlank()) return false
        if (!isDeviceOwnerProvider(context)) return false

        return synchronized(lockFor(packageName)) {
            val unhideOk = unhideIfFallbackTrackedLocked(context, packageName, tag)
            val unsuspendRes = setSuspendedProvider(context, arrayOf(packageName), false, tag)
            val unsuspendOk = unsuspendRes.isSuccess &&
                unsuspendRes.getOrNull().orEmpty().none { it.equals(packageName, ignoreCase = true) }
            unhideOk && unsuspendOk
        }
    }

    /**
     * Unfreezes a batch of packages while restoring any fallback-hidden entries tracked in
     * [FallbackHiddenPackageStore].
     *
     * Returns the list of packages that failed to unfreeze.
     */
    fun unfreezePackagesBlocking(
        context: Context,
        packages: List<String>,
        tag: String = BlackBoxRecorder.TAG_SHIELD
    ): List<String> {
        val uniqueTargets = packages.filter { it.isNotBlank() }.distinctBy { it.lowercase(Locale.ROOT) }
        if (uniqueTargets.isEmpty()) return emptyList()
        if (!isDeviceOwnerProvider(context)) return uniqueTargets

        val failed = linkedSetOf<String>()
        for (pkg in uniqueTargets) {
            val unhideOk = synchronized(lockFor(pkg)) {
                unhideIfFallbackTrackedLocked(context, pkg, tag)
            }
            if (!unhideOk) {
                failed.add(pkg)
            }
        }

        val unsuspendRes = setSuspendedProvider(context, uniqueTargets.toTypedArray(), false, tag)
        if (!unsuspendRes.isSuccess) {
            failed.addAll(uniqueTargets)
        } else {
            val unsuspendFailed = unsuspendRes.getOrNull().orEmpty()
            for (pkg in unsuspendFailed) {
                if (failed.none { it.equals(pkg, ignoreCase = true) }) {
                    failed.add(pkg)
                }
            }
        }
        return failed.toList()
    }

    private fun unhideIfFallbackTrackedLocked(
        context: Context,
        packageName: String,
        tag: String
    ): Boolean {
        if (!FallbackHiddenPackageStore.contains(context, packageName)) {
            return true
        }
        val hiddenCheck = isHiddenProvider(context, packageName, tag)
        if (!hiddenCheck.isSuccess) {
            Timber.tag(TAG).w("Cannot verify hidden state before unhiding %s; keeping fallback tracking", packageName)
            return false
        }
        if (hiddenCheck.getOrNull() != true) {
            FallbackHiddenPackageStore.remove(context, packageName)
            return true
        }

        val unhideRes = setHiddenProvider(context, packageName, false, tag)
        val verifiedUnhidden = isHiddenProvider(context, packageName, tag)
        val unhideOk = unhideRes.isSuccess &&
            unhideRes.getOrNull() == true &&
            verifiedUnhidden.isSuccess &&
            verifiedUnhidden.getOrNull() == false
        if (unhideOk) {
            FallbackHiddenPackageStore.remove(context, packageName)
            Timber.tag(TAG).i("Unhid fallback-frozen package %s", packageName)
        } else {
            Timber.tag(TAG).w("Failed unhiding fallback-frozen package %s", packageName)
        }
        return unhideOk
    }
}
