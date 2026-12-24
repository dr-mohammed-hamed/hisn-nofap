package com.drmohammed.antiporn.telemetry

import android.content.Context
import timber.log.Timber

/**
 * Enforces the hard self-protection invariant for [SafeDpmPackageBridge]:
 * Hisn must never suspend or hide its own host package via DevicePolicyManager.
 */
internal object SelfPackageDpmGuard {

    private const val TAG = "AntiPorn_DpmBridge"

    fun resolveSelfPackageName(context: Context): String? {
        val appPkg = runCatching {
            context.applicationContext?.packageName?.takeIf { it.isNotBlank() }
        }.onFailure { e ->
            Timber.tag(TAG).d(e, "Failed resolving applicationContext.packageName")
        }.getOrNull()
        if (appPkg != null) return appPkg
        return runCatching {
            context.packageName?.takeIf { it.isNotBlank() }
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed resolving context.packageName for self-protection check")
        }.getOrNull()
    }

    fun recordSelfProtectionBlock(context: Context, actionName: String, selfPkg: String) {
        Timber.tag(TAG).w("Blocked self-targeting DPM call [%s] for %s", actionName, selfPkg)
        runCatching {
            BlackBoxRecorder.recordDpm(
                context = context,
                action = actionName,
                latencyMs = 0L,
                isSuccess = false,
                details = "pkg=$selfPkg",
                error = "Self-protection invariant blocked operation on host package"
            )
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed recording %s in BlackBoxRecorder", actionName)
        }
    }

    fun <T> buildBlockedFailure(
        actionName: String,
        selfPkg: String,
        message: String = "Refused self-targeting DPM operation ($selfPkg)"
    ): DpmExecutionResult<T> = DpmExecutionResult.Failure(
        errorType = DpmErrorType.SECURITY_EXCEPTION,
        message = message,
        executionTimeMs = 0L,
        actionName = actionName
    )

    fun <T> selfBlockFailure(
        context: Context,
        blackBoxAction: String,
        actionName: String,
        selfPkg: String
    ): DpmExecutionResult<T> {
        recordSelfProtectionBlock(context, blackBoxAction, selfPkg)
        return buildBlockedFailure(actionName = actionName, selfPkg = selfPkg)
    }

    fun sanitizeSuspendTargets(
        context: Context,
        packages: Array<String>,
        suspended: Boolean
    ): Pair<Array<String>, String?> {
        if (!suspended) return packages to null
        val selfPkg = resolveSelfPackageName(context) ?: run {
            Timber.tag(TAG).w("Host package name unavailable during suspend guard check; proceeding safely")
            return packages to null
        }
        if (packages.none { it == selfPkg }) return packages to null
        recordSelfProtectionBlock(context, "SELF_SUSPEND_BLOCKED", selfPkg)
        return packages.filterNot { it == selfPkg }.toTypedArray() to selfPkg
    }

    @Suppress("UNCHECKED_CAST")
    fun mergeBlockedSelfResult(
        result: DpmExecutionResult<Array<String>>,
        blockedSelfPkg: String?
    ): DpmExecutionResult<Array<String>> =
        if (blockedSelfPkg != null && result is DpmExecutionResult.Success) {
            val existing = (result.data as Array<String>?)?.toList().orEmpty()
            result.copy(data = (existing + blockedSelfPkg).distinct().toTypedArray())
        } else {
            result
        }
}
