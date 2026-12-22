package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.AccessibilityRequirementReason
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.core.AccessibilityCoreBootstrap
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.ai.service.AiInferenceCoordinator
import com.drmohammed.antiporn.ai.service.ScreenAiProjectionService
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.curfew.CurfewScheduler
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.ZeroTrustForegroundWatcher
import com.drmohammed.antiporn.curfew.notification.ProtectionNotificationCoordinator
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.shields.BrowserShield
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.shields.VpnShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.DpmExecutionResult
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes policy enforcement against system engines (DPM, Curfew, VPN, Browser/DNS shields)
 * while preserving baseline deltas across superseded enforcement requests.
 */
internal class PolicyEnforcementHandler(
    private val appContext: Context,
    private val repositoryScope: CoroutineScope
) {
    private val policyApplyMutex = Mutex()
    private val policyApplySequence = AtomicLong(0L)
    private val baselineLock = Any()

    @Volatile
    private var lastAppliedPolicyBundle: DevicePolicyBundle? = null

    @Volatile
    private var pendingBaselinePreviousPolicy: DevicePolicyBundle? = null

    fun enqueueApply(bundle: DevicePolicyBundle, previousPolicy: DevicePolicyBundle) {
        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Skipping enqueueApply v${bundle.version} because teardown is in progress")
            return
        }
        val applySeq = policyApplySequence.incrementAndGet()
        synchronized(baselineLock) {
            if (pendingBaselinePreviousPolicy == null) {
                pendingBaselinePreviousPolicy = lastAppliedPolicyBundle ?: previousPolicy
            }
        }
        repositoryScope.launch {
            policyApplyMutex.withLock {
                if (applySeq < policyApplySequence.get()) {
                    Timber.tag(TAG).d("Skipping superseded applyPolicyToSystem v${bundle.version} (seq=$applySeq < latest=${policyApplySequence.get()})")
                    return@withLock
                }
                val effectivePreviousPolicy = synchronized(baselineLock) {
                    val baseline = pendingBaselinePreviousPolicy ?: lastAppliedPolicyBundle ?: previousPolicy
                    pendingBaselinePreviousPolicy = null
                    baseline
                }
                applyInternal(bundle, effectivePreviousPolicy)
            }
        }
    }

    internal suspend fun awaitIdle() {
        policyApplyMutex.withLock {
            // Waits for any currently running policy enforcement pass to drain cleanly
        }
    }

    private suspend fun applyInternal(
        bundle: DevicePolicyBundle,
        effectivePreviousPolicy: DevicePolicyBundle
    ) {
        if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
            Timber.tag(TAG).d("Aborting applyInternal v${bundle.version} because teardown is in progress")
            return
        }
        com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.runInternalTransitionSuspend {
            if (com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard.isTeardownInProgress) {
                return@runInternalTransitionSuspend
            }
            var appliedSuccessfully = false
            try {
                val isDeviceOwner = SafeDpmGateway.isDeviceOwner(appContext)
                if (isDeviceOwner) {
                    enforceTimeAndDatePolicy(bundle)
                }

                // Reschedule curfew alarms (using the updated timezone), invalidate resolver cache, and sync state
                val scheduleChanged = bundle.isCurfewEnabled != effectivePreviousPolicy.isCurfewEnabled ||
                    bundle.curfewStartHour != effectivePreviousPolicy.curfewStartHour ||
                    bundle.curfewStartMinute != effectivePreviousPolicy.curfewStartMinute ||
                    bundle.curfewEndHour != effectivePreviousPolicy.curfewEndHour ||
                    bundle.curfewEndMinute != effectivePreviousPolicy.curfewEndMinute ||
                    bundle.isWeekendCurfewEnabled != effectivePreviousPolicy.isWeekendCurfewEnabled ||
                    bundle.weekendCurfewStartHour != effectivePreviousPolicy.weekendCurfewStartHour ||
                    bundle.weekendCurfewStartMinute != effectivePreviousPolicy.weekendCurfewStartMinute ||
                    bundle.weekendCurfewEndHour != effectivePreviousPolicy.weekendCurfewEndHour ||
                    bundle.weekendCurfewEndMinute != effectivePreviousPolicy.weekendCurfewEndMinute
                if (scheduleChanged) {
                    com.drmohammed.antiporn.fortress.engine.CurfewWindowOverrideStore.clearOverride(appContext)
                }
                CurfewAppResolver.invalidateCache()
                CurfewScheduler.scheduleNextAlarms(appContext)
                CurfewConfig.setVpnBypassedPackages(appContext, bundle.curfewVpnBypassPackages)
                CurfewEnforcer.syncBlockState(appContext)
                val fallbackToggled = bundle.isLocalVpnFallbackEnabled != effectivePreviousPolicy.isLocalVpnFallbackEnabled
                if (bundle.dnsHost != effectivePreviousPolicy.dnsHost ||
                    (fallbackToggled && !bundle.isLocalVpnFallbackEnabled)
                ) {
                    com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.resetStateSync(appContext)
                } else if (fallbackToggled && bundle.isLocalVpnFallbackEnabled) {
                    com.drmohammed.antiporn.core.network.dns.DnsFallbackConsentNotifier.cancelNotification(appContext)
                    com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.triggerImmediateEvaluationForActiveNetwork(appContext)
                }
                if (isDeviceOwner) {
                    val requiredVpnMode = CurfewBlackholeVpnService.evaluateRequiredMode(appContext)
                    val targetAlwaysOnPkg = CurfewVpnDnsBridge.resolveTargetAlwaysOnPackage(
                        context = appContext,
                        requiredMode = requiredVpnMode,
                        shouldBlockExternalVpn = bundle.isBlockExternalVpnEnabled
                    )
                    if (targetAlwaysOnPkg != null && !CurfewVpnDnsBridge.isVpnConsentGranted(appContext)) {
                        val lockdown = (requiredVpnMode == CurfewBlackholeVpnService.VpnMode.CURFEW_BLACKHOLE)
                        val bypassed = if (lockdown) EffectiveRestrictionResolver.resolve(appContext).effectiveVpnBypassPackages else null
                        val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(
                            context = appContext,
                            vpnPackage = targetAlwaysOnPkg,
                            lockdown = lockdown,
                            bypassedPackages = bypassed
                        )
                        if (res.isSuccess) {
                            com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge.updateCachedBypassedPackages(bypassed)
                        }
                    } else if (targetAlwaysOnPkg == null) {
                        val currentAlwaysOn = SafeDpmGateway.getAlwaysOnVpnPackageBlocking(appContext, recordSuccess = false).getOrNull()
                        val isLockdown = SafeDpmGateway.isAlwaysOnVpnLockdownEnabledBlocking(appContext, recordSuccess = false).getOrNull() == true
                        if (currentAlwaysOn == appContext.packageName || isLockdown) {
                            val res = SafeDpmGateway.setAlwaysOnVpnPackageBlocking(appContext, null, false)
                            if (res.isSuccess) {
                                com.drmohammed.antiporn.curfew.AlwaysOnVpnPolicyBridge.updateCachedBypassedPackages(null)
                            }
                        }
                    }
                }
                CurfewBlackholeVpnService.syncPolicy(appContext)
                if (isDeviceOwner &&
                    CurfewBlackholeVpnService.evaluateRequiredMode(appContext) == CurfewBlackholeVpnService.VpnMode.IDLE &&
                    CurfewBlackholeVpnService.isServiceOrTunnelActive()
                ) {
                    CurfewBlackholeVpnService.forceReleaseVpnAndAwait(appContext, 2000L)
                }

                if (isDeviceOwner) {
                    SafeDpmGateway.executeRaw(
                        context = appContext,
                        tag = BlackBoxRecorder.TAG_SHIELD,
                        actionName = "applyBrowserAndDnsShields"
                    ) { dpm, admin ->
                        BrowserShield.applyBrowserRestrictions(dpm, admin, bundle)
                        DnsShield.apply(appContext, dpm, admin)
                        VpnShield.apply(appContext, dpm, admin)
                    }

                    com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserEnforcementHelper.reconcile(
                        appContext,
                        bundle
                    )

                    enforceCustomBlacklistSuspension(bundle)

                    val approvalRepo = ApprovalRepository.getInstance(appContext)
                    reconcileBlacklistAndApprovals(bundle, effectivePreviousPolicy, approvalRepo)
                    releaseNewlyWhitelistedIfAllowed(bundle, approvalRepo)
                    reconcileProtectedPackages(bundle, effectivePreviousPolicy)
                } else {
                    com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserEnforcementHelper
                        .refreshMemoryState(appContext, bundle)
                }

                runCatching {
                    com.drmohammed.antiporn.telegramlink.TelegramLinkRouterCoordinator.reconcile(appContext, bundle)
                }.onFailure { t ->
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Timber.tag(TAG).w(t, "Failed reconciling TelegramLinkRouterCoordinator")
                }

                ZeroTrustForegroundWatcher.syncWatcherState(appContext)
                val blacklistChanged = bundle.customBlacklistPackages != effectivePreviousPolicy.customBlacklistPackages
                val whitelistChanged = bundle.customCurfewWhitelistPackages != effectivePreviousPolicy.customCurfewWhitelistPackages
                if (blacklistChanged || whitelistChanged) {
                    CurfewAppResolver.invalidateCache()
                    AppInventoryManager.getInstance(appContext).syncInventoryToCloudAsync(force = true)
                } else {
                    AppInventoryManager.getInstance(appContext).syncInventoryToCloud()
                }
                WaqfaSessionManager.getInstance(appContext).updateConfig(bundle.waqfaConfig)
                com.drmohammed.antiporn.apptimer.engine.AppTimerCoordinator.getInstance(appContext).onPolicyUpdatedAsync(bundle)
                com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator.resolve(appContext).onPolicyUpdatedAsync(bundle)
                if (!AccessibilityCoreBootstrap.ensureInitializedInternal(appContext, bundle)) {
                    AccessibilityModuleRegistry.notifyPolicyUpdated(bundle)
                }
                reconcileAccessibilityAndCapabilities(bundle)
                val keepAliveChanged = bundle.isBackgroundKeepAliveEnabled != effectivePreviousPolicy.isBackgroundKeepAliveEnabled
                if (keepAliveChanged) {
                    if (bundle.isBackgroundKeepAliveEnabled &&
                        CurfewBlackholeVpnService.evaluateRequiredMode(appContext) != CurfewBlackholeVpnService.VpnMode.IDLE
                    ) {
                        com.drmohammed.antiporn.curfew.SilentVpnBindingController.unbind(appContext)
                        CurfewBlackholeVpnService.start(appContext)
                    } else {
                        com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.syncForegroundPresentation()
                    }
                    val isRemoteGuardianChange = bundle.isSupervised &&
                        bundle.lastSelfModifiedAt == effectivePreviousPolicy.lastSelfModifiedAt
                    if (bundle.isBackgroundKeepAliveEnabled && isRemoteGuardianChange) {
                        com.drmohammed.antiporn.core.util.BatteryExemptionHelper.markPendingRemotePrompt(appContext)
                    }
                }
                if (isDeviceOwner && bundle.isBackgroundKeepAliveEnabled &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ) {
                    val notifGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                        appContext,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!notifGranted) {
                        SafeDpmGateway.setPermissionGrantState(
                            context = appContext,
                            packageName = appContext.packageName,
                            permission = android.Manifest.permission.POST_NOTIFICATIONS,
                            grantState = android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                            tag = BlackBoxRecorder.TAG_SHIELD
                        )
                    }
                }
                if (isDeviceOwner && (keepAliveChanged || bundle.isBackgroundKeepAliveEnabled)) {
                    com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.ensureActive(appContext)
                }
                ProtectionNotificationCoordinator.syncProtectionNotification(appContext)
                WardActiveModesTelemetrySyncer.syncAsync(appContext)

                synchronized(baselineLock) {
                    lastAppliedPolicyBundle = bundle
                }
                appliedSuccessfully = true
                Timber.tag(TAG).i("Successfully applied policy bundle v${bundle.version} to system engines")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error applying policy bundle to system engines")
            } finally {
                if (!appliedSuccessfully) {
                    synchronized(baselineLock) {
                        if (lastAppliedPolicyBundle == null || pendingBaselinePreviousPolicy == null) {
                            pendingBaselinePreviousPolicy = effectivePreviousPolicy
                        }
                    }
                }
            }
        }
    }

    private suspend fun enforceTimeAndDatePolicy(bundle: DevicePolicyBundle) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && bundle.timeZoneId.isNotBlank()) {
            val validTz = if (IslamicTimeZoneRegistry.isValidIanaId(bundle.timeZoneId)) {
                bundle.timeZoneId
            } else {
                CurfewConfig.DEFAULT_TIMEZONE_ID
            }
            try {
                TimeZone.setDefault(null)
                val currentTz = TimeZone.getDefault()
                if (currentTz.id != validTz) {
                    SafeDpmGateway.setTimeZone(appContext, validTz)
                    TimeZone.setDefault(null)
                    Timber.tag(TAG).i("Applied dynamic timezone update to: $validTz")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed setting timezone ${bundle.timeZoneId} via SafeDpmGateway")
            }
        }

        if (bundle.isDateTimeLocked) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    SafeDpmGateway.addUserRestriction(appContext, UserManager.DISALLOW_CONFIG_DATE_TIME)
                    Timber.tag(TAG).i("Enforced DISALLOW_CONFIG_DATE_TIME restriction from policy bundle")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w("Failed applying DISALLOW_CONFIG_DATE_TIME: ${e.message}")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    SafeDpmGateway.setAutoTimeZoneEnabled(appContext, false)
                    SafeDpmGateway.setAutoTimeEnabled(appContext, true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w("Failed setting auto time/timezone on Android 11+: ${e.message}")
                }
            } else {
                try {
                    SafeDpmGateway.setAutoTimeRequired(appContext, true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w("Failed setting auto time required: ${e.message}")
                }
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val restrictionsRes = SafeDpmGateway.getUserRestrictions(appContext)
                    val shouldClear = restrictionsRes.isFailure ||
                        restrictionsRes.getOrNull()?.getBoolean(UserManager.DISALLOW_CONFIG_DATE_TIME, false) == true
                    if (shouldClear) {
                        SafeDpmGateway.clearUserRestriction(appContext, UserManager.DISALLOW_CONFIG_DATE_TIME)
                        Timber.tag(TAG).i("Cleared DISALLOW_CONFIG_DATE_TIME restriction from policy bundle (phone settings open)")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed clearing DISALLOW_CONFIG_DATE_TIME: ${e.message}")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    SafeDpmGateway.setAutoTimeZoneEnabled(appContext, true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed restoring auto timezone on Android 11+: ${e.message}")
                }
            } else {
                try {
                    val autoTimeRes = SafeDpmGateway.getAutoTimeRequiredBlocking(appContext)
                    if (autoTimeRes.isFailure || autoTimeRes.getOrNull() == true) {
                        SafeDpmGateway.setAutoTimeRequired(appContext, false)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed clearing auto time required: ${e.message}")
                }
            }
        }
    }

    private suspend fun enforceCustomBlacklistSuspension(bundle: DevicePolicyBundle) {
        val criticalPackages = CurfewAppResolver.resolveCoreSystemCriticalPackages(appContext)
        val packagesToSuspend = bundle.customBlacklistPackages.filter {
            !criticalPackages.contains(it) && !AppPolicyRegistry.isImmune(it)
        }.toTypedArray()
        if (packagesToSuspend.isNotEmpty()) {
            try {
                val result = SafeDpmGateway.setPackagesSuspended(appContext, packagesToSuspend, true)
                logPackageSuspensionResult("Enforced 24/7 custom blacklist suspension", packagesToSuspend.size, result)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed suspending customBlacklistPackages")
            }
        }
    }

    private suspend fun reconcileBlacklistAndApprovals(
        bundle: DevicePolicyBundle,
        effectivePreviousPolicy: DevicePolicyBundle,
        approvalRepo: ApprovalRepository
    ) {
        val currentBlacklist = bundle.customBlacklistPackages
        val initialApprovals = queryApprovalsSafely(approvalRepo, "applyPolicyToSystem")
        val localPendingSet = initialApprovals.filter { it.isPending }.map { it.packageName }.toSet()

        val removedFromBlacklist = (effectivePreviousPolicy.customBlacklistPackages - currentBlacklist).filter { pkg ->
            pkg != appContext.packageName &&
                !AppPolicyRegistry.isImmune(pkg)
        }

        val guardianName = bundle.guardianName ?: "GUARDIAN_POLICY"
        for (pkg in removedFromBlacklist) {
            if (localPendingSet.contains(pkg)) {
                Timber.tag(TAG).i("Self-healing bridge: auto-approving package '$pkg' removed from custom blacklist by supervisor")
                unsuspendAndApproveSafely(approvalRepo, pkg, guardianName, "removed blacklist package")
            }
        }
        val allowWhitelistAutoApprove = !bundle.isSupervised ||
            bundle.lastSelfModifiedAt == null ||
            bundle.selfControlNewAppsAllowed
        if (allowWhitelistAutoApprove) {
            for (pkg in bundle.customCurfewWhitelistPackages) {
                if (localPendingSet.contains(pkg)) {
                    Timber.tag(TAG).i("Self-healing bridge: auto-approving whitelisted package '$pkg' by supervisor")
                    unsuspendAndApproveSafely(approvalRepo, pkg, guardianName, "whitelisted package")
                }
            }
        }

        if (removedFromBlacklist.isNotEmpty()) {
            val isBlockActive = CurfewEnforcer.isEffectiveBlockActive(appContext)
            val immunePackages = CurfewAppResolver.resolveImmunePackages(appContext)
            val refreshedApprovals = queryApprovalsSafely(approvalRepo, "applyPolicyToSystem remaining pending")
            val blockedByZeroTrust = refreshedApprovals.filter {
                it.isPending || it.isRejected
            }.map { it.packageName }.toSet()
            val packagesToUnsuspend = removedFromBlacklist.filter { pkg ->
                (!isBlockActive || immunePackages.contains(pkg)) &&
                    !blockedByZeroTrust.contains(pkg) &&
                    !com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard.hasActiveTemporaryFreeze(appContext, pkg)
            }.toTypedArray()
            if (packagesToUnsuspend.isNotEmpty()) {
                try {
                    val result = SafeDpmGateway.setPackagesSuspended(appContext, packagesToUnsuspend, false)
                    logPackageSuspensionResult("Unsuspended removed blacklist packages", packagesToUnsuspend.size, result)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed unsuspending removed blacklist packages")
                }
            }
        }
    }

    private suspend fun releaseNewlyWhitelistedIfAllowed(
        bundle: DevicePolicyBundle,
        approvalRepo: ApprovalRepository
    ) {
        val newlyWhitelisted = bundle.customCurfewWhitelistPackages
        if (CurfewEnforcer.isEffectiveBlockActive(appContext) || newlyWhitelisted.isEmpty()) return

        val isZeroTrustActive = bundle.isAnyNewInstallFreezeActive()
        val updatedApprovals = queryApprovalsSafely(approvalRepo, "curfew whitelist release")
        val zeroTrustApproved = updatedApprovals.filter { it.isApproved }.map { it.packageName }.toSet()
        val zeroTrustRejected = updatedApprovals.filter { it.isRejected }.map { it.packageName }.toSet()
        val zeroTrustPending = updatedApprovals.filter { it.isPending }.map { it.packageName }.toSet()
        val immunePackages = if (isZeroTrustActive) CurfewAppResolver.resolveImmunePackages(appContext) else emptySet()
        val pm = appContext.packageManager

        val whitelistedToUnsuspend = newlyWhitelisted.filter { pkg ->
            if (bundle.customBlacklistPackages.contains(pkg) ||
                zeroTrustRejected.contains(pkg) ||
                (zeroTrustPending.contains(pkg) &&
                    com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isPackageTargeted(appContext, pkg, bundle))
            ) {
                return@filter false
            }
            val isSystemOrUpdatedApp = try {
                val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0)
                }
                (ai.flags and ApplicationInfo.FLAG_SYSTEM != 0) ||
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return@filter false
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed reading ApplicationInfo for whitelisted package $pkg")
                false
            }
            val hasApproval = !isZeroTrustActive ||
                zeroTrustApproved.contains(pkg) ||
                immunePackages.contains(pkg) ||
                isSystemOrUpdatedApp ||
                pkg == CurfewConfig.GOOGLE_PLAY_STORE_PACKAGE ||
                CurfewConfig.KNOWN_APP_STORES.contains(pkg)

            hasApproval &&
                !com.drmohammed.antiporn.core.freeze.UnsuspendSafetyGuard.hasActiveTemporaryFreeze(appContext, pkg) &&
                SafeDpmGateway.isPackageSuspendedBlocking(appContext, pkg).getOrNull() == true
        }.toTypedArray()

        if (whitelistedToUnsuspend.isNotEmpty()) {
            try {
                val result = SafeDpmGateway.setPackagesSuspended(appContext, whitelistedToUnsuspend, false)
                logPackageSuspensionResult("Daytime release for newly whitelisted packages", whitelistedToUnsuspend.size, result)
                AppInventoryManager.getInstance(appContext).syncInventoryToCloudAsync(force = true)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed unsuspending newly whitelisted packages")
            }
        }
    }

    private suspend fun reconcileProtectedPackages(
        bundle: DevicePolicyBundle,
        effectivePreviousPolicy: DevicePolicyBundle
    ) {
        for (pkg in bundle.protectedAppPackages) {
            try {
                SafeDpmGateway.setUninstallBlocked(appContext, pkg, true)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed setting uninstall blocked for protected package: $pkg")
            }
        }

        val unprotectPackages = effectivePreviousPolicy.protectedAppPackages - bundle.protectedAppPackages
        for (pkg in unprotectPackages) {
            try {
                SafeDpmGateway.setUninstallBlocked(appContext, pkg, false)
                Timber.tag(TAG).i("Cleared uninstall blocked for unprotected package: $pkg")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed clearing uninstall blocked for package: $pkg")
            }
        }

        try {
            val isAppsControlCurrentlyRestricted = SafeDpmGateway.hasUserRestriction(appContext, UserManager.DISALLOW_APPS_CONTROL)
            if (bundle.isClearAppDataAllowed) {
                if (isAppsControlCurrentlyRestricted) {
                    val result = SafeDpmGateway.clearUserRestriction(appContext, UserManager.DISALLOW_APPS_CONTROL)
                    if (result.isSuccess) {
                        Timber.tag(TAG).i("Cleared DISALLOW_APPS_CONTROL restriction (clearing app data allowed by policy)")
                    } else {
                        val msg = (result as? com.drmohammed.antiporn.telemetry.DpmExecutionResult.Failure)?.message ?: "unknown error"
                        Timber.tag(TAG).w("Failed to clear DISALLOW_APPS_CONTROL: $msg")
                    }
                }
            } else {
                if (!isAppsControlCurrentlyRestricted) {
                    val result = SafeDpmGateway.addUserRestriction(appContext, UserManager.DISALLOW_APPS_CONTROL)
                    if (result.isSuccess) {
                        Timber.tag(TAG).i("Enforced DISALLOW_APPS_CONTROL restriction for self-protection via SafeDpmGateway and ${bundle.protectedAppPackages.size} protected packages")
                    } else {
                        val msg = (result as? com.drmohammed.antiporn.telemetry.DpmExecutionResult.Failure)?.message ?: "unknown error"
                        Timber.tag(TAG).w("Failed to enforce DISALLOW_APPS_CONTROL: $msg")
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed reconciling DISALLOW_APPS_CONTROL restriction")
        }

        com.drmohammed.antiporn.shields.XiaomiDualAppsHelper.reconcilePolicy(
            appContext,
            bundle.isDualAppsAllowed
        )
        com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.reconcilePolicy(
            appContext,
            bundle.isGalaxyStoreVisible
        )
        com.drmohammed.antiporn.shields.TetheringRestrictionHelper.reconcileAsync(
            appContext,
            bundle.isTetheringBlocked
        )
    }

    private suspend fun queryApprovalsSafely(
        approvalRepo: ApprovalRepository,
        contextLabel: String
    ): List<PendingApprovalEntity> {
        return try {
            approvalRepo.getLocalPendingApprovals()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed querying local approvals in $contextLabel")
            emptyList()
        }
    }

    private suspend fun unsuspendAndApproveSafely(
        approvalRepo: ApprovalRepository,
        pkg: String,
        guardianName: String,
        label: String
    ) {
        try {
            val result = approvalRepo.unsuspendAndApprove(
                packageName = pkg,
                decidedBy = guardianName,
                syncToCloud = false
            )
            if (result != ApprovalDecisionResult.APPROVED && result != ApprovalDecisionResult.APPROVED_CURFEW_DEFERRED) {
                Timber.tag(TAG).w("Auto-approve $label '$pkg' returned non-approved outcome: $result")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed auto-approving $label '$pkg'")
        }
    }

    private fun logPackageSuspensionResult(
        actionLabel: String,
        attemptedCount: Int,
        result: DpmExecutionResult<Array<String>>
    ) {
        if (result.isSuccess) {
            val failed = result.getOrNull().orEmpty()
            val succeededCount = (attemptedCount - failed.size).coerceAtLeast(0)
            if (failed.isNotEmpty()) {
                Timber.tag(TAG).w("$actionLabel partially succeeded ($succeededCount/$attemptedCount); failed=${failed.joinToString()}")
            } else {
                Timber.tag(TAG).i("$actionLabel succeeded via SafeDpmGateway for $succeededCount package(s)")
            }
        } else {
            val failure = result as? DpmExecutionResult.Failure
            Timber.tag(TAG).e("$actionLabel failed via SafeDpmGateway: ${failure?.errorType} - ${failure?.message}")
        }
    }

    private fun reconcileAccessibilityAndCapabilities(bundle: DevicePolicyBundle) {
        if (AccessibilityPolicyCoordinator.isAccessibilityRequired(bundle)) {
            val standbyHealthyAndEligible =
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyHealthy(appContext) &&
                    com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isEligibleForOnDemand(appContext, bundle)
            val currentFg = com.drmohammed.antiporn.waqfa.engine.WaqfaForegroundWatcher
                .getInstance(appContext).lastForegroundPackage
            val fgNeedsA11y = !currentFg.isNullOrBlank() &&
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .requiresAccessibilityForPackage(appContext, bundle, currentFg)
            if (!standbyHealthyAndEligible || fgNeedsA11y) {
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .clearStandbyState(appContext)
            }
        }
        val reconcileResult = AccessibilityPolicyCoordinator.reconcile(appContext, bundle)

        if (reconcileResult is AccessibilityReconcileResult.NeedsManualActivation) {
            val isLocalVisionFallbackOnly =
                reconcileResult.reasons == setOf(AccessibilityRequirementReason.VISION_AI) &&
                    (ScreenAiProjectionService.isRunning || !bundle.isSupervised)
            if (isLocalVisionFallbackOnly) {
                cancelUrgentNotification(
                    NotificationRegistry.EVENT_REMOTE_A11Y_REQUIRED_ID,
                    dedupKey = "remote_a11y_required"
                )
            } else {
                postRemoteAccessibilityRequiredNotification(reconcileResult.reasons)
            }
        } else {
            cancelUrgentNotification(
                NotificationRegistry.EVENT_REMOTE_A11Y_REQUIRED_ID,
                dedupKey = "remote_a11y_required"
            )
        }

        val isA11yActive = AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(appContext)
        if (AccessibilityPolicyCoordinator.isUsageAccessRequired(bundle, isA11yActive = isA11yActive) &&
            !CurfewForegroundWatcher.hasUsageStatsPermission(appContext)
        ) {
            postRemoteUsageAccessRequiredNotification()
        } else {
            cancelUrgentNotification(
                NotificationRegistry.EVENT_REMOTE_USAGE_ACCESS_REQUIRED_ID,
                dedupKey = "remote_usage_access_required"
            )
        }

        if (!bundle.isScreenAiEnabledGlobally && ScreenAiProjectionService.isRunning) {
            try {
                appContext.stopService(Intent(appContext, ScreenAiProjectionService::class.java))
                Timber.tag(TAG).i("Stopped ScreenAiProjectionService because policy disabled Vision Guard AI")
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed stopping ScreenAiProjectionService during policy enforcement")
            }
        }
        AiInferenceCoordinator.activeInstance?.applySensitivityProfile(bundle.screenAiSensitivity)

        try {
            AccountabilityRepository.getInstance(appContext).syncWardCapabilitiesAsync(recordTamper = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Non-critical: failed scheduling ward capabilities sync after policy enforcement")
        }
    }

    private fun postRemoteAccessibilityRequiredNotification(reasons: Set<AccessibilityRequirementReason>) {
        if (reasons.isEmpty()) return
        try {
            val separator = appContext.getString(R.string.list_separator)
            val featureNames = reasons.map { reason ->
                when (reason) {
                    AccessibilityRequirementReason.PAGE_SHIELD -> appContext.getString(R.string.feature_name_page_shield)
                    AccessibilityRequirementReason.WAQFA_INSTANT -> appContext.getString(R.string.feature_name_waqfa)
                    AccessibilityRequirementReason.APP_TIMER -> appContext.getString(R.string.feature_name_app_timer)
                    AccessibilityRequirementReason.VISION_AI -> appContext.getString(R.string.feature_name_vision_ai)
                    AccessibilityRequirementReason.WORD_SHIELD -> appContext.getString(R.string.feature_name_word_shield)
                    AccessibilityRequirementReason.HIDDEN_BROWSER_SHIELD -> appContext.getString(R.string.feature_name_hidden_browser_shield)
                    AccessibilityRequirementReason.UNMANAGED_BROWSER_GUARD -> appContext.getString(R.string.feature_name_unmanaged_browser_guard)
                    AccessibilityRequirementReason.CUSTOM_SHIELD -> appContext.getString(R.string.feature_name_custom_shield)
                    AccessibilityRequirementReason.RECENTS_LOCK_GUARD -> appContext.getString(R.string.feature_name_recents_lock_guard)
                }
            }.joinToString(separator)

            val title = appContext.getString(R.string.notif_remote_a11y_required_title)
            val message = appContext.getString(R.string.notif_remote_a11y_required_msg, featureNames)
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.SYSTEM,
                title = title,
                message = message,
                dedupKey = "remote_a11y_required",
                cooldownMs = 15 * 60 * 1000L,
                actionType = NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS,
                systemNotificationId = NotificationRegistry.EVENT_REMOTE_A11Y_REQUIRED_ID,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 3
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not post remote accessibility required notification")
        }
    }

    private fun postRemoteUsageAccessRequiredNotification() {
        try {
            val title = appContext.getString(R.string.notif_remote_usage_access_required_title)
            val message = appContext.getString(R.string.notif_remote_usage_access_required_msg)
            AppNotificationManager.getInstance(appContext).postEventNotification(
                category = NotificationCategory.SYSTEM,
                title = title,
                message = message,
                dedupKey = "remote_usage_access_required",
                cooldownMs = 15 * 60 * 1000L,
                actionType = NotificationActionType.OPEN_USAGE_ACCESS_SETTINGS,
                systemNotificationId = NotificationRegistry.EVENT_REMOTE_USAGE_ACCESS_REQUIRED_ID,
                channelId = NotificationRegistry.CHANNEL_ID_PROTECTION_EVENTS,
                postSystemNotification = true,
                importance = 3
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not post remote usage access required notification")
        }
    }

    private fun cancelUrgentNotification(notificationId: Int, dedupKey: String? = null) {
        try {
            val notifManager = AppNotificationManager.getInstance(appContext)
            notifManager.cancelSystemNotification(notificationId)
            if (!dedupKey.isNullOrBlank()) {
                notifManager.dismissNotificationsByDedupKeys(listOf(dedupKey))
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Could not cancel notification $notificationId")
        }
    }

    companion object {
        private const val TAG = "AntiPorn_PolicyEnforcer"
    }
}
