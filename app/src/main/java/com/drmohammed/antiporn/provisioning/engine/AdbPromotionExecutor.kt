package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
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
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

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
    internal const val DPM_CACHE_POISON_MARKER =
        "Non test-only owner can't be installed with existing accounts"
    private const val DEFAULT_CACHE_POISON_REBOOT_MESSAGE =
        "Android cached an inconsistent account state from a previous attempt. Please restart your phone and retry activation directly inside Hisn without removing any accounts."

    @VisibleForTesting
    internal fun filterSafePackagesForFreeze(packages: Collection<String>): List<String> =
        AdbPackageFreezeManager.filterSafePackagesForFreeze(packages)

    internal fun isDpmOwnerSetSuccess(output: String): Boolean =
        (output.contains("Success", ignoreCase = true) || output.contains("device owner set", ignoreCase = true)) &&
            !output.contains("error", ignoreCase = true) && !output.contains("exception", ignoreCase = true)

    internal fun isPermissionDenialOutput(lower: String): Boolean =
        lower.contains("securityexception") || lower.contains("permission denial") ||
            lower.contains("usb debugging (security settings)") || lower.contains("permission monitoring")

    internal fun isGenericCantSetDeviceOwnerError(output: String): Boolean {
        val lower = output.lowercase(Locale.ROOT).replace('\u2019', '\'')
        return (lower.contains("can't set package") || lower.contains("cannot set package")) &&
            lower.contains("as device owner")
    }

    internal suspend fun captureDeviceEpochSec(shellExecutor: suspend (String) -> ShellResult): Long? = try {
        val res = shellExecutor("date +%s")
        if (!res.isSuccess) null else res.stdoutText.trim().toLongOrNull()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).d(e, "Could not capture device epoch timestamp for logcat probe")
        null
    }

    private val LOGCAT_EPOCH_PREFIX_REGEX = Regex("""^\s*(\d+)(?:\.\d+)?\b""")

    @VisibleForTesting
    internal fun logcatOutputMatchesMarkerSince(
        logOutput: String,
        marker: String,
        sinceEpochSec: Long?
    ): Boolean {
        if (sinceEpochSec == null) {
            return logOutput.contains(marker, ignoreCase = true)
        }
        return logOutput.lineSequence().any { line ->
            if (!line.contains(marker, ignoreCase = true)) return@any false
            val lineEpoch = LOGCAT_EPOCH_PREFIX_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
            lineEpoch != null && lineEpoch >= sinceEpochSec
        }
    }

    internal suspend fun probeDpmAccountCachePoisoned(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        sinceEpochSec: Long? = null
    ): SetupBypassOutcome.HardStopFailure? {
        val command = if (sinceEpochSec != null) {
            "logcat -d -t 50 -v epoch -s DevicePolicyManager:*"
        } else {
            "logcat -d -t 50 -s DevicePolicyManager:*"
        }
        val logOutput = try {
            val res = shellExecutor(command)
            if (!res.isSuccess) return null
            res.combinedOutput()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed probing DevicePolicyManager logcat for cache poisoning")
            return null
        }
        if (!logcatOutputMatchesMarkerSince(logOutput, DPM_CACHE_POISON_MARKER, sinceEpochSec)) return null
        BlackBoxRecorder.recordPairing(
            appContext,
            "DPM_ACCOUNT_CACHE_POISONED",
            isSuccess = false,
            error = DPM_CACHE_POISON_MARKER
        )
        val msg = appContext.safeGetString(R.string.provisioning_error_dpm_cache_poisoned_reboot)
            ?: DEFAULT_CACHE_POISON_REBOOT_MESSAGE
        return SetupBypassOutcome.HardStopFailure(msg)
    }

    private suspend fun appendRemovingUserHintIfDetected(
        appContext: Context,
        baseMessage: String,
        shellExecutor: suspend (String) -> ShellResult
    ): String {
        val removingIds = AdbSecondaryUserInspector.detectRemovingOrPartialUserIds(shellExecutor)
        return formatRemovingUserHint(appContext, baseMessage, removingIds)
    }

    private fun formatRemovingUserHint(
        appContext: Context,
        baseMessage: String,
        removingIds: List<Int>
    ): String {
        if (removingIds.isEmpty()) return baseMessage
        val idsText = removingIds.joinToString(", ")
        Timber.tag(TAG).w("Detected hidden <removing>/<partial> secondary user ID(s) in dumpsys user: %s", idsText)
        BlackBoxRecorder.recordPairing(
            appContext,
            "ADB_REMOVING_USER_DETECTED",
            isSuccess = false,
            details = "userIds=$idsText"
        )
        val hint = appContext.safeGetString(R.string.provisioning_error_removing_user_reboot_hint, idsText)
            ?: "A removed secondary user ($idsText) is still cleaning up. Please restart your phone and try again."
        return if (baseMessage.contains(hint)) baseMessage else "$baseMessage\n$hint"
    }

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

    private fun isSecondaryUsersErrorText(lower: String): Boolean =
        lower.contains("already several users") ||
            lower.contains("multiple users") ||
            lower.contains("more than one user") ||
            lower.contains("user 150") ||
            lower.contains("user 95") ||
            lower.contains("user 999")

    private fun isProfileOwnerConflictOutput(lower: String): Boolean =
        lower.contains("profile owner") || lower.contains("already has a profile owner")

    internal fun classifySetupBypassOutput(context: Context?, output: String, isXiaomi: Boolean, isRealmeOrOppo: Boolean): SetupBypassOutcome {
        if (isDpmOwnerSetSuccess(output)) return SetupBypassOutcome.Success
        val lower = output.lowercase(Locale.ROOT)
        return when {
            isSecondaryUsersErrorText(lower) ->
                SetupBypassOutcome.SecondaryUsersError(output)
            isPermissionDenialOutput(lower) -> buildOemOrHardStop(context, output, isXiaomi, isRealmeOrOppo)
            isAccountsBlockedOutput(lower) -> SetupBypassOutcome.AccountsBlockedFailure(output)
            isProfileOwnerConflictOutput(lower) ->
                SetupBypassOutcome.HardStopFailure(
                    context.safeGetString(R.string.provisioning_error_profile_owner_conflict) ?: sanitizeUserFacingError(output)
                )
            !lower.contains("already provisioned") && lower.contains("already") && lower.contains("owner") ->
                SetupBypassOutcome.HardStopFailure(context.safeGetString(R.string.provisioning_error_already_device_owner) ?: sanitizeUserFacingError(output))
            lower.contains("precondition 99") ->
                SetupBypassOutcome.HardStopFailure(context.safeGetString(R.string.provisioning_error_realme_precondition) ?: sanitizeUserFacingError(output))
            else -> SetupBypassOutcome.HardStopFailure(formatFriendlyError(context, output))
        }
    }

    suspend fun executeZeroAccountPromotion(
        context: Context,
        client: OwnedAdbSession,
        adminComponent: String,
        userId: Int = 0,
        reconnectProvider: (suspend () -> OwnedAdbSession?)? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE },
        recoveryReconnectProvider: (suspend () -> OwnedAdbSession?)? = reconnectProvider
    ): PromotionResult = executeZeroAccountPromotionWithShell(
        context = context, adminComponent = adminComponent, userId = userId,
        shellExecutor = { cmd -> client.shell(cmd) }, reconnectProvider = reconnectProvider,
        postPromotionVerifier = { appCtx, uid, didBypass -> AdbPostPromotionVerifier.verifyAndFinalize(appCtx, client, uid, didBypass, reconnectProvider) },
        packageFreezeRunner = { appCtx, comp, uid ->
            AdbPackageFreezeManager.executePackageFreezePromotion(
                appCtx, client, comp, uid, recoveryReconnectProvider, remainingBudgetMsProvider = remainingBudgetMsProvider
            )
        },
        prefetchedPackageFreezeRunner = { appCtx, comp, uid, prefetchedAudit ->
            AdbPackageFreezeManager.executePackageFreezePromotion(
                appCtx, client, comp, uid, recoveryReconnectProvider,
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
        reconnectProvider: (suspend () -> OwnedAdbSession?)? = null,
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        hasUsageStatsChecker: (Context) -> Boolean = { com.drmohammed.antiporn.curfew.CurfewForegroundWatcher.hasUsageStatsPermission(it) },
        blockingUsersInspector: suspend (Context) -> List<BlockingSecondaryUser> = { AdbSecondaryUserInspector.inspectBlockingUsersWithShell(it, shellExecutor) },
        sdkVersionProvider: suspend () -> Int = { shellExecutor("getprop ro.build.version.sdk").stdoutText.trim().toIntOrNull() ?: Build.VERSION.SDK_INT },
        isXiaomi: Boolean = OemProvisioningHelper.isXiaomi(),
        isRealmeOrOppo: Boolean = OemProvisioningHelper.isRealmeOrOppo(),
        isSamsung: Boolean = OemProvisioningHelper.isSamsung(),
        postPromotionVerifier: suspend (Context, Int, Boolean) -> PromotionResult,
        packageFreezeRunner: suspend (Context, String, Int) -> PromotionResult,
        prefetchedPackageFreezeRunner: (suspend (Context, String, Int, AccountAuditReport?) -> PromotionResult)? = null,
        localMultiAuthenticatorProvider: (Context) -> LocalAuthDiscoveryResult = { AdbAccountInspector.buildLocalMultiAuthenticatorDiscovery(it) },
        liveConnectivityProbe: suspend (Context) -> Unit = { defaultLiveConnectivityProbeProvider(it) },
        existingOwnerInspector: suspend (Context, Int, suspend (String) -> ShellResult) -> ExistingOwnerCheckResult = { ctx, sdk, exec ->
            AdbExistingOwnerInspector.inspectOtherDeviceOwner(ctx, sdk, exec)
        },
        setupBypassRunner: suspend (Context, suspend (String) -> ShellResult, String, Int, Boolean, Boolean, (Context) -> Boolean) -> SetupBypassOutcome = { ctx, exec, comp, uid, xiaomi, realmeOppo, canWrite ->
            AtomicSetupBypassRunner.execute(ctx, exec, comp, uid, xiaomi, realmeOppo, canWrite)
        },
        targetUserGuard: suspend (Context, suspend (String) -> ShellResult) -> String? = { ctx, exec ->
            ProvisioningTargetGuard.checkLocalTargetUser(ctx)
                ?: ProvisioningTargetGuard.checkShellCurrentUserIsZero(ctx, exec)
        }
    ): PromotionResult {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }

        val appContext = context.applicationContext ?: context
        suspend fun finalizeIfSuccess(result: PromotionResult): PromotionResult {
            if (result is PromotionResult.Success || result is PromotionResult.PartialSuccess) {
                verifyLiveAppConnectivity(appContext, liveConnectivityProbe)
            }
            return result
        }

        if (ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext) is LedgerReadResult.Loaded) {
            AdbPackageFreezeManager.healStrandedPackagesWithShell(appContext, shellExecutor)
        }
        if (ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext) !is LedgerReadResult.Empty) {
            return PromotionResult.Failure(appContext.safeGetString(R.string.provisioning_error_heal_failed) ?: "Could not re-enable stranded apps via Wireless ADB.")
        }
        if (isDeviceOwnerChecker(appContext)) return finalizeIfSuccess(postPromotionVerifier(appContext, userId, true))

        targetUserGuard(appContext, shellExecutor)?.let { err ->
            return PromotionResult.Failure(err)
        }

        val sdkVersion = sdkVersionProvider()
        when (val existingOwner = existingOwnerInspector(appContext, sdkVersion, shellExecutor)) {
            is ExistingOwnerCheckResult.OtherOwner -> {
                return PromotionResult.Failure(
                    appContext.safeGetString(
                        R.string.provisioning_error_existing_other_owner,
                        existingOwner.appLabel,
                        existingOwner.packageName
                    ) ?: "Another Device Owner app (${existingOwner.appLabel} / ${existingOwner.packageName}) is currently managing this device. Remove it before activating Hisn."
                )
            }
            is ExistingOwnerCheckResult.SelfOwner -> {
                return finalizeIfSuccess(postPromotionVerifier(appContext, userId, true))
            }
            is ExistingOwnerCheckResult.None -> Unit
        }
        grantPrivilegedAppOpsAndPermissions(
            appContext, shellExecutor, canWriteSecureSettingsChecker, hasUsageStatsChecker, isXiaomi, isRealmeOrOppo
        )?.let { return it }
        // Non-essential system mutations (Private DNS, deviceidle, netpolicy, RUN_ANY_IN_BACKGROUND,
        // Xiaomi 10020/10021) are deferred to AdbPostPromotionVerifier AFTER Device Owner is confirmed.
        val fastPath = tryFastPathZeroAccountPromotion(
            appContext, shellExecutor, adminComponent, userId, sdkVersion, isXiaomi, isRealmeOrOppo, isSamsung,
            blockingUsersInspector, postPromotionVerifier, localMultiAuthenticatorProvider
        )
        fastPath.promotionResult?.let { return finalizeIfSuccess(it) }

        Timber.tag(TAG).i("Executing zero-account promotion on Android SDK $sdkVersion for user $userId")
        if (sdkVersion >= 30) {
            return when (
                val outcome = setupBypassRunner(
                    appContext, shellExecutor, adminComponent, userId, isXiaomi, isRealmeOrOppo, canWriteSecureSettingsChecker
                )
            ) {
                is SetupBypassOutcome.Success -> finalizeIfSuccess(postPromotionVerifier(appContext, userId, true))
                is SetupBypassOutcome.OemPermissionRequired -> PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
                is SetupBypassOutcome.SecondaryUsersError -> {
                    val result = recheckSecondaryUsersOrFail(appContext, blockingUsersInspector, outcome.rawOutput)
                    if (result is PromotionResult.Failure) {
                        PromotionResult.Failure(appendRemovingUserHintIfDetected(appContext, result.message, shellExecutor), result.cause, result.reason)
                    } else {
                        val removingIds = AdbSecondaryUserInspector.detectRemovingOrPartialUserIds(shellExecutor)
                        if (removingIds.isNotEmpty()) {
                            BlackBoxRecorder.recordPairing(
                                appContext,
                                "ADB_REMOVING_USER_DETECTED",
                                isSuccess = false,
                                details = "userIds=${removingIds.joinToString(",")}"
                            )
                        }
                        result
                    }
                }
                is SetupBypassOutcome.HardStopFailure -> {
                    val finalMessage = appendRemovingUserHintIfDetected(appContext, outcome.message, shellExecutor)
                    PromotionResult.Failure(finalMessage)
                }
                is SetupBypassOutcome.AccountsBlockedFailure -> {
                    Timber.tag(TAG).w("Setup bypass blocked by accounts; invoking triple-failsafe package freeze")
                    delay(1500L)
                    finalizeIfSuccess(
                        runPackageFreezeAndVerify(
                            appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                            prefetchedAudit = null, postPromotionVerifier = postPromotionVerifier,
                            blockingUsersInspector = blockingUsersInspector, didSetupBypass = true
                        )
                    )
                }
                is SetupBypassOutcome.FallbackToPackageFreeze -> {
                    Timber.tag(TAG).w("Setup bypass unavailable (${outcome.reason}); falling back to package freeze")
                    if (outcome.didSetupBypass) delay(1500L)
                    finalizeIfSuccess(
                        runPackageFreezeAndVerify(
                            appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                            prefetchedAudit = null, postPromotionVerifier = postPromotionVerifier,
                            blockingUsersInspector = blockingUsersInspector, didSetupBypass = outcome.didSetupBypass
                        )
                    )
                }
            }
        }
        return finalizeIfSuccess(
            runPackageFreezeAndVerify(
                appContext, adminComponent, userId, packageFreezeRunner, prefetchedPackageFreezeRunner,
                prefetchedAudit = fastPath.auditReport, postPromotionVerifier = postPromotionVerifier,
                blockingUsersInspector = blockingUsersInspector, didSetupBypass = false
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
                "Post-provision live connectivity check failed (elapsedMs=$elapsedMs, errno=${errno ?: "NONE"}, dataSaverBlocked=$dataSaverBlocked)"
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
        blockingUsersInspector: suspend (Context) -> List<BlockingSecondaryUser>,
        didSetupBypass: Boolean = false
    ): PromotionResult {
        val result = if (prefetchedPackageFreezeRunner != null) {
            prefetchedPackageFreezeRunner(appContext, adminComponent, userId, prefetchedAudit)
        } else {
            packageFreezeRunner(appContext, adminComponent, userId)
        }
        return when {
            result is PromotionResult.Success -> postPromotionVerifier(appContext, userId, didSetupBypass)
            result is PromotionResult.Failure && isSecondaryUsersFailureMessage(appContext, result.message) ->
                recheckSecondaryUsersOrFail(appContext, blockingUsersInspector, result.message)
            else -> result
        }
    }

    private fun isSecondaryUsersFailureMessage(appContext: Context, message: String): Boolean {
        val samsungMsg = appContext.safeGetString(R.string.provisioning_error_samsung_secure_folder)
        if (!samsungMsg.isNullOrBlank() && message == samsungMsg) return true
        return isSecondaryUsersErrorText(message.lowercase(Locale.ROOT))
    }

    private suspend fun tryFastPathZeroAccountPromotion(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        adminComponent: String,
        userId: Int,
        sdkVersion: Int,
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        isSamsung: Boolean,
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
        val beforeDpmEpochSec = captureDeviceEpochSec(shellExecutor)
        val output = runDpmSetDeviceOwnerWithUserFallback(userId, adminComponent, shellExecutor)
        BlackBoxRecorder.recordPairing(appContext, "FAST_PATH_ZERO_ACCOUNT_DPM", isSuccess = isDpmOwnerSetSuccess(output), details = sanitizeUserFacingError(output))
        val outcomeResult = when (val outcome = classifySetupBypassOutput(appContext, output, isXiaomi, isRealmeOrOppo)) {
            is SetupBypassOutcome.Success -> postPromotionVerifier(appContext, userId, false)
            is SetupBypassOutcome.OemPermissionRequired -> PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
            is SetupBypassOutcome.SecondaryUsersError -> {
                if (sdkVersion >= 30 && !isSamsung) {
                    Timber.tag(TAG).i("Fast-path reported secondary users on non-Samsung API %d; deferring to atomic setup bypass", sdkVersion)
                    null
                } else {
                    val rechecked = recheckSecondaryUsersOrFail(appContext, blockingUsersInspector, outcome.rawOutput)
                    if (rechecked is PromotionResult.Failure) {
                        PromotionResult.Failure(appendRemovingUserHintIfDetected(appContext, rechecked.message, shellExecutor), rechecked.cause, rechecked.reason)
                    } else {
                        rechecked
                    }
                }
            }
            is SetupBypassOutcome.AccountsBlockedFailure -> null
            is SetupBypassOutcome.FallbackToPackageFreeze -> null
            is SetupBypassOutcome.HardStopFailure -> {
                if (sdkVersion >= 30 && isSetupStateRejectionOutput(output)) {
                    Timber.tag(TAG).i("Fast-path hit setup-state rejection on API %d; deferring to atomic setup bypass", sdkVersion)
                    null
                } else if (beforeDpmEpochSec != null && isGenericCantSetDeviceOwnerError(output)) {
                    val poisoned = probeDpmAccountCachePoisoned(appContext, shellExecutor, sinceEpochSec = beforeDpmEpochSec)
                    val baseMsg = poisoned?.message ?: outcome.message
                    PromotionResult.Failure(appendRemovingUserHintIfDetected(appContext, baseMsg, shellExecutor))
                } else {
                    PromotionResult.Failure(appendRemovingUserHintIfDetected(appContext, outcome.message, shellExecutor))
                }
            }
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
        isRealmeOrOppo: Boolean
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
        if (denialText.isNotEmpty() && (isRealmeOrOppo || isXiaomi) && isPermissionDenialOutput(denialText.lowercase(Locale.ROOT))) {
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
        return null
    }

    /**
     * Applies non-essential system-wide battery, background, and OEM AppOps hardening
     * strictly AFTER Device Owner promotion is confirmed and BEFORE Wireless ADB is disabled.
     * Ensures failed DO attempts never leave modified deviceidle/netpolicy/background/OEM state.
     */
    internal suspend fun applyPostDoSystemHardeningWithShell(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        isXiaomi: Boolean = OemProvisioningHelper.isXiaomi(),
        sdkVersion: Int = Build.VERSION.SDK_INT
    ) {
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
        if (isXiaomi) {
            for (opCode in listOf(10020, 10021)) {
                runShellStep("Allow Xiaomi appop $opCode") {
                    val res = shellExecutor("appops set ${appContext.packageName} $opCode allow")
                    val out = sanitizeUserFacingError(res.combinedOutput(), 200)
                    if (!res.isSuccess) {
                        Timber.tag(TAG).w("Xiaomi appop $opCode failed (exit=${res.exitCode}): $out")
                    }
                    BlackBoxRecorder.recordPairing(
                        appContext,
                        "XIAOMI_APPOP_$opCode",
                        isSuccess = res.isSuccess,
                        details = "exit=${res.exitCode}, out=${out.ifBlank { "<empty>" }}"
                    )
                }
            }
        }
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

    internal suspend fun provisionPrivateDnsViaAdb(appContext: Context, client: OwnedAdbSession) =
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

    internal fun isSetupStateRejectionOutput(output: String): Boolean {
        val lower = output.lowercase(Locale.ROOT)
        return lower.contains("already set-up") ||
            lower.contains("user setup is complete") ||
            lower.contains("user_setup_complete")
    }

    internal fun formatFriendlyError(context: Context?, output: String): String {
        val sanitized = sanitizeUserFacingError(output)
        if (context == null) return sanitized
        val lower = output.lowercase(Locale.ROOT)
        return when {
            isSecondaryUsersErrorText(lower) ->
                context.safeGetString(
                    if (OemProvisioningHelper.isSamsung()) R.string.provisioning_error_samsung_secure_folder
                    else R.string.provisioning_error_secondary_users_generic
                ) ?: sanitized
            lower.contains("precondition 99") ->
                context.safeGetString(R.string.provisioning_error_realme_precondition) ?: sanitized
            isAccountsBlockedOutput(lower) ->
                context.safeGetString(R.string.provisioning_error_accounts_blocked_generic) ?: "Active accounts on the device are preventing Device Owner activation."
            AdbShellValidation.isAdminBeingRemovedOutput(output) ->
                context.safeGetString(R.string.provisioning_error_admin_removing) ?: "System is finishing a previous reset. Please retry in a few seconds."
            isProfileOwnerConflictOutput(lower) ->
                context.safeGetString(R.string.provisioning_error_profile_owner_conflict) ?: sanitized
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
