package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.local.db.dao.PendingApprovalDao
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import timber.log.Timber

/**
 * Handles Zero-Trust initial device baseline seeding, stray-app reconciliation,
 * and one-time legacy high-risk freeze migration for [ApprovalRepository].
 * Slow PM/DPM inspection passes run outside [stateLock]; state commits and
 * unfreeze actions acquire [stateLock] briefly to stay atomic against concurrent decisions.
 */
internal class ZeroTrustBaselineHandler(
    private val appContext: Context,
    private val approvalDao: PendingApprovalDao,
    private val stateLock: Any,
    private val policyProvider: () -> DevicePolicyBundle,
    private val currentTimeMillisProvider: () -> Long,
    private val isDeviceOwnerProvider: () -> Boolean,
    private val isBlockActiveProvider: () -> Boolean,
    private val immunePackagesProvider: () -> Set<String>,
    private val appLabelResolver: (String) -> String,
    private val installedPackagesProvider: () -> (() -> List<PackageInfo>)?,
    private val isPackageSuspendedProvider: () -> (String) -> Boolean,
    private val isAppHiddenProvider: () -> (String) -> Boolean,
    private val setAppHiddenProvider: () -> (String, Boolean) -> Boolean,
    private val setPackagesSuspendedProvider: () -> (Array<String>, Boolean) -> Boolean,
    private val systemCriticalChecker: () -> (String) -> Boolean,
    private val watcherSyncer: () -> () -> Unit,
    private val notificationCanceller: (String) -> Unit,
    private val cloudDeleter: (String) -> Unit,
    private val freezeLocalFn: (packageName: String, showToast: Boolean, isHighRisk: Boolean) -> Boolean,
    private val cloudSyncTrigger: () -> Unit
) {

    private data class InstalledPackagesQueryResult(
        val packages: List<PackageInfo>,
        val queryFailed: Boolean
    )

    fun ensureInitialBaselineSeeded() {
        val prefs = appContext.getSharedPreferences(ApprovalRepository.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(ApprovalRepository.KEY_BASELINE_SEEDED, false)) return

        Timber.tag(TAG).i("🌱 [SEED_BASELINE] Establishing Initial Zero-Trust Baseline for pre-existing apps...")
        val pm = appContext.packageManager
        val isDo = SafeDpmGateway.isDeviceOwner(appContext)
        val queryResult = getInstalledPackagesCompat(pm, "baseline seeding")
        val installedPackages = queryResult.packages

        val packagesToUnsuspend = mutableListOf<String>()
        val packagesToUnhide = mutableListOf<String>()
        val candidateEntities = mutableListOf<PendingApprovalEntity>()

        val policy = if (isDo) policyProvider() else null
        val isBlockActive = if (isDo) isBlockActiveProvider() else false
        val immunePackages = if (isDo) immunePackagesProvider() else emptySet()

        for (pkgInfo in installedPackages) {
            val pkg = pkgInfo.packageName ?: continue
            if (pkg == appContext.packageName) continue

            val appName = resolveAppName(pm, pkgInfo)
            val nowMs = TrustedTimeProvider.currentTimeMillis(appContext)
            candidateEntities.add(
                PendingApprovalEntity(
                    packageName = pkg,
                    appName = appName,
                    requestedAt = nowMs,
                    status = PendingApprovalEntity.STATUS_APPROVED,
                    decidedBy = "INITIAL_DEVICE_BASELINE",
                    decidedAt = nowMs,
                    isCloudSynced = true
                )
            )

            if (isDo && policy != null) {
                val isWhitelisted = CurfewConfig.STATIC_WHITELIST.contains(pkg) || immunePackages.contains(pkg)
                if (policy.customBlacklistPackages.contains(pkg)) continue
                val isHidden = isAppHiddenProvider()(pkg)
                if (isHidden) packagesToUnhide.add(pkg)
                if (!isBlockActive || isWhitelisted) {
                    if (isPackageSuspendedProvider()(pkg) || isHidden) {
                        packagesToUnsuspend.add(pkg)
                    }
                }
            }
        }

        var baselineClean = !queryResult.queryFailed
        synchronized(stateLock) {
            val existingByPkg = approvalDao.getPendingApprovalsBlocking().associateBy { it.packageName }
            val safeEntities = candidateEntities.filter { entity ->
                val existing = existingByPkg[entity.packageName]
                existing == null || existing.isPending
            }
            val safeSet = safeEntities.map { it.packageName }.toSet()
            val safeUnhide = packagesToUnhide.filter { existingByPkg[it]?.isRejected != true && (safeSet.contains(it) || existingByPkg[it]?.isApproved == true) }
            val safeUnsuspend = packagesToUnsuspend.filter {
                existingByPkg[it]?.isRejected != true &&
                    (safeSet.contains(it) || existingByPkg[it]?.isApproved == true) &&
                    !com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard.hasActiveTemporaryFreeze(appContext, it)
            }

            if (safeEntities.isNotEmpty()) {
                approvalDao.savePendingApprovalsBlocking(safeEntities)
            }
            if (isDo) {
                for (pkg in safeUnhide) {
                    try {
                        if (!setAppHiddenProvider()(pkg, false)) baselineClean = false
                    } catch (e: Exception) {
                        baselineClean = false
                        Timber.tag(TAG).w(e, "Failed to unhide baseline package $pkg")
                    }
                }
                if (safeUnsuspend.isNotEmpty()) {
                    Timber.tag(TAG).w("🌱 [UNFREEZE_BASELINE] Unfreezing ${safeUnsuspend.size} pre-existing baseline packages...")
                    try {
                        if (!setPackagesSuspendedProvider()(safeUnsuspend.toTypedArray(), false)) {
                            baselineClean = false
                        }
                    } catch (e: Exception) {
                        baselineClean = false
                        Timber.tag(TAG).e(e, "Failed to unsuspend baseline packages via DPM")
                    }
                }
            }
        }

        watcherSyncer()()
        if (baselineClean) {
            prefs.edit().putBoolean(ApprovalRepository.KEY_BASELINE_SEEDED, true).apply()
            Timber.tag(TAG).i("✅ [SEED_BASELINE] Initial Zero-Trust Baseline successfully established with ${installedPackages.size} packages.")
        } else {
            Timber.tag(TAG).w("⚠️ [SEED_BASELINE] Baseline seeding completed with PM/DPM failures; deferring completion flag for retry.")
        }
    }

    fun reconcileUnapprovedInstalledApps() {
        if (!ProtectionEngine.isDeviceOwner(appContext)) return
        val policy = policyProvider()
        if (!policy.isAnyNewInstallFreezeActive()) return

        ensureInitialBaselineSeeded()

        if (!SafeDpmGateway.isDeviceOwner(appContext)) return
        val pm = appContext.packageManager ?: return
        val queryResult = getInstalledPackagesCompat(pm, "Zero-Trust reconciliation")
        if (queryResult.queryFailed) return
        val installedPackages = queryResult.packages

        val localApprovals = approvalDao.getPendingApprovalsBlocking()
        val approvedSet = localApprovals.filter { it.isApproved }.map { it.packageName.lowercase() }.toSet()
        val pendingSet = localApprovals.filter { it.isPending }.map { it.packageName.lowercase() }.toSet()
        val rejectedSet = localApprovals.filter { it.isRejected }.map { it.packageName.lowercase() }.toSet()
        val knownStoresLower = CurfewConfig.KNOWN_APP_STORES.mapTo(HashSet()) { it.lowercase() }
        val playStoreLower = CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE.lowercase()
        val whitelistLower = policy.customCurfewWhitelistPackages.mapTo(HashSet()) { it.lowercase() }
        val isTargetedByNewInstall = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
            .createBatchTargetMatcher(appContext, policy)

        var strayAppFrozen = false
        val doEnabledAt = getDeviceOwnerEnabledTimestamp()

        for (pkgInfo in installedPackages) {
            val pkg = pkgInfo.packageName ?: continue
            val pkgLower = pkg.lowercase()
            if (pkgLower == appContext.packageName.lowercase()) continue
            if (pkgLower == playStoreLower || pkgLower in knownStoresLower) continue

            val appInfo = pkgInfo.applicationInfo
            val isSystemApp = appInfo != null && (
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) ||
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
                )
            if (isSystemApp) continue

            if (pkgLower in approvedSet) {
                try {
                    if (isAppHiddenProvider()(pkg)) {
                        setAppHiddenProvider()(pkg, false)
                        Timber.tag(TAG).i("Universal Self-Healing: Unhid legacy hidden approved package $pkg")
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Universal Self-Healing failed for approved $pkg")
                }
                continue
            }
            if (CurfewAppResolver.isSystemCriticalOrImmune(appContext, pkg)) continue

            if (pkgLower !in rejectedSet) {
                try {
                    if (isAppHiddenProvider()(pkg)) {
                        setAppHiddenProvider()(pkg, false)
                        Timber.tag(TAG).i("Universal Self-Healing: Unhid legacy hidden package $pkg")
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Universal Self-Healing failed for $pkg")
                }
            }

            val isWardEditableCurfewWhitelist = policy.isSupervised &&
                policy.selfControlCurfewAllowed &&
                policy.lastSelfModifiedAt != null
            if (pkgLower in whitelistLower && !isWardEditableCurfewWhitelist) {
                Timber.tag(TAG).i("🌱 [AUTO_ADOPT_WHITELISTED] Package '$pkg' is in customCurfewWhitelistPackages. Auto-adopting into approved baseline.")
                val appName = resolveAppName(pm, pkgInfo)
                val nowMs = TrustedTimeProvider.currentTimeMillis(appContext)
                synchronized(stateLock) {
                    val latest = approvalDao.getApprovalByPackageNameBlocking(pkg)
                    if (latest?.isRejected != true) {
                        approvalDao.savePendingApprovalBlocking(
                            PendingApprovalEntity(
                                packageName = pkg,
                                appName = appName,
                                requestedAt = pkgInfo.firstInstallTime.takeIf { it > 0 } ?: nowMs,
                                status = PendingApprovalEntity.STATUS_APPROVED,
                                decidedBy = "GUARDIAN_POLICY_WHITELIST",
                                decidedAt = nowMs,
                                isCloudSynced = true
                            )
                        )
                    }
                }
                continue
            }

            val firstInstallTime = pkgInfo.firstInstallTime
            val isPreExisting = doEnabledAt > 0L && firstInstallTime > 0L && firstInstallTime <= (doEnabledAt + ApprovalRepository.DO_ACTIVATION_GRACE_PERIOD_MS)
            if (isPreExisting) {
                Timber.tag(TAG).i("🌱 [AUTO_ADOPT_PRE_EXISTING] Package '$pkg' was installed prior to Device Owner activation ($firstInstallTime <= $doEnabledAt). Auto-adopting into approved baseline.")
                val appName = resolveAppName(pm, pkgInfo)
                val nowMs = TrustedTimeProvider.currentTimeMillis(appContext)
                synchronized(stateLock) {
                    val latest = approvalDao.getApprovalByPackageNameBlocking(pkg)
                    if (latest?.isRejected != true) {
                        approvalDao.savePendingApprovalBlocking(
                            PendingApprovalEntity(
                                packageName = pkg,
                                appName = appName,
                                requestedAt = firstInstallTime,
                                status = PendingApprovalEntity.STATUS_APPROVED,
                                decidedBy = "INITIAL_DEVICE_BASELINE",
                                decidedAt = nowMs,
                                isCloudSynced = true
                            )
                        )
                    }
                }
                continue
            }

            if (pkgLower in rejectedSet) {
                val isSuspended = isPackageSuspendedProvider()(pkg)
                val isHidden = isAppHiddenProvider()(pkg)
                if (!isSuspended && !isHidden) {
                    Timber.tag(TAG).w("🚨 [RECONCILE_REJECTED_APP] Rejected package '$pkg' was active. Enforcing suspension/hide!")
                    val suspended = SafeDpmGateway.setPackageSuspendedWithMessageBlocking(
                        context = appContext,
                        packageName = pkg,
                        message = appContext.getString(R.string.toast_app_suspended_by_guardian)
                    ).getOrNull() == true
                    if (!suspended) {
                        try {
                            setAppHiddenProvider()(pkg, true)
                        } catch (e: Exception) {
                            Timber.tag(TAG).e(e, "Failed to hide rejected package $pkg")
                        }
                    }
                }
                continue
            }

            if (!isTargetedByNewInstall(pkg)) {
                continue
            }

            if (pkgLower in pendingSet) {
                if (!isPackageSuspendedProvider()(pkg)) {
                    val isHighRisk = AppPolicyRegistry.isHighRisk(pkg)
                    val msg = if (isHighRisk) {
                        appContext.getString(R.string.toast_high_risk_app_suspended)
                    } else {
                        appContext.getString(R.string.toast_app_suspended_by_guardian)
                    }
                    SafeDpmGateway.setPackageSuspendedWithMessageBlocking(appContext, pkg, msg)
                }
                continue
            }

            Timber.tag(TAG).w("🚨 [RECONCILE_STRAY_APP] Found unapproved active package '$pkg' (escaped receiver). Freezing silently in background!")
            val isHighRisk = AppPolicyRegistry.isHighRisk(pkg)
            val frozen = freezeLocalFn(pkg, false, isHighRisk)
            com.drmohammed.antiporn.telemetry.BlackBoxRecorder.record(
                context = appContext,
                tag = com.drmohammed.antiporn.telemetry.BlackBoxRecorder.TAG_SHIELD,
                actionName = "ZERO_TRUST_RECONCILE_FREEZE",
                isSuccess = frozen,
                metadata = "pkg=$pkg, highRisk=$isHighRisk"
            )
            if (frozen) {
                strayAppFrozen = true
            }
        }

        if (strayAppFrozen) {
            cloudSyncTrigger()
        }
    }

    fun getDeviceOwnerEnabledTimestamp(): Long {
        val prefs = appContext.getSharedPreferences(ApprovalRepository.PREFS_NAME, Context.MODE_PRIVATE)
        var ts = prefs.getLong(ApprovalRepository.KEY_DEVICE_OWNER_ENABLED_AT, 0L)
        if (ts == 0L && ProtectionEngine.isDeviceOwner(appContext)) {
            ts = TrustedTimeProvider.currentTimeMillis(appContext)
            prefs.edit().putLong(ApprovalRepository.KEY_DEVICE_OWNER_ENABLED_AT, ts).apply()
            Timber.tag(TAG).i("Recorded initial Device Owner enabled timestamp: $ts")
        }
        return ts
    }

    fun recordDeviceOwnerEnabledTimestamp(timestamp: Long = TrustedTimeProvider.currentTimeMillis(appContext)) {
        val prefs = appContext.getSharedPreferences(ApprovalRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getLong(ApprovalRepository.KEY_DEVICE_OWNER_ENABLED_AT, 0L)
        if (existing == 0L || timestamp > 0L) {
            prefs.edit().putLong(ApprovalRepository.KEY_DEVICE_OWNER_ENABLED_AT, timestamp).apply()
            Timber.tag(TAG).i("Device Owner enabled timestamp recorded: $timestamp")
        }
    }

    /**
     * One-time migration for existing devices to unfreeze high-risk apps that were
     * forcibly frozen by legacy baseline/reconciliation logic.
     */
    fun migrateLegacyHighRiskFreezesIfNeeded() {
        val prefs = appContext.getSharedPreferences(ApprovalRepository.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(ApprovalRepository.KEY_HIGH_RISK_NORMALIZATION_V1, false)) return
        if (!isDeviceOwnerProvider()) return

        val policy = policyProvider()
        val pm = appContext.packageManager
        val customProvider = installedPackagesProvider()
        val queryResult = if (customProvider != null) {
            InstalledPackagesQueryResult(customProvider.invoke(), queryFailed = false)
        } else {
            val nonNullPm = pm ?: return
            getInstalledPackagesCompat(nonNullPm, "legacy high-risk freeze normalization")
        }
        val installedPackages = queryResult.packages
        val approvalMap = approvalDao.getPendingApprovalsBlocking().associateBy { it.packageName }
        val isBlockActive = isBlockActiveProvider()
        val immunePackages = immunePackagesProvider()
        val doEnabledAt = getDeviceOwnerEnabledTimestamp()
        val nowMs = currentTimeMillisProvider()

        val entitiesToApprove = mutableListOf<PendingApprovalEntity>()
        val packagesToUnsuspend = mutableListOf<String>()
        val packagesToUnhide = mutableListOf<String>()
        val migratedPendingPackages = mutableListOf<String>()
        val criticalChecker = systemCriticalChecker()

        for (pkgInfo in installedPackages) {
            val pkg = pkgInfo.packageName ?: continue
            if (pkg == appContext.packageName) continue
            if (!AppPolicyRegistry.isHighRisk(pkg)) continue

            val appInfo = pkgInfo.applicationInfo
            val isSystemApp = appInfo != null && (
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) ||
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
                )
            if (isSystemApp) continue
            if (pkg == CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE || CurfewConfig.KNOWN_APP_STORES.contains(pkg)) continue
            if (criticalChecker(pkg)) continue
            if (policy.customBlacklistPackages.contains(pkg)) continue

            val existingApproval = approvalMap[pkg]
            if (existingApproval?.isRejected == true) continue
            if (com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isTemporarilyFrozen(appContext, pkg)) continue

            val isNullOrPending = existingApproval == null || existingApproval.isPending
            val isTargeted = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
                .isPackageTargeted(appContext, pkg, policy)
            val decidedBy: String? = if (!isTargeted) {
                "AUTO_APPROVED_UNLOCKED"
            } else if (
                isNullOrPending &&
                doEnabledAt > 0L &&
                pkgInfo.firstInstallTime > 0L &&
                pkgInfo.firstInstallTime <= (doEnabledAt + ApprovalRepository.DO_ACTIVATION_GRACE_PERIOD_MS)
            ) {
                "INITIAL_DEVICE_BASELINE"
            } else if (existingApproval?.isApproved == true) {
                existingApproval.decidedBy ?: "INITIAL_DEVICE_BASELINE"
            } else {
                null
            }
            if (decidedBy == null) continue

            if (isNullOrPending) {
                if (existingApproval?.isPending == true) {
                    migratedPendingPackages.add(pkg)
                }
                entitiesToApprove.add(
                    PendingApprovalEntity(
                        packageName = pkg,
                        appName = resolveAppName(pm, pkgInfo),
                        requestedAt = pkgInfo.firstInstallTime.takeIf { it > 0L } ?: nowMs,
                        status = PendingApprovalEntity.STATUS_APPROVED,
                        decidedBy = decidedBy,
                        decidedAt = nowMs,
                        isCloudSynced = true
                    )
                )
            }

            if (isAppHiddenProvider()(pkg)) {
                packagesToUnhide.add(pkg)
            }
            if (!isBlockActive || immunePackages.contains(pkg)) {
                if (isPackageSuspendedProvider()(pkg)) {
                    packagesToUnsuspend.add(pkg)
                }
            }
        }

        var migrationClean = !queryResult.queryFailed
        var committedChanges = false
        synchronized(stateLock) {
            val latestByPkg = approvalDao.getPendingApprovalsBlocking().associateBy { it.packageName }
            val safeEntities = entitiesToApprove.filter { entity ->
                val latest = latestByPkg[entity.packageName]
                (latest == null || latest.isPending) &&
                    !com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isTemporarilyFrozen(appContext, entity.packageName)
            }
            val safeUnhide = packagesToUnhide.filter { pkg ->
                latestByPkg[pkg]?.isRejected != true &&
                    !com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isTemporarilyFrozen(appContext, pkg)
            }
            val safeUnsuspend = packagesToUnsuspend.filter { pkg ->
                latestByPkg[pkg]?.isRejected != true &&
                    !com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.isTemporarilyFrozen(appContext, pkg)
            }

            if (safeEntities.isNotEmpty()) {
                approvalDao.savePendingApprovalsBlocking(safeEntities)
                committedChanges = true
            }
            for (pkg in safeUnhide) {
                try {
                    if (!setAppHiddenProvider()(pkg, false)) migrationClean = false
                    committedChanges = true
                } catch (e: Exception) {
                    migrationClean = false
                    Timber.tag(TAG).w(e, "Failed to unhide migrated high-risk package $pkg")
                }
            }
            if (safeUnsuspend.isNotEmpty()) {
                Timber.tag(TAG).i("Normalized ${safeUnsuspend.size} legacy high-risk frozen packages")
                try {
                    if (!setPackagesSuspendedProvider()(safeUnsuspend.toTypedArray(), false)) {
                        migrationClean = false
                    }
                    committedChanges = true
                } catch (e: Exception) {
                    migrationClean = false
                    Timber.tag(TAG).e(e, "Failed to unsuspend migrated high-risk packages via DPM")
                }
            }
        }

        for (pkg in migratedPendingPackages) {
            notificationCanceller(pkg)
            cloudDeleter(pkg)
        }
        if (committedChanges) {
            watcherSyncer()()
        }
        if (migrationClean) {
            prefs.edit().putBoolean(ApprovalRepository.KEY_HIGH_RISK_NORMALIZATION_V1, true).apply()
        } else {
            Timber.tag(TAG).w("Deferred KEY_HIGH_RISK_NORMALIZATION_V1 due to PM/DPM failure; will retry on next reconcile.")
        }
    }

    private fun getInstalledPackagesCompat(pm: PackageManager, logContext: String): InstalledPackagesQueryResult {
        val matchFlags = PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS
        return try {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(matchFlags.toLong())) ?: emptyList()
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(matchFlags) ?: emptyList()
            }
            InstalledPackagesQueryResult(list, queryFailed = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed retrieving installed packages for $logContext")
            InstalledPackagesQueryResult(emptyList(), queryFailed = true)
        }
    }

    private fun resolveAppName(pm: PackageManager?, pkgInfo: PackageInfo): String {
        val pkg = pkgInfo.packageName ?: return ""
        val appInfo = pkgInfo.applicationInfo
        return try {
            if (pm != null && appInfo != null) pm.getApplicationLabel(appInfo).toString() else appLabelResolver(pkg)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving label for $pkg")
            pkg
        }
    }

    companion object {
        private const val TAG = "AntiPorn_Baseline"
    }
}
