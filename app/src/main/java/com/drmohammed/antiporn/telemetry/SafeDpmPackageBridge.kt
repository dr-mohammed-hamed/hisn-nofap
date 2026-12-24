package com.drmohammed.antiporn.telemetry

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * Domain bridge providing type-safe Android Enterprise operations for application and package lifecycle management.
 */
interface SafeDpmPackageBridge : SafeDpmBaseGateway {

    /**
     * Suspends or unsuspends [packages]. When suspending, the host package is always stripped:
     * a solo host target returns [DpmExecutionResult.Failure], while a mixed batch executes
     * on the remaining targets and reports the host package inside [DpmExecutionResult.Success.data].
     */
    suspend fun setPackagesSuspended(
        context: Context,
        packages: Array<String>,
        suspended: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Array<String>> {
        val (targets, blockedSelfPkg) = SelfPackageDpmGuard.sanitizeSuspendTargets(context, packages, suspended)
        if (blockedSelfPkg != null && targets.isEmpty()) {
            return SelfPackageDpmGuard.buildBlockedFailure("setPackagesSuspended", blockedSelfPkg)
        }
        val result = execute(context, tag, "setPackagesSuspended", "suspended=$suspended, count=${targets.size}") { dpm, admin ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) (dpm.setPackagesSuspended(admin, targets, suspended) as Array<String>?) ?: emptyArray() else emptyArray()
        }
        return SelfPackageDpmGuard.mergeBlockedSelfResult(result, blockedSelfPkg)
    }

    /** Blocking variant of [setPackagesSuspended] with identical host-protection semantics. */
    fun setPackagesSuspendedBlocking(
        context: Context,
        packages: Array<String>,
        suspended: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Array<String>> {
        val (targets, blockedSelfPkg) = SelfPackageDpmGuard.sanitizeSuspendTargets(context, packages, suspended)
        if (blockedSelfPkg != null && targets.isEmpty()) {
            return SelfPackageDpmGuard.buildBlockedFailure("setPackagesSuspendedBlocking", blockedSelfPkg)
        }
        val result = executeBlocking(context, tag, "setPackagesSuspendedBlocking", "suspended=$suspended, count=${targets.size}") { dpm, admin ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) (dpm.setPackagesSuspended(admin, targets, suspended) as Array<String>?) ?: emptyArray() else emptyArray()
        }
        return SelfPackageDpmGuard.mergeBlockedSelfResult(result, blockedSelfPkg)
    }

    suspend fun isPackageSuspended(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = execute(
        context = context,
        tag = tag,
        actionName = "isPackageSuspended",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            dpm.isPackageSuspended(admin, packageName)
        } else {
            false
        }
    }

    fun isPackageSuspendedBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "isPackageSuspendedBlocking",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            dpm.isPackageSuspended(admin, packageName)
        } else {
            false
        }
    }

    suspend fun setApplicationHidden(
        context: Context,
        packageName: String,
        hidden: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> {
        val selfPkg = SelfPackageDpmGuard.resolveSelfPackageName(context)
        if (hidden && selfPkg != null && packageName == selfPkg) {
            return SelfPackageDpmGuard.selfBlockFailure(context, "SELF_HIDE_BLOCKED", "setApplicationHidden", selfPkg)
        }
        return execute(context, tag, "setApplicationHidden", "pkg=$packageName, hidden=$hidden") { dpm, admin ->
            dpm.setApplicationHidden(admin, packageName, hidden)
        }
    }

    fun setApplicationHiddenBlocking(
        context: Context,
        packageName: String,
        hidden: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> {
        val selfPkg = SelfPackageDpmGuard.resolveSelfPackageName(context)
        if (hidden && selfPkg != null && packageName == selfPkg) {
            return SelfPackageDpmGuard.selfBlockFailure(context, "SELF_HIDE_BLOCKED", "setApplicationHiddenBlocking", selfPkg)
        }
        return executeBlocking(context, tag, "setApplicationHiddenBlocking", "pkg=$packageName, hidden=$hidden") { dpm, admin ->
            dpm.setApplicationHidden(admin, packageName, hidden)
        }
    }

    suspend fun isApplicationHidden(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = execute(
        context = context,
        tag = tag,
        actionName = "isApplicationHidden",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.isApplicationHidden(admin, packageName)
    }

    fun isApplicationHiddenBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "isApplicationHiddenBlocking",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.isApplicationHidden(admin, packageName)
    }

    suspend fun setUninstallBlocked(
        context: Context,
        packageName: String,
        blocked: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setUninstallBlocked",
        metadata = "pkg=$packageName, blocked=$blocked"
    ) { dpm, admin ->
        dpm.setUninstallBlocked(admin, packageName, blocked)
    }

    fun setUninstallBlockedBlocking(
        context: Context,
        packageName: String,
        blocked: Boolean,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setUninstallBlockedBlocking",
        metadata = "pkg=$packageName, blocked=$blocked"
    ) { dpm, admin ->
        dpm.setUninstallBlocked(admin, packageName, blocked)
    }

    suspend fun isUninstallBlocked(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = execute(
        context = context,
        tag = tag,
        actionName = "isUninstallBlocked",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.isUninstallBlocked(admin, packageName)
    }

    fun isUninstallBlockedBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM,
        recordSuccess: Boolean = false
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "isUninstallBlockedBlocking",
        metadata = "pkg=$packageName",
        recordSuccess = recordSuccess
    ) { dpm, admin ->
        dpm.isUninstallBlocked(admin, packageName)
    }

    suspend fun setApplicationRestrictions(
        context: Context,
        packageName: String,
        restrictions: Bundle,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "setApplicationRestrictions",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.setApplicationRestrictions(admin, packageName, restrictions)
    }

    fun setApplicationRestrictionsBlocking(
        context: Context,
        packageName: String,
        restrictions: Bundle,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setApplicationRestrictionsBlocking",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.setApplicationRestrictions(admin, packageName, restrictions)
    }

    fun getApplicationRestrictionsBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Bundle?> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "getApplicationRestrictionsBlocking",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.getApplicationRestrictions(admin, packageName)
    }

    suspend fun setPackageSuspendedWithMessage(
        context: Context,
        packageName: String,
        @Suppress("UNUSED_PARAMETER") message: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> {
        val selfPkg = SelfPackageDpmGuard.resolveSelfPackageName(context)
        if (selfPkg != null && packageName == selfPkg) {
            return SelfPackageDpmGuard.selfBlockFailure(context, "SELF_SUSPEND_BLOCKED", "setPackageSuspendedWithMessage", selfPkg)
        }
        return execute(context, tag, "setPackageSuspendedWithMessage", "pkg=$packageName") { dpm, admin ->
            setSinglePackageSuspended(dpm, admin, packageName)
        }
    }

    fun setPackageSuspendedWithMessageBlocking(
        context: Context,
        packageName: String,
        @Suppress("UNUSED_PARAMETER") message: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> {
        val selfPkg = SelfPackageDpmGuard.resolveSelfPackageName(context)
        if (selfPkg != null && packageName == selfPkg) {
            return SelfPackageDpmGuard.selfBlockFailure(context, "SELF_SUSPEND_BLOCKED", "setPackageSuspendedWithMessageBlocking", selfPkg)
        }
        return executeBlocking(context, tag, "setPackageSuspendedWithMessageBlocking", "pkg=$packageName") { dpm, admin ->
            setSinglePackageSuspended(dpm, admin, packageName)
        }
    }

    private fun setSinglePackageSuspended(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        packageName: String
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val failed = dpm.setPackagesSuspended(admin, arrayOf(packageName), true) as Array<String>?
            failed == null || !failed.contains(packageName)
        } else {
            false
        }
    }

    suspend fun enableSystemApp(
        context: Context,
        intent: Intent,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = execute(
        context = context,
        tag = tag,
        actionName = "enableSystemAppByIntent",
        metadata = "intent=$intent"
    ) { dpm, admin ->
        dpm.enableSystemApp(admin, intent)
    }

    fun enableSystemAppBlocking(
        context: Context,
        intent: Intent,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Int> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "enableSystemAppByIntentBlocking",
        metadata = "intent=$intent"
    ) { dpm, admin ->
        dpm.enableSystemApp(admin, intent)
    }

    suspend fun enableSystemApp(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = execute(
        context = context,
        tag = tag,
        actionName = "enableSystemAppByPackage",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.enableSystemApp(admin, packageName)
    }

    fun enableSystemAppBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "enableSystemAppByPackageBlocking",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.enableSystemApp(admin, packageName)
    }

    suspend fun setPermissionGrantState(
        context: Context,
        packageName: String,
        permission: String,
        grantState: Int,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> = execute(
        context = context,
        tag = tag,
        actionName = "setPermissionGrantState",
        metadata = "pkg=$packageName, perm=$permission, state=$grantState"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            dpm.setPermissionGrantState(admin, packageName, permission, grantState)
        } else {
            false
        }
    }

    fun setPermissionGrantStateBlocking(
        context: Context,
        packageName: String,
        permission: String,
        grantState: Int,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Boolean> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "setPermissionGrantStateBlocking",
        metadata = "pkg=$packageName, perm=$permission, state=$grantState"
    ) { dpm, admin ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            dpm.setPermissionGrantState(admin, packageName, permission, grantState)
        } else {
            false
        }
    }
}
