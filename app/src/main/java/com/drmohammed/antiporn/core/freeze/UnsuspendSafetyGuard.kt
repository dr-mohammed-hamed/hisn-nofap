package com.drmohammed.antiporn.core.freeze

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.local.db.entity.PendingApprovalEntity
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import timber.log.Timber

/**
 * Outcome of querying [UnsuspendSafetyGuard] before unsuspending any package via DPM.
 */
sealed interface UnsuspendDecision {
    data object Allowed : UnsuspendDecision

    data class Blocked(
        val reason: BlockReason,
        val ownerShieldId: String? = null
    ) : UnsuspendDecision

    enum class BlockReason {
        BLACKLISTED_247,
        CURFEW_OR_FORTRESS_ACTIVE,
        ACTIVE_FREEZE_LEASE,
        UNAPPROVED_OR_REJECTED_INSTALL,
        UNMANAGED_BROWSER_GUARD
    }
}

/**
 * Single source of truth guarding every package-unsuspend path against accidentally lifting
 * active shield freeze leases (`waqfa`, `page_shield`, `word_shield`, `app_timer`),
 * 24/7 blacklists, active curfew/fortress blocks, or explicitly rejected installations.
 */
object UnsuspendSafetyGuard {

    private const val TAG = "AntiPorn_UnsuspendGuard"

    @VisibleForTesting
    @Volatile
    internal var activeLeasesProviderOverride: ((Context, String) -> List<FreezeLeaseStore.FreezeLease>)? = null

    @VisibleForTesting
    @Volatile
    internal var curfewBlockingOverride: ((Context, String) -> Boolean)? = null

    @VisibleForTesting
    @Volatile
    internal var approvalsProviderOverride: ((Context) -> List<PendingApprovalEntity>)? = null

    fun hasActiveTemporaryFreeze(
        context: Context,
        packageName: String,
        ignoredFreezeOwners: Set<String> = emptySet()
    ): Boolean = firstBlockingLease(context, packageName, ignoredFreezeOwners) != null

    fun evaluateUnsuspend(
        context: Context,
        packageName: String,
        policy: DevicePolicyBundle,
        allowOverrideRejected: Boolean = false,
        ignoredFreezeOwners: Set<String> = emptySet(),
        isCurfewOrFortressBlockingPkg: ((String) -> Boolean)? = null
    ): UnsuspendDecision {
        val appContext = context.applicationContext ?: context

        if (policy.customBlacklistPackages.any { it.equals(packageName, ignoreCase = true) } ||
            AppPolicyRegistry.isPermanentlyBlacklisted(packageName)
        ) {
            return UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.BLACKLISTED_247)
        }

        val activeLease = firstBlockingLease(appContext, packageName, ignoredFreezeOwners)
        if (activeLease != null) {
            return UnsuspendDecision.Blocked(
                reason = UnsuspendDecision.BlockReason.ACTIVE_FREEZE_LEASE,
                ownerShieldId = activeLease.ownerShieldId
            )
        }

        val blockedByCurfew = isCurfewOrFortressBlockingPkg?.invoke(packageName)
            ?: defaultCurfewBlockingCheck(appContext, packageName)
        if (blockedByCurfew) {
            return UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.CURFEW_OR_FORTRESS_ACTIVE)
        }

        if (com.drmohammed.antiporn.browserguard.engine.UnmanagedBrowserEnforcementHelper
                .isSuspendedByUnmanagedGuard(appContext, packageName)
        ) {
            return UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNMANAGED_BROWSER_GUARD)
        }

        if (!allowOverrideRejected) {
            val isTargetedByNewInstall = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
                .isPackageTargeted(appContext, packageName, policy)
            val approvalReason = checkApprovalsFailClosed(appContext, packageName, isTargetedByNewInstall)
            if (approvalReason != null) {
                return approvalReason
            }
        }

        return UnsuspendDecision.Allowed
    }

    fun filterSafeToUnsuspend(
        context: Context,
        candidates: Iterable<String>,
        policy: DevicePolicyBundle,
        allowOverrideRejected: Boolean = false,
        ignoredFreezeOwners: Set<String> = emptySet(),
        isCurfewOrFortressBlockingPkg: ((String) -> Boolean)? = null
    ): List<String> = candidates.filter { pkg ->
        val decision = evaluateUnsuspend(
            context = context,
            packageName = pkg,
            policy = policy,
            allowOverrideRejected = allowOverrideRejected,
            ignoredFreezeOwners = ignoredFreezeOwners,
            isCurfewOrFortressBlockingPkg = isCurfewOrFortressBlockingPkg
        )
        if (decision is UnsuspendDecision.Blocked) {
            Timber.tag(TAG).d(
                "Blocked unsuspend of %s (reason=%s, shield=%s)",
                pkg, decision.reason, decision.ownerShieldId
            )
            false
        } else {
            true
        }
    }

    private fun firstBlockingLease(
        context: Context,
        packageName: String,
        ignoredFreezeOwners: Set<String>
    ): FreezeLeaseStore.FreezeLease? {
        activeLeasesProviderOverride?.let { provider ->
            return provider(context, packageName).firstOrNull { it.ownerShieldId !in ignoredFreezeOwners }
        }
        val activeMap = AppFreezeLeaseManager.getActiveLeasesSnapshot(context)
        return activeMap[packageName]?.firstOrNull { it.ownerShieldId !in ignoredFreezeOwners }
    }

    private fun defaultCurfewBlockingCheck(context: Context, packageName: String): Boolean {
        curfewBlockingOverride?.let { return it(context, packageName) }
        if (!CurfewEnforcer.isEffectiveBlockActive(context)) return false
        val effectiveProfile = EffectiveRestrictionResolver.resolve(context)
        val storesAndSearch = CurfewConfig.OEM_APP_STORES + CurfewConfig.CURFEW_SEARCH_APPS
        return CurfewAppResolver.isPackageTargetedForSuspension(context, packageName, effectiveProfile) ||
            (effectiveProfile.shouldRestrictAppStoresAndSearch && storesAndSearch.contains(packageName))
    }

    private fun checkApprovalsFailClosed(
        context: Context,
        packageName: String,
        lockNewInstallsUntilApproved: Boolean
    ): UnsuspendDecision.Blocked? {
        return try {
            val approvals = approvalsProviderOverride?.invoke(context)
                ?: ApprovalRepository.getInstance(context).getLocalPendingApprovals()
            val record = approvals.firstOrNull { it.packageName.equals(packageName, ignoreCase = true) } ?: return null
            val blocked = record.isRejected || (lockNewInstallsUntilApproved && !record.isApproved)
            if (blocked) {
                UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNAPPROVED_OR_REJECTED_INSTALL)
            } else {
                null
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed reading approvals for %s; failing closed", packageName)
            UnsuspendDecision.Blocked(UnsuspendDecision.BlockReason.UNAPPROVED_OR_REJECTED_INSTALL)
        }
    }
}
