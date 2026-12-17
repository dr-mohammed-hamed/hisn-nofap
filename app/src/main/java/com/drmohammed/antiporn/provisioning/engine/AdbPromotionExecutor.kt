package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.DataSaverGuard
import com.drmohammed.antiporn.core.network.SocketBlockClassifier
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.ADMIN_COMPONENT_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.isDpmUserOptionUnsupported
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.sanitizeUserFacingError
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.net.InetSocketAddress
import java.net.Socket

internal sealed class SetupBypassOutcome {
    data object Success : SetupBypassOutcome()
    data class OemPermissionRequired(val oemType: OemPermissionType, val message: String) : SetupBypassOutcome()
    data class SecondaryUsersError(val rawOutput: String) : SetupBypassOutcome()
    data class AccountsBlockedFailure(val rawOutput: String) : SetupBypassOutcome()
    data class FallbackToPackageFreeze(val didSetupBypass: Boolean, val reason: String) : SetupBypassOutcome()
    data class HardStopFailure(val message: String) : SetupBypassOutcome()
}

/**
 * Executes low-level ADB shell commands for zero-account Device Owner promotion,
 * Private DNS pre-provisioning, and OEM fail-fast permission diagnostics.
 */
internal object AdbPromotionExecutor {

    private const val TAG = "AntiPorn_PromoterExec"

    @VisibleForTesting
    internal fun filterSafePackagesForFreeze(packages: Collection<String>): List<String> =
        AdbPackageFreezeManager.filterSafePackagesForFreeze(packages)

    internal fun isDpmOwnerSetSuccess(output: String): Boolean =
        (output.contains("Success", ignoreCase = true) || output.contains("device owner set", ignoreCase = true)) &&
            !output.contains("error", ignoreCase = true) && !output.contains("exception", ignoreCase = true)

    internal fun isPermissionDenialOutput(lower: String): Boolean =
        lower.contains("securityexception") || lower.contains("permission denial") ||
            lower.contains("usb debugging (security settings)") || lower.contains("permission monitoring")

    private fun isAccountsBlockedOutput(lower: String): Boolean =
        lower.contains("already some accounts") || lower.contains("accounts on the device") ||
            lower.contains("has accounts") || lower.contains("account(s) on the device") ||
            lower.contains("existing accounts")

    internal fun buildOemPermissionOutcome(context: Context?, rawOutput: String, isRealmeOrOppo: Boolean): SetupBypassOutcome.OemPermissionRequired {
        val oemType = if (isRealmeOrOppo) OemPermissionType.REALME_OPPO_PERMISSION_MONITORING else OemPermissionType.XIAOMI_SECURITY_SETTINGS
        val defaultMsg = if (isRealmeOrOppo) {
            "Disable permission monitoring in Developer options and retry."
        } else {
            "Enable USB debugging (Security settings) in Developer options and retry."
        }
        val msg = context.safeGetString(
            if (isRealmeOrOppo) R.string.provisioning_error_realme_permission_monitoring else R.string.provisioning_error_xiaomi_security_settings
        ) ?: sanitizeUserFacingError(rawOutput).ifBlank { defaultMsg }
        return SetupBypassOutcome.OemPermissionRequired(oemType, msg)
    }

    private fun buildOemOrHardStop(context: Context?, rawOutput: String, isXiaomi: Boolean, isRealmeOrOppo: Boolean): SetupBypassOutcome =
        if (isRealmeOrOppo || isXiaomi) buildOemPermissionOutcome(context, rawOutput, isRealmeOrOppo)
        else SetupBypassOutcome.HardStopFailure(formatFriendlyError(context, rawOutput))

    internal fun classifySetupBypassOutput(context: Context?, output: String, isXiaomi: Boolean, isRealmeOrOppo: Boolean): SetupBypassOutcome {
        if (isDpmOwnerSetSuccess(output)) return SetupBypassOutcome.Success
        val lower = output.lowercase()
        return when {
            lower.contains("already several users") || lower.contains("user 150") || lower.contains("user 95") ->
                SetupBypassOutcome.SecondaryUsersError(output)
            isPermissionDenialOutput(lower) -> buildOemOrHardStop(context, output, isXiaomi, isRealmeOrOppo)
            isAccountsBlockedOutput(lower) -> SetupBypassOutcome.AccountsBlockedFailure(output)
            !lower.contains("already provisioned") && lower.contains("already") && lower.contains("owner") ->
                SetupBypassOutcome.HardStopFailure(context.safeGetString(R.string.provisioning_error_already_device_owner) ?: sanitizeUserFacingError(output))
            lower.contains("precondition 99") ->
                SetupBypassOutcome.HardStopFailure(context.safeGetString(R.string.provisioning_error_realme_precondition) ?: sanitizeUserFacingError(output))
            else -> SetupBypassOutcome.HardStopFailure(formatFriendlyError(context, output))
        }
    }

    suspend fun executeZeroAccountPromotion(
        context: Context,
        client: AdbClient,
        adminComponent: String,
        userId: Int = 0,
        reconnectProvider: (suspend () -> AdbClient?)? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE }
    ): PromotionResult = executeZeroAccountPromotionWithShell(
        context = context, adminComponent = adminComponent, userId = userId,
        shellExecutor = { cmd -> client.shell(cmd) }, reconnectProvider = reconnectProvider,
        postPromotionVerifier = { appCtx, uid, didBypass -> AdbPostPromotionVerifier.verifyAndFinalize(appCtx, client, uid, didBypass, reconnectProvider) },
        packageFreezeRunner = { appCtx, comp, uid ->
            AdbPackageFreezeManager.executePackageFreezePromotion(
                appCtx, client, comp, uid, reconnectProvider, remainingBudgetMsProvider = remainingBudgetMsProvider
            )
        },
        prefetchedPackageFreezeRunner = { appCtx, comp, uid, prefetchedAudit ->
            AdbPackageFreezeManager.executePackageFreezePromotion(
                appCtx, client, comp, uid, reconnectProvider,
                prefetchedAudit = prefetchedAudit,
                remainingBudgetMsProvider = remainingBudgetMsProvider
            )
        }
    )

    @VisibleForTesting
    internal suspend fun executeZeroAccountPromotionWithShell(
        context: Context,
        adminComponent: String,
        userId: Int = 0,
        shellExecutor: suspend (String) -> ShellResult,
        reconnectProvider: (suspend () -> AdbClient?)? = null,
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        hasUsageStatsChecker: (Context) -> Boolean = { com.drmohammed.antiporn.curfew.CurfewForegroundWatcher.hasUsageStatsPermission(it) },
        blockingUsersInspector: suspend (Context) -> List<BlockingSecondaryUser> = { AdbSecondaryUserInspector.inspectBlockingUsersWithShell(it, shellExecutor) },
        sdkVersionProvider: suspend () -> Int = { shellExecutor("getprop ro.build.version.sdk").stdoutText.trim().toIntOrNull() ?: Build.VERSION.SDK_INT },
        isXiaomi: Boolean = OemProvisioningHelper.isXiaomi(),
        isRealmeOrOppo: Boolean = OemProvisioningHelper.isRealmeOrOppo(),
        postPromotionVerifier: suspend (Context, Int, Boolean) -> PromotionResult,
        packageFreezeRunner: suspend (Context, String, Int) -> PromotionResult,
        prefetchedPackageFreezeRunner: (suspend (Context, String, Int, AccountAuditReport?) -> PromotionResult)? = null,
        localMultiAuthenticatorProvider: (Context) -> LocalAuthDiscoveryResult = { AdbAccountInspector.buildLocalMultiAuthenticatorDiscovery(it) },
        liveConnectivityProbe: suspend (Context) -> Unit = { defaultLiveConnectivityProbeProvider(it) }
    ): PromotionResult {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }

        val appContext = context.applicationContext ?: context
        suspend fun finalizeIfSuccess(result: PromotionResult): PromotionResult {
            if (result is PromotionResult.Success) {
                verifyLiveAppConnectivity(appContext, liveConnectivityProbe)
            }
            return result
        }

        AdbPackageFreezeManager.healStrandedPackagesWithShell(appContext, shellExecutor)
        if (ProvisioningFreezeRecoveryStore.getPendingLedger(appContext) != null) {
            return PromotionResult.Failure(appContext.safeGetString(R.string.provisioning_error_heal_failed) ?: "Could not re-enable stranded apps via Wireless ADB.")
        }
        if (isDeviceOwnerChecker(appContext)) return finalizeIfSuccess(postPromotionVerifier(appContext, userId, true))

        val blockingUsers = blockingUsersInspector(appContext)
        if (blockingUsers.isNotEmpty()) {
            Timber.tag(TAG).w("Found ${blockingUsers.size} blocking secondary user(s); pausing promotion")
            return PromotionResult.SecondaryUsersBlocking(blockingUsers)
        }
        val sdkVersion = sdkVersionProvider()
        grantPrivilegedAppOpsAndPermissions(
            appContext, shellExecutor, canWriteSecureSettingsChecker, hasUsageStatsChecker, isXiaomi, isRealmeOrOppo, sdkVersion
        )?.let { return it }
        provisionPrivateDnsViaAdbWithShell(appContext, shellExecutor)
        val fastPath = tryFastPathZeroAccountPromotion(
            appContext, shellExecutor, adminComponent, userId, isXiaomi, isRealmeOrOppo,
            blockingUsersInspector, postPromotionVerifier, localMultiAuthenticatorProvider
        )
        fastPath.promotionResult?.let { return finalizeIfSuccess(it) }

        Timber.tag(TAG).i("Executing zero-account promotion on Android SDK $sdkVersion for user $userId")
        if (sdkVersion >= 31) {
            return when (val outcome = executeSetupBypassPromotion(appContext, shellExecutor, adminComponent, userId, isXiaomi, isRealmeOrOppo)) {
                is SetupBypassOutcome.Success -> finalizeIfSuccess(postPromotionVerifier(appContext, userId, true))
                is SetupBypassOutcome.OemPermissionRequired -> PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
                is SetupBypassOutcome.SecondaryUsersError -> recheckSecondaryUsersOrFail(appContext, blockingUsersInspector, outcome.rawOutput)
                is SetupBypassOutcome.HardStopFailure -> PromotionResult.Failure(outcome.message)
                is SetupBypassOutcome.AccountsBlockedFailure -> {
                    Timber.tag(TAG).w("Setup bypass blocked by accounts; invoking triple-failsafe package freeze")
                    delay(1500L)
                    finalizeIfSuccess(
                        runPackageFreezeAndVerify(
                            appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                            prefetchedAudit = null, postPromotionVerifier = postPromotionVerifier, didSetupBypass = true
                        )
                    )
                }
                is SetupBypassOutcome.FallbackToPackageFreeze -> {
                    Timber.tag(TAG).w("Setup bypass unavailable (${outcome.reason}); falling back to package freeze")
                    if (outcome.didSetupBypass) delay(1500L)
                    finalizeIfSuccess(
                        runPackageFreezeAndVerify(
                            appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                            prefetchedAudit = null, postPromotionVerifier = postPromotionVerifier, didSetupBypass = outcome.didSetupBypass
                        )
                    )
                }
            }
        }
        return finalizeIfSuccess(
            runPackageFreezeAndVerify(
                appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                prefetchedAudit = fastPath.auditReport, postPromotionVerifier = postPromotionVerifier, didSetupBypass = false
            )
        )
    }

    private const val LIVE_NET_CHECK_TIMEOUT_MS = 3_000
    private const val LIVE_NET_CHECK_HOST = "1.1.1.1"
    private const val LIVE_NET_CHECK_PORT = 443

    @VisibleForTesting
    @Volatile
    internal var defaultLiveConnectivityProbeProvider: suspend (Context) -> Unit = {
        defaultLiveConnectivityProbe()
    }

    internal suspend fun defaultLiveConnectivityProbe() = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(LIVE_NET_CHECK_HOST, LIVE_NET_CHECK_PORT), LIVE_NET_CHECK_TIMEOUT_MS)
        }
    }

    /**
     * Non-blocking post-promotion outbound connectivity self-test.
     * Records `ADB_POST_PROVISION_NET_CHECK` in [BlackBoxRecorder] and notifies
     * [AppNetworkHealthMonitor] if a permission denial (`EACCES`) or Data Saver block is detected.
     * Never fails Device Owner promotion if the device is simply offline.
     */
    internal suspend fun verifyLiveAppConnectivity(
        appContext: Context,
        probe: suspend (Context) -> Unit = { defaultLiveConnectivityProbe() }
    ): Boolean {
        val startNs = System.nanoTime()
        return try {
            probe(appContext)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_POST_PROVISION_NET_CHECK",
                isSuccess = true,
                details = "latencyMs=$elapsedMs",
                executionTimeMs = elapsedMs
            )
            AppNetworkHealthMonitor.reportOutboundSuccess("adb_post_provision", appContext)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            val errno = SocketBlockClassifier.extractErrnoLabel(t)
            val dataSaverBlocked = DataSaverGuard.isAppBlockedByDataSaver(appContext)
            val permDenied = SocketBlockClassifier.isPermissionDenied(t)
            Timber.tag(TAG).w(
                t,
                "Post-provision live connectivity check failed (elapsedMs=%d, errno=%s, dataSaverBlocked=%s)",
                elapsedMs,
                errno ?: "NONE",
                dataSaverBlocked
            )
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_POST_PROVISION_NET_CHECK",
                isSuccess = false,
                details = "latencyMs=$elapsedMs, errno=${errno ?: "NONE"}, dataSaverBlocked=$dataSaverBlocked",
                error = "${t.javaClass.simpleName}: ${t.message ?: "unknown"}",
                executionTimeMs = elapsedMs
            )
            if (permDenied || dataSaverBlocked) {
                AppNetworkHealthMonitor.reportOutboundFailure(
                    appContext,
                    "adb_post_provision",
                    t,
                    elapsedMs,
                    host = LIVE_NET_CHECK_HOST
                )
            }
            false
        }
    }

    private data class FastPathResult(
        val promotionResult: PromotionResult?,
        val auditReport: AccountAuditReport
    )

    private suspend fun runPackageFreezeAndVerify(
        appContext: Context,
        adminComponent: String,
        userId: Int,
        packageFreezeRunner: suspend (Context, String, Int) -> PromotionResult,
        prefetchedPackageFreezeRunner: (suspend (Context, String, Int, AccountAuditReport?) -> PromotionResult)?,
        prefetchedAudit: AccountAuditReport?,
        postPromotionVerifier: suspend (Context, Int, Boolean) -> PromotionResult,
        didSetupBypass: Boolean = false
    ): PromotionResult {
        val result = if (prefetchedPackageFreezeRunner != null) {
            prefetchedPackageFreezeRunner(appContext, adminComponent, userId, prefetchedAudit)
        } else {
            packageFreezeRunner(appContext, adminComponent, userId)
        }
        return if (result is PromotionResult.Success) postPromotionVerifier(appContext, userId, didSetupBypass) else result
    }

    private suspend fun tryFastPathZeroAccountPromotion(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        adminComponent: String,
        userId: Int,
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        blockingUsersInspector: suspend (Context) -> List<BlockingSecondaryUser>,
        postPromotionVerifier: suspend (Context, Int, Boolean) -> PromotionResult,
        localMultiAuthenticatorProvider: (Context) -> LocalAuthDiscoveryResult
    ): FastPathResult {
        val localDiscovery = localMultiAuthenticatorProvider(appContext)
        val audit = AdbAccountInspector.inspectAccountsWithShell(
            context = appContext,
            userId = userId,
            shellExecutor = shellExecutor,
            localAuthenticatorMap = AdbAccountInspector.buildLocalAuthenticatorMap(appContext),
            recordAudit = true,
            localMultiAuthenticatorMap = localDiscovery.packagesByType,
            xmlAuthCount = localDiscovery.xmlAuthCount
        )
        if (audit.status != AccountAuditStatus.VERIFIED_ZERO) return FastPathResult(null, audit)
        val output = runDpmSetDeviceOwnerWithUserFallback(userId, adminComponent, shellExecutor)
        BlackBoxRecorder.recordPairing(appContext, "FAST_PATH_ZERO_ACCOUNT_DPM", isSuccess = isDpmOwnerSetSuccess(output), details = sanitizeUserFacingError(output))
        val outcomeResult = when (val outcome = classifySetupBypassOutput(appContext, output, isXiaomi, isRealmeOrOppo)) {
            is SetupBypassOutcome.Success -> postPromotionVerifier(appContext, userId, false)
            is SetupBypassOutcome.OemPermissionRequired -> PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
            is SetupBypassOutcome.SecondaryUsersError -> recheckSecondaryUsersOrFail(appContext, blockingUsersInspector, outcome.rawOutput)
            is SetupBypassOutcome.AccountsBlockedFailure -> null
            is SetupBypassOutcome.FallbackToPackageFreeze -> null
            is SetupBypassOutcome.HardStopFailure -> PromotionResult.Failure(outcome.message)
        }
        return FastPathResult(outcomeResult, audit)
    }

    private suspend fun recheckSecondaryUsersOrFail(
        appContext: Context, blockingUsersInspector: suspend (Context) -> List<BlockingSecondaryUser>, rawOutput: String
    ): PromotionResult = blockingUsersInspector(appContext).let {
        if (it.isNotEmpty()) PromotionResult.SecondaryUsersBlocking(it) else PromotionResult.Failure(formatFriendlyError(appContext, rawOutput))
    }

    private fun recordSecureSettingsGrantFailure(appContext: Context, rawDetail: String, isRealmeOrOppo: Boolean, cause: Throwable? = null) {
        val oemHint = if (isRealmeOrOppo) "Disable permission monitoring required on OPPO/Realme" else null
        val details = listOfNotNull(oemHint, rawDetail.takeIf { it.isNotBlank() }).joinToString(" | ")
        if (cause != null) Timber.tag(TAG).w(cause, "Failed granting WRITE_SECURE_SETTINGS via ADB: $details")
        else Timber.tag(TAG).w("WRITE_SECURE_SETTINGS grant via ADB did not take effect: $details")
        BlackBoxRecorder.recordPairing(appContext, "ADB_WRITE_SECURE_SETTINGS_GRANT", isSuccess = false, error = details)
    }

    private suspend fun grantPrivilegedAppOpsAndPermissions(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        canWriteSecureSettingsChecker: (Context) -> Boolean,
        hasUsageStatsChecker: (Context) -> Boolean,
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        sdkVersion: Int
    ): PromotionResult? {
        if (isXiaomi) {
            runShellStep("Read Xiaomi persist.security.adbinput") {
                val prop = shellExecutor("getprop persist.security.adbinput").stdoutText.trim()
                BlackBoxRecorder.recordPairing(appContext, "XIAOMI_ADB_INPUT_PROP", isSuccess = true, details = "persist.security.adbinput=${prop.ifBlank { "<blank>" }}")
            }
        }
        var denialText = ""
        try {
            val combined = shellExecutor("pm grant ${appContext.packageName} android.permission.WRITE_SECURE_SETTINGS").combinedOutput()
            val sanitizedOutput = sanitizeUserFacingError(combined, maxLength = 300)
            if (canWriteSecureSettingsChecker(appContext)) {
                BlackBoxRecorder.recordPairing(appContext, "ADB_WRITE_SECURE_SETTINGS_GRANT", isSuccess = true, details = sanitizedOutput.ifBlank { "granted=true" })
            } else {
                denialText = combined
                recordSecureSettingsGrantFailure(appContext, sanitizedOutput.ifBlank { "canWriteSecureSettings=false" }, isRealmeOrOppo)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            denialText = sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message ?: "Unknown error"}", maxLength = 300)
            recordSecureSettingsGrantFailure(appContext, denialText, isRealmeOrOppo, e)
        }
        if (denialText.isNotEmpty() && (isRealmeOrOppo || isXiaomi) && isPermissionDenialOutput(denialText.lowercase())) {
            val outcome = buildOemPermissionOutcome(appContext, "", isRealmeOrOppo)
            return PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
        }
        runShellStep("Grant ACCESS_RESTRICTED_SETTINGS") {
            val res = shellExecutor("appops set ${appContext.packageName} ACCESS_RESTRICTED_SETTINGS allow")
            if (!res.isSuccess) Timber.tag(TAG).w("Grant ACCESS_RESTRICTED_SETTINGS failed (exit=${res.exitCode}): ${sanitizeUserFacingError(res.combinedOutput(), 200)}")
        }
        val usageStatsRes = shellExecutor("appops set ${appContext.packageName} GET_USAGE_STATS allow")
        val usageStatsOutput = usageStatsRes.combinedOutput()
        if (!usageStatsRes.isSuccess) {
            Timber.tag(TAG).w("Grant GET_USAGE_STATS failed (exit=${usageStatsRes.exitCode}): ${sanitizeUserFacingError(usageStatsOutput, 200)}")
        }
        if (!hasUsageStatsChecker(appContext)) {
            Timber.tag(TAG).e("Grant GET_USAGE_STATS failed: capability is not granted")
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_GET_USAGE_STATS_GRANT",
                isSuccess = false,
                details = sanitizeUserFacingError(usageStatsOutput, 200).ifBlank { "hasUsageStats=false" }
            )
            if (isXiaomi || isRealmeOrOppo) {
                val outcome = buildOemPermissionOutcome(appContext, usageStatsOutput, isRealmeOrOppo)
                return PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
            }
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_usage_stats_required)
                    ?: "Failed to grant Usage Stats permission. Please enable Usage Access for Hisn in Settings and retry."
            )
        }
        BlackBoxRecorder.recordPairing(appContext, "ADB_GET_USAGE_STATS_GRANT", isSuccess = true)
        runShellStep("Whitelist package in deviceidle and verify") {
            val addRes = shellExecutor("dumpsys deviceidle whitelist +${appContext.packageName}")
            val listRes = shellExecutor("dumpsys deviceidle whitelist")
            val verified = listRes.combinedOutput().contains(appContext.packageName)
            if (!addRes.isSuccess || !verified) {
                Timber.tag(TAG).w(
                    "Deviceidle whitelist unverified (addExit=${addRes.exitCode}, verified=$verified): ${sanitizeUserFacingError(addRes.combinedOutput(), 200)}"
                )
            }
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_DEVICEIDLE_WHITELIST",
                isSuccess = verified,
                details = "pkg=${appContext.packageName}, addExit=${addRes.exitCode}, verified=$verified",
                error = if (verified) null else sanitizeUserFacingError(addRes.combinedOutput(), 200).ifBlank { "not_found_in_whitelist" }
            )
        }
        runShellStep("Whitelist app UID in netpolicy restrict-background-whitelist and verify") {
            val appUid = runCatching { appContext.applicationInfo.uid }.getOrDefault(-1)
            if (appUid > 0) {
                val addRes = shellExecutor("cmd netpolicy add restrict-background-whitelist $appUid")
                val listRes = shellExecutor("cmd netpolicy list restrict-background-whitelist")
                val tokens = listRes.combinedOutput()
                    .split(Regex("\\s+|,|\\(|\\)"))
                    .filter { it.isNotBlank() }
                val verified = tokens.contains(appUid.toString())
                if (!addRes.isSuccess || !verified) {
                    Timber.tag(TAG).w(
                        "Netpolicy Data Saver whitelist unverified (uid=$appUid, addExit=${addRes.exitCode}, verified=$verified): ${sanitizeUserFacingError(addRes.combinedOutput(), 200)}"
                    )
                }
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_NETPOLICY_DATA_SAVER_WHITELIST",
                    isSuccess = verified,
                    details = "uid=$appUid, addExit=${addRes.exitCode}, verified=$verified",
                    error = if (verified) null else sanitizeUserFacingError(addRes.combinedOutput(), 200).ifBlank { "uid_not_in_netpolicy_list" }
                )
            } else {
                Timber.tag(TAG).w("Skipping netpolicy whitelist: invalid applicationInfo.uid=$appUid")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_NETPOLICY_DATA_SAVER_WHITELIST",
                    isSuccess = false,
                    details = "uid=$appUid",
                    error = "invalid_app_uid"
                )
            }
        }
        if (sdkVersion >= Build.VERSION_CODES.P) {
            runShellStep("Allow RUN_ANY_IN_BACKGROUND appop") {
                val res = shellExecutor("appops set ${appContext.packageName} RUN_ANY_IN_BACKGROUND allow")
                if (!res.isSuccess) Timber.tag(TAG).w("Allow RUN_ANY_IN_BACKGROUND failed (exit=${res.exitCode}): ${sanitizeUserFacingError(res.combinedOutput(), 200)}")
            }
        }
        return null
    }

    private suspend inline fun runShellStep(label: String, action: () -> Unit) {
        try { action() } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed step: $label")
        }
    }

    private fun recordDnsProvisionError(appContext: Context, host: String, stepLabel: String, err: String) {
        Timber.tag(TAG).w("ADB Private DNS provisioning $stepLabel ($host): $err")
        BlackBoxRecorder.recordPairing(appContext, "ADB_PRIVATE_DNS_PROVISION", isSuccess = false, details = "host=$host", error = err)
    }

    internal suspend fun provisionPrivateDnsViaAdb(appContext: Context, client: AdbClient) =
        provisionPrivateDnsViaAdbWithShell(appContext, shellExecutor = { cmd -> client.shell(cmd) })

    private suspend fun putAndVerifyDnsSetting(
        appContext: Context, shellExecutor: suspend (String) -> ShellResult,
        key: String, expected: String, stepLabel: String, host: String
    ): Boolean {
        val putOut = shellExecutor("settings put global $key $expected").combinedOutput()
        if (hasShellError(putOut)) return recordDnsProvisionError(appContext, host, stepLabel, sanitizeUserFacingError(putOut, 300)).let { false }
        val actual = shellExecutor("settings get global $key").stdoutText.trim()
        if (!actual.equals(expected, ignoreCase = true)) {
            recordDnsProvisionError(appContext, host, "$stepLabel verification", "expected=$expected, actual=${sanitizeUserFacingError(actual, 300)}")
            return false
        }
        return true
    }

    internal suspend fun provisionPrivateDnsViaAdbWithShell(
        appContext: Context, shellExecutor: suspend (String) -> ShellResult, sdkInt: Int = Build.VERSION.SDK_INT
    ) {
        if (sdkInt < Build.VERSION_CODES.Q) return
        var targetHost = DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST
        try {
            val rawHost = try { DnsShield.getEffectiveDnsHost(appContext).trim() } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed reading effective DNS host; falling back to default"); ""
            }
            targetHost = DeviceOwnerPromoter.sanitizeDnsHostForAdb(rawHost)
            if (!putAndVerifyDnsSetting(appContext, shellExecutor, "private_dns_specifier", targetHost, "specifier", targetHost)) return
            if (!putAndVerifyDnsSetting(appContext, shellExecutor, "private_dns_mode", "hostname", "mode", targetHost)) return
            BlackBoxRecorder.recordPairing(appContext, "ADB_PRIVATE_DNS_PROVISION", isSuccess = true, details = "host=$targetHost, mode=hostname")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val err = sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message ?: "Unknown error"}", 300)
            Timber.tag(TAG).w(e, "Failed provisioning Private DNS via ADB for host=$targetHost")
            BlackBoxRecorder.recordPairing(appContext, "ADB_PRIVATE_DNS_PROVISION", isSuccess = false, details = "host=$targetHost", error = err)
        }
    }

    private fun hasShellError(output: String): Boolean =
        output.contains("Exception", ignoreCase = true) || output.contains("Error", ignoreCase = true) || output.contains("Permission Denial", ignoreCase = true)

    internal suspend fun runDpmSetDeviceOwnerWithUserFallback(
        userId: Int, adminComponent: String, shellExecutor: suspend (String) -> ShellResult
    ): String {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }
        var output = ""
        for (attempt in 0..2) {
            if (attempt > 0) delay(1500L)
            output = shellExecutor("dpm set-device-owner --user $userId $adminComponent").combinedOutput()
            if (isDpmUserOptionUnsupported(output)) output = shellExecutor("dpm set-device-owner $adminComponent").combinedOutput()
            if (!AdbShellValidation.isAdminBeingRemovedOutput(output)) break
        }
        return output
    }

    private suspend fun executeSetupBypassPromotion(
        context: Context?, shellExecutor: suspend (String) -> ShellResult,
        adminComponent: String, userId: Int, isXiaomi: Boolean, isRealmeOrOppo: Boolean
    ): SetupBypassOutcome {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }

        val dexPath = "/data/local/tmp/antiporn_helper.dex"
        runShellStep("Clean stale helper dex") { shellExecutor("rm -f $dexPath") }
        val dexRes = try {
            shellExecutor("echo '$HELPER_DEX_BASE64' | base64 -d > $dexPath && chmod 444 $dexPath")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val err = sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message ?: "DEX staging failed"}", 300)
            Timber.tag(TAG).w(e, "Staging helper DEX threw; falling back to package freeze")
            context?.let { BlackBoxRecorder.recordPairing(it, "SETUP_STATE_DEX_STAGE_FAILED", isSuccess = false, error = err) }
            return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = err)
        }
        if (!dexRes.isSuccess) {
            val err = sanitizeUserFacingError(dexRes.combinedOutput().ifBlank { "Failed staging helper DEX" }, 300)
            Timber.tag(TAG).w("Staging helper DEX failed (exit=${dexRes.exitCode}); falling back to package freeze: $err")
            context?.let { BlackBoxRecorder.recordPairing(it, "SETUP_STATE_DEX_STAGE_FAILED", isSuccess = false, error = err) }
            return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = err)
        }
        var isBypassed = false
        try {
            val setupOutput = shellExecutor("settings --user $userId put secure user_setup_complete 0").combinedOutput()
            if (isPermissionDenialOutput(setupOutput.lowercase())) return buildOemOrHardStop(context, setupOutput, isXiaomi, isRealmeOrOppo)
            isBypassed = true
            val helperRes = try {
                shellExecutor("CLASSPATH=$dexPath app_process /system/bin SetupStateHelper $userId")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val err = sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message ?: "SetupStateHelper failed"}", 300)
                Timber.tag(TAG).w(e, "SetupStateHelper invocation threw; falling back to package freeze")
                context?.let { BlackBoxRecorder.recordPairing(it, "SETUP_STATE_HELPER_RESULT", isSuccess = false, error = err) }
                return SetupBypassOutcome.AccountsBlockedFailure(err)
            }
            val helperOut = helperRes.combinedOutput()
            context?.let {
                BlackBoxRecorder.recordPairing(it, "SETUP_STATE_HELPER_RESULT", isSuccess = helperRes.isSuccess, details = "exit=${helperRes.exitCode}, output=${sanitizeUserFacingError(helperOut, 300)}")
            }
            if (!helperOut.contains("SETUP_STATE_SUCCESS")) {
                // WRITE_SECURE_SETTINGS was already verified prior to SetupStateHelper; fall back to package freeze across all OEMs
                // if Hidden API, SELinux, or Android 14–16 forceUpdateUserSetupComplete blocks the helper.
                return SetupBypassOutcome.AccountsBlockedFailure(helperOut)
            }
            val output = runDpmSetDeviceOwnerWithUserFallback(userId, adminComponent, shellExecutor)
            Timber.tag(TAG).i("DPM bypass execution output: ${sanitizeUserFacingError(output)}")
            val classified = classifySetupBypassOutput(context, output, isXiaomi, isRealmeOrOppo)
            if (classified is SetupBypassOutcome.HardStopFailure && isSetupStateRejectionOutput(output)) {
                return SetupBypassOutcome.AccountsBlockedFailure(output)
            }
            return classified
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(5_000L) {
                    if (isBypassed) {
                        runShellStep("ContentResolver user_setup_complete") {
                            context?.let { (it.applicationContext ?: it).contentResolver?.let { r -> Settings.Secure.putInt(r, "user_setup_complete", 1) } }
                        }
                        withTimeoutOrNull(2_000L) {
                            runShellStep("Restore user_setup_complete via ADB") { shellExecutor("settings --user $userId put secure user_setup_complete 1") }
                        }
                        withTimeoutOrNull(2_000L) {
                            runShellStep("Refresh SetupStateHelper in finally") { shellExecutor("CLASSPATH=$dexPath app_process /system/bin SetupStateHelper $userId") }
                        }
                    }
                    runShellStep("Remove helper dex in finally") { shellExecutor("rm -f $dexPath") }
                }
            }
        }
    }

    private fun isSetupStateRejectionOutput(output: String): Boolean {
        val lower = output.lowercase()
        return lower.contains("already set-up") ||
            lower.contains("user setup is complete") ||
            lower.contains("user_setup_complete")
    }

    internal fun formatFriendlyError(context: Context?, output: String): String {
        val sanitized = sanitizeUserFacingError(output)
        if (context == null) return sanitized
        val lower = output.lowercase()
        return when {
            lower.contains("already several users") || lower.contains("user 150") || lower.contains("user 95") ->
                context.safeGetString(R.string.provisioning_error_samsung_secure_folder) ?: sanitized
            lower.contains("precondition 99") ->
                context.safeGetString(R.string.provisioning_error_realme_precondition) ?: sanitized
            isAccountsBlockedOutput(lower) ->
                context.safeGetString(R.string.provisioning_error_accounts_blocked_generic) ?: "Active accounts on the device are preventing Device Owner activation."
            AdbShellValidation.isAdminBeingRemovedOutput(output) ->
                context.safeGetString(R.string.provisioning_error_admin_removing) ?: "System is finishing a previous reset. Please retry in a few seconds."
            !lower.contains("already provisioned") && lower.contains("already") && lower.contains("owner") ->
                context.safeGetString(R.string.provisioning_error_already_device_owner) ?: sanitized
            isPermissionDenialOutput(lower) -> when {
                OemProvisioningHelper.isRealmeOrOppo() -> context.safeGetString(R.string.provisioning_error_realme_permission_monitoring) ?: sanitized
                OemProvisioningHelper.isXiaomi() -> context.safeGetString(R.string.provisioning_error_xiaomi_security_settings) ?: sanitized
                else -> sanitized
            }
            else -> sanitized
        }
    }
}
