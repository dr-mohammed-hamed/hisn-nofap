package com.drmohammed.antiporn

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.ZeroTrustForegroundWatcher
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.shields.BrowserShield
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Centralized, debounced engine for processing package installation and removal events.
 * Invoked by both [PackageChangeReceiver] (manifest) and dynamic system receivers
 * to ensure robust Zero-Trust enforcement and freeze lease cleanup without duplicate execution.
 */
object PackageChangeHandler {

    private const val TAG = "AntiPorn_PkgReceiver"
    private const val DEBOUNCE_WINDOW_MS = 3000L

    private val fallbackScope by lazy { CoroutineScope(Dispatchers.IO + SupervisorJob()) }

    private fun scopeFor(appContext: Context): CoroutineScope =
        (appContext as? AntiPornApplication)?.applicationScope ?: fallbackScope

    private val handledAddEvents = ConcurrentHashMap<String, Long>()
    private val handledRemoveEvents = ConcurrentHashMap<String, Long>()
    private val packageLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockForPackage(packageName: String): Mutex =
        packageLocks.computeIfAbsent(packageName) { Mutex() }

    private fun tryAcquireDebounce(
        events: ConcurrentHashMap<String, Long>,
        packageName: String,
        now: Long
    ): Boolean {
        if (events.size > 100) {
            events.entries.removeIf { now - it.value > 600_000L }
        }
        var acquired = false
        events.compute(packageName) { _, lastHandled ->
            if (lastHandled != null && now - lastHandled < DEBOUNCE_WINDOW_MS) {
                lastHandled
            } else {
                acquired = true
                now
            }
        }
        return acquired
    }

    internal data class PackageAddedDecision(
        val shouldFreeze: Boolean,
        val isCustomBlacklisted: Boolean,
        val isAlreadyApproved: Boolean,
        val autoApproveDecidedBy: String?
    )

    @androidx.annotation.VisibleForTesting
    internal fun evaluatePackageAddedDecision(
        packageName: String,
        isReplacing: Boolean,
        policy: DevicePolicyBundle,
        localApprovals: List<PendingApprovalEntity>,
        isTargetedByNewInstallFreeze: Boolean
    ): PackageAddedDecision {
        val isAlreadyApproved = localApprovals.any { it.packageName.equals(packageName, ignoreCase = true) && it.isApproved }
        val isAlreadyRejected = localApprovals.any { it.packageName.equals(packageName, ignoreCase = true) && it.isRejected }
        val isAlreadyPendingOrRejected = localApprovals.any {
            it.packageName.equals(packageName, ignoreCase = true) && (it.isPending || it.isRejected)
        }
        val isCustomBlacklisted = policy.customBlacklistPackages.any { it.equals(packageName, ignoreCase = true) }
        val isReplacingUnseeded = isReplacing &&
            !isAlreadyApproved &&
            !isCustomBlacklisted &&
            !isAlreadyPendingOrRejected
        val isKspAutoAllowed = packageName == com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.KSP_PACKAGE &&
            policy.isGalaxyStoreVisible &&
            !isCustomBlacklisted &&
            !isAlreadyRejected
        val shouldFreeze = if (isReplacingUnseeded || isKspAutoAllowed) {
            false
        } else {
            isAlreadyRejected ||
                isCustomBlacklisted ||
                (isTargetedByNewInstallFreeze && !isAlreadyApproved)
        }
        val autoApproveDecidedBy = if (
            !shouldFreeze && !isAlreadyApproved && !isCustomBlacklisted && !isAlreadyPendingOrRejected
        ) {
            if (isKspAutoAllowed) {
                "KSP_GALAXY_STORE_POLICY"
            } else if (isReplacingUnseeded && isTargetedByNewInstallFreeze) {
                "INITIAL_DEVICE_BASELINE"
            } else {
                "AUTO_APPROVED_UNLOCKED"
            }
        } else {
            null
        }
        return PackageAddedDecision(
            shouldFreeze = shouldFreeze,
            isCustomBlacklisted = isCustomBlacklisted,
            isAlreadyApproved = isAlreadyApproved,
            autoApproveDecidedBy = autoApproveDecidedBy
        )
    }

    fun handlePackageAdded(
        context: Context,
        packageName: String,
        isReplacing: Boolean,
        source: String,
        onComplete: (() -> Unit)? = null
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!tryAcquireDebounce(handledAddEvents, packageName, now)) {
            Timber.tag(TAG).d("[DEBOUNCE] Skipping duplicate package added event for $packageName from $source")
            onComplete?.invoke()
            return
        }

        Timber.tag(TAG).w("[PACKAGE_ADDED] New package detected: $packageName (source: $source, isReplacing: $isReplacing)")
        CurfewAppResolver.invalidateCache()

        val appContext = context.applicationContext
        try {
            scopeFor(appContext).launch {
                try {
                    lockForPackage(packageName).withLock {
                        val approvalRepo = ApprovalRepository.getInstance(appContext)
                        val isHighRisk = AppPolicyRegistry.isHighRisk(packageName)
                        val localApprovals = approvalRepo.getLocalPendingApprovals()
                        val policy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                        val isTargetedByNewInstallFreeze = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isPackageTargeted(
                            context = appContext,
                            packageName = packageName,
                            policy = policy
                        )
                        val decision = evaluatePackageAddedDecision(
                            packageName = packageName,
                            isReplacing = isReplacing,
                            policy = policy,
                            localApprovals = localApprovals,
                            isTargetedByNewInstallFreeze = isTargetedByNewInstallFreeze
                        )

                        Timber.tag(TAG).w(
                            "[ZERO_TRUST_CHECK] Package: $packageName | newInstallMode=${policy.effectiveNewInstallFreezeConfig().mode} | isTargeted=$isTargetedByNewInstallFreeze | lockNewInstalls=${policy.lockNewInstallsUntilApproved} | isHighRisk=$isHighRisk | isCustomBlacklisted=${decision.isCustomBlacklisted} | isReplacing=$isReplacing | isAlreadyApproved=${decision.isAlreadyApproved} | shouldFreeze=${decision.shouldFreeze}"
                        )

                        var zeroTrustActionSuccess = true
                        if (decision.shouldFreeze) {
                            val isImmune = CurfewAppResolver.isSystemCriticalOrImmune(appContext, packageName)
                            if (isImmune) {
                                Timber.tag(TAG).w("[IMMUNE_SKIP] Package $packageName is immune. Skipping freeze.")
                            } else if (decision.isCustomBlacklisted && decision.isAlreadyApproved) {
                                Timber.tag(TAG).w("[BLACKLIST_FREEZE] Freezing custom-blacklisted package $packageName")
                                val msg = appContext.getString(R.string.toast_app_suspended_by_guardian)
                                zeroTrustActionSuccess = SafeDpmGateway.setPackageSuspendedWithMessageBlocking(
                                    context = appContext,
                                    packageName = packageName,
                                    message = msg
                                ).getOrNull() == true
                            } else {
                                val frozen = approvalRepo.freezeAndSubmitApprovalLocal(packageName, isHighRisk = isHighRisk)
                                zeroTrustActionSuccess = frozen
                                Timber.tag(TAG).w("[FREEZE_STATUS] Result of local freeze for $packageName: $frozen")
                            }
                        } else {
                            decision.autoApproveDecidedBy?.let { decidedBy ->
                                val appName = resolveAppLabelSafe(appContext, packageName)
                                approvalRepo.recordApproval(packageName, appName, decidedBy)
                            }
                            CurfewEnforcer.handlePackageAdded(appContext, packageName)
                        }

                        com.drmohammed.antiporn.telemetry.BlackBoxRecorder.record(
                            context = appContext,
                            tag = com.drmohammed.antiporn.telemetry.BlackBoxRecorder.TAG_SHIELD,
                            actionName = "ZERO_TRUST_PACKAGE_ADDED",
                            isSuccess = zeroTrustActionSuccess,
                            metadata = "pkg=$packageName, lockNew=${policy.lockNewInstallsUntilApproved}, shouldFreeze=${decision.shouldFreeze}, isApproved=${decision.isAlreadyApproved}, replacing=$isReplacing, src=$source"
                        )

                        if (AppPolicyRegistry.isRestrictedBrowser(packageName)) {
                            try {
                                val currentPolicy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                                val isSamsung = BrowserShield.isSamsungInternetPackage(packageName)
                                val restrictionsBundle = BrowserShield.buildBrowserRestrictionsBundle(
                                    policy = currentPolicy,
                                    isSamsungInternet = isSamsung
                                )
                                SafeDpmGateway.setApplicationRestrictionsBlocking(appContext, packageName, restrictionsBundle)
                            } catch (e: Exception) {
                                Timber.tag(TAG).e(e, "Failed applying browser restrictions to $packageName")
                            }
                        }

                        if (packageName == com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.KSP_PACKAGE) {
                            try {
                                val latestPolicy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                                com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.reconcilePolicy(
                                    appContext,
                                    latestPolicy.isGalaxyStoreVisible
                                )
                                com.drmohammed.antiporn.data.repository.AccountabilityRepository
                                    .getInstance(appContext)
                                    .updateHeartbeat()
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                Timber.tag(TAG).w(e, "Failed handling KSP installation event")
                            }
                        }

                        com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
                        if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                            runCatching {
                                val latestPolicy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserEnforcementHelper.reconcile(
                                    appContext,
                                    latestPolicy
                                )
                                com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator.reconcile(
                                    appContext,
                                    latestPolicy
                                )
                                com.drmohammed.antiporn.telegramlink.TelegramLinkRouterCoordinator.reconcile(
                                    appContext,
                                    latestPolicy
                                )
                            }.onFailure { t ->
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                Timber.tag(TAG).w(t, "Failed reconciling browser guards/router after package added: $packageName")
                            }
                        }

                        ZeroTrustForegroundWatcher.syncWatcherState(appContext)
                    }

                    scopeFor(appContext).launch {
                        try {
                            ApprovalRepository.getInstance(appContext).syncPendingApprovalsToCloud()
                        } catch (e: Exception) {
                            Timber.tag(TAG).w("Async approval cloud sync failed for $packageName: ${e.message}")
                        }
                        try {
                            AppInventoryManager.getInstance(appContext).syncInventoryToCloud(force = true)
                        } catch (e: Exception) {
                            Timber.tag(TAG).w("Async inventory sync failed for $packageName: ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "[ERROR] Error handling added package $packageName in $source")
                } finally {
                    onComplete?.invoke()
                }
            }
        } catch (e: Throwable) {
            Timber.tag(TAG).e(e, "Failed to launch coroutine in handlePackageAdded")
            onComplete?.invoke()
        }
    }

    /**
     * Handles package uninstallation, cleaning up approval records, freeze leases, and watcher state.
     */
    fun handlePackageRemoved(
        context: Context,
        packageName: String,
        isReplacing: Boolean = false,
        source: String,
        onComplete: (() -> Unit)? = null
    ) {
        if (isReplacing) {
            Timber.tag(TAG).i("[PACKAGE_UPDATING] Package $packageName is being replaced/updated. Preserving records.")
            onComplete?.invoke()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (!tryAcquireDebounce(handledRemoveEvents, packageName, now)) {
            Timber.tag(TAG).d("[DEBOUNCE] Skipping duplicate package removed event for $packageName from $source")
            onComplete?.invoke()
            return
        }

        Timber.tag(TAG).i("[PACKAGE_REMOVED] Package removed: $packageName (source: $source)")
        CurfewAppResolver.invalidateCache()

        val appContext = context.applicationContext
        try {
            scopeFor(appContext).launch {
                try {
                    lockForPackage(packageName).withLock {
                        AppFreezeLeaseManager.onPackageRemoved(appContext, packageName)
                        com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator.getInstance(appContext)
                            .onPackageRemovedSync(packageName)
                        com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator.resolve(appContext)
                            .onPackageRemovedSync(packageName)
                        ApprovalRepository.getInstance(appContext).removePendingApproval(packageName)
                        com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
                        if (!com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                            runCatching {
                                val latestPolicy = PolicyRepository.getInstance(appContext).getCurrentPolicy()
                                com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserEnforcementHelper.onPackageRemoved(
                                    appContext,
                                    packageName,
                                    latestPolicy
                                )
                                com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator.reconcile(
                                    appContext,
                                    latestPolicy
                                )
                                com.drmohammed.antiporn.telegramlink.TelegramLinkRouterCoordinator.reconcile(
                                    appContext,
                                    latestPolicy
                                )
                            }.onFailure { t ->
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                Timber.tag(TAG).w(t, "Failed reconciling browser guards/router after package removed: $packageName")
                            }
                        }
                        ZeroTrustForegroundWatcher.syncWatcherState(appContext)
                    }

                    try {
                        AppInventoryManager.getInstance(appContext).syncInventoryToCloud(force = true)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w("Async inventory sync failed on package removed: $packageName: ${e.message}")
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "[ERROR] Error handling package removed: $packageName")
                } finally {
                    onComplete?.invoke()
                }
            }
        } catch (e: Throwable) {
            Timber.tag(TAG).e(e, "Failed to launch coroutine in handlePackageRemoved")
            onComplete?.invoke()
        }
    }

    private fun getApplicationInfoCompat(pm: PackageManager?, pkg: String): ApplicationInfo? {
        if (pm == null) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading ApplicationInfo for $pkg")
            null
        }
    }

    private fun resolveAppLabelSafe(context: Context, packageName: String): String {
        val pm = context.packageManager ?: return packageName
        val appInfo = getApplicationInfoCompat(pm, packageName) ?: return packageName
        return try {
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving label for $packageName")
            packageName
        }
    }
}
