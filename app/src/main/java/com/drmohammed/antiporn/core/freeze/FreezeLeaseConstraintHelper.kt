package com.drmohammed.antiporn.core.freeze

import android.content.Context
import android.view.inputmethod.InputMethodManager
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.telemetry.SelfPackageDpmGuard
import timber.log.Timber

/**
 * Constraint, immunity, and DPM suspension helpers supporting [AppFreezeLeaseManager].
 */
internal object FreezeLeaseConstraintHelper {

    private const val TAG = "AntiPorn_FreezeMgr"

    fun isImmunePackage(context: Context, packageName: String): Boolean {
        AppFreezeLeaseManager.immuneCheckOverride?.let { return it(context, packageName) }
        if (packageName == context.packageName || AppPolicyRegistry.isImmune(packageName)) return true
        val essentialImmune = try {
            CurfewAppResolver.resolveEssentialImmunePackages(context)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed resolving essential immune packages")
            emptySet()
        }
        if (essentialImmune.contains(packageName)) return true

        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.any { it?.packageName == packageName } == true
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed checking enabled IME list")
            false
        }
    }

    fun hasActiveExternalConstraint(context: Context, packageName: String): Boolean {
        AppFreezeLeaseManager.externalConstraintOverride?.let { return it(context, packageName) }

        if (CurfewEnforcer.isEffectiveBlockActive(context)) {
            val effectiveProfile = EffectiveRestrictionResolver.resolve(context)
            val storesAndSearch = CurfewConfig.OEM_APP_STORES + CurfewConfig.CURFEW_SEARCH_APPS
            if (CurfewAppResolver.isPackageTargetedForSuspension(context, packageName, effectiveProfile) ||
                (effectiveProfile.shouldRestrictAppStoresAndSearch && storesAndSearch.contains(packageName))
            ) {
                return true
            }
        }

        if (AppPolicyRegistry.isPermanentlyBlacklisted(packageName)) return true

        val policy = try {
            PolicyRepository.getInstance(context).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed reading policy in hasActiveExternalConstraint; failing closed")
            return true
        }
        if (policy.customBlacklistPackages.any { it.equals(packageName, ignoreCase = true) }) return true

        val isTargetedByNewInstall = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
            .isPackageTargeted(context, packageName, policy)
        return isBlockedByApprovalRecord(context, packageName, isTargetedByNewInstall)
    }

    private fun isBlockedByApprovalRecord(
        context: Context,
        packageName: String,
        lockNewInstallsUntilApproved: Boolean
    ): Boolean {
        AppFreezeLeaseManager.rejectedCheckOverride?.let { if (it(context, packageName)) return true }
        return try {
            val approvals = ApprovalRepository.getInstance(context).getLocalPendingApprovals()
            approvals.any { record ->
                record.packageName.equals(packageName, ignoreCase = true) &&
                    (record.isRejected || (lockNewInstallsUntilApproved && !record.isApproved))
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error checking approvals for %s; failing closed", packageName)
            true
        }
    }

    fun suspendPackage(context: Context, packageName: String, suspend: Boolean): Boolean {
        val selfPkg = SelfPackageDpmGuard.resolveSelfPackageName(context)
        if (suspend && selfPkg != null && packageName == selfPkg) {
            SelfPackageDpmGuard.recordSelfProtectionBlock(context, "SELF_SUSPEND_BLOCKED", selfPkg)
            return false
        }
        AppFreezeLeaseManager.dpmSuspendOverride?.let { return it(context, packageName, suspend) }
        if (!SafeDpmGateway.isDeviceOwner(context)) {
            Timber.tag(TAG).w("Device Owner missing; skipping setPackagesSuspended(%s, %s)", packageName, suspend)
            return false
        }
        return try {
            if (suspend) {
                PackageFreezeEngine.freezePackageBlocking(context, packageName).isSuccess
            } else {
                PackageFreezeEngine.unfreezePackageBlocking(context, packageName)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error setting package suspended=%s for %s", suspend, packageName)
            false
        }
    }
}
