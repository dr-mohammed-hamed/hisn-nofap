package com.drmohammed.antiporn.provisioning.engine

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.PACKAGE_NAME_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.sanitizeUserFacingError
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Non-destructive Wireless ADB executor that grants only privileged self-activation
 * permissions (`WRITE_SECURE_SETTINGS` and supporting AppOps) without touching accounts,
 * secondary users, package freezing, or `dpm set-device-owner`.
 */
internal object AdbSilentUpgradeExecutor {

    private const val TAG = "AntiPorn_SilentUpgrade"

    suspend fun executeSilentPermissionUpgrade(
        context: Context,
        client: AdbClient,
        @Suppress("UNUSED_PARAMETER") reconnectProvider: (suspend () -> AdbClient?)? = null
    ): PromotionResult = executeSilentPermissionUpgradeWithShell(
        context = context,
        shellExecutor = { cmd -> client.shell(cmd) }
    )

    internal enum class AppOpStepStatus {
        GRANTED,
        FAILED,
        NOT_APPLICABLE
    }

    internal data class SilentUpgradeAppOpsResult(
        val restrictedSettings: AppOpStepStatus,
        val usageStats: AppOpStepStatus,
        val usageStatsVerified: Boolean
    )

    @VisibleForTesting
    internal suspend fun executeSilentPermissionUpgradeWithShell(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult,
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        usageStatsGrantedChecker: (Context) -> Boolean = { checkUsageStatsAppOp(it) },
        isXiaomi: Boolean = OemProvisioningHelper.isXiaomi(),
        isRealmeOrOppo: Boolean = OemProvisioningHelper.isRealmeOrOppo(),
        sdkInt: Int = Build.VERSION.SDK_INT,
        isTeardownInProgress: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        ledgerReader: (Context) -> LedgerReadResult = { ProvisioningFreezeRecoveryStore.readPendingLedgerResult(it) }
    ): PromotionResult {
        val appContext = context.applicationContext ?: context
        val pkg = appContext.packageName
        if (!PACKAGE_NAME_REGEX.matches(pkg)) {
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown) ?: "Invalid package name."
            )
        }

        val precondition = verifyPreconditions(
            appContext = appContext,
            sdkInt = sdkInt,
            isTeardownInProgress = isTeardownInProgress,
            isDeviceOwnerChecker = isDeviceOwnerChecker,
            ledgerReader = ledgerReader,
            canWriteSecureSettingsChecker = canWriteSecureSettingsChecker
        )
        if (precondition != null) return precondition

        var grantOutput = ""
        var grantedAfterException = false
        try {
            val res = shellExecutor("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
            grantOutput = res.combinedOutput()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // W05: adbd may have applied the grant before closing the socket; re-check before failing.
            val appliedDespiteException = runCatching { canWriteSecureSettingsChecker(appContext) }.getOrDefault(false)
            if (appliedDespiteException) {
                grantedAfterException = true
                Timber.tag(TAG).i(e, "WRITE_SECURE_SETTINGS confirmed granted after shell exception")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "SILENT_UPGRADE_WSS_GRANT_AFTER_EXC",
                    isSuccess = true,
                    details = sanitizeUserFacingError(e.javaClass.simpleName, maxLength = 120)
                )
            } else {
                val err = sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message ?: "Unknown error"}", maxLength = 300)
                Timber.tag(TAG).w(e, "Exception while granting WRITE_SECURE_SETTINGS in silent upgrade")
                recordGrantFailure(appContext, err, isRealmeOrOppo)
                if ((isRealmeOrOppo || isXiaomi) && AdbPromotionExecutor.isPermissionDenialOutput(err.lowercase())) {
                    val outcome = AdbPromotionExecutor.buildOemPermissionOutcome(appContext, err, isRealmeOrOppo)
                    return PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
                }
                return PromotionResult.Failure(
                    appContext.safeGetString(R.string.silent_upgrade_error_grant_failed)
                        ?: err.ifBlank { "Could not grant permission." },
                    cause = e
                )
            }
        }

        val sanitizedGrant = sanitizeUserFacingError(grantOutput, maxLength = 300)
        if (!grantedAfterException && !canWriteSecureSettingsChecker(appContext)) {
            recordGrantFailure(appContext, sanitizedGrant.ifBlank { "canWriteSecureSettings=false" }, isRealmeOrOppo)
            if ((isRealmeOrOppo || isXiaomi) && AdbPromotionExecutor.isPermissionDenialOutput(grantOutput.lowercase())) {
                val outcome = AdbPromotionExecutor.buildOemPermissionOutcome(appContext, grantOutput, isRealmeOrOppo)
                return PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
            }
            val friendly = if (sanitizedGrant.isNotBlank()) {
                AdbPromotionExecutor.formatFriendlyError(appContext, grantOutput)
            } else {
                appContext.safeGetString(R.string.silent_upgrade_error_grant_failed) ?: "Could not grant permission."
            }
            return PromotionResult.Failure(friendly)
        }

        if (!grantedAfterException) {
            BlackBoxRecorder.recordPairing(
                appContext,
                "SILENT_UPGRADE_WSS_GRANT",
                isSuccess = true,
                details = sanitizedGrant.ifBlank { "granted=true" }
            )
        }

        val restrictedStatus = if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            val ok = runAppOpsStep(
                shellExecutor = shellExecutor,
                cmd = "appops set $pkg ACCESS_RESTRICTED_SETTINGS allow",
                label = "ACCESS_RESTRICTED_SETTINGS"
            )
            if (ok) AppOpStepStatus.GRANTED else AppOpStepStatus.FAILED
        } else {
            AppOpStepStatus.NOT_APPLICABLE
        }

        val usageStatsShellOk = runAppOpsStep(
            shellExecutor = shellExecutor,
            cmd = "appops set $pkg GET_USAGE_STATS allow",
            label = "GET_USAGE_STATS"
        )
        val usageStatsVerified = runCatching { usageStatsGrantedChecker(appContext) }.getOrDefault(false)
        val usageStatsStatus = if (usageStatsShellOk || usageStatsVerified) {
            AppOpStepStatus.GRANTED
        } else {
            AppOpStepStatus.FAILED
        }
        val appOpsResult = SilentUpgradeAppOpsResult(
            restrictedSettings = restrictedStatus,
            usageStats = usageStatsStatus,
            usageStatsVerified = usageStatsVerified
        )

        BlackBoxRecorder.recordA11y(
            appContext,
            action = "SILENT_UPGRADE_PERMISSIONS_GRANTED",
            isSuccess = true,
            details = "restricted=${appOpsResult.restrictedSettings.name}, usageStats=${appOpsResult.usageStats.name}, usageStatsVerified=${appOpsResult.usageStatsVerified}, afterExc=$grantedAfterException"
        )
        return PromotionResult.Success
    }

    private fun checkUsageStatsAppOp(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed verifying GET_USAGE_STATS via AppOpsManager")
        false
    }

    /**
     * Re-verifies all silent-upgrade safety preconditions inside `promotionMutex` before
     * running `pm grant`. Returns a terminal [PromotionResult] to return immediately, or
     * `null` if the grant should proceed.
     */
    internal fun verifyPreconditions(
        appContext: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
        isTeardownInProgress: () -> Boolean = { ProtectionTransitionGuard.isTeardownInProgress },
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        ledgerReader: (Context) -> LedgerReadResult = { ProvisioningFreezeRecoveryStore.readPendingLedgerResult(it) },
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) }
    ): PromotionResult? {
        if (sdkInt < Build.VERSION_CODES.R) {
            Timber.tag(TAG).w("Silent upgrade aborted: SDK $sdkInt < API 30")
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown) ?: "Silent upgrade requires Android 11+."
            )
        }
        val targetUserErr = ProvisioningTargetGuard.checkLocalTargetUser(appContext, sdkInt = sdkInt)
        if (targetUserErr != null) {
            return PromotionResult.Failure(targetUserErr)
        }
        val teardownActive = try {
            isTeardownInProgress()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Silent upgrade aborted: teardown state check failed")
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown) ?: "Could not verify protection state."
            )
        }
        if (teardownActive) {
            Timber.tag(TAG).w("Silent upgrade aborted: Device Owner teardown in progress")
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown) ?: "Teardown in progress."
            )
        }
        val isDo = try {
            isDeviceOwnerChecker(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Silent upgrade aborted: Device Owner check failed")
            false
        }
        if (!isDo) {
            Timber.tag(TAG).w("Silent upgrade aborted: app is not Device Owner")
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.toast_not_device_owner) ?: "App is not Device Owner."
            )
        }
        val ledgerState = try {
            ledgerReader(appContext)
        } catch (t: Throwable) {
            LedgerReadResult.Corrupt(t)
        }
        if (ledgerState !is LedgerReadResult.Empty) {
            Timber.tag(TAG).w("Silent upgrade aborted: freeze recovery ledger is not empty (%s)", ledgerState.javaClass.simpleName)
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_heal_failed)
                    ?: "Pending or corrupt freeze recovery ledger blocks silent upgrade."
            )
        }
        val alreadyGranted = try {
            canWriteSecureSettingsChecker(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Silent upgrade aborted: failed checking WRITE_SECURE_SETTINGS state")
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.silent_upgrade_error_grant_failed)
                    ?: "Could not verify permission state."
            )
        }
        if (alreadyGranted) {
            Timber.tag(TAG).i("Silent upgrade skipped: WRITE_SECURE_SETTINGS already granted")
            BlackBoxRecorder.recordA11y(
                appContext,
                action = "SILENT_UPGRADE_WSS_ALREADY_GRANTED",
                isSuccess = true,
                details = "skipped=true"
            )
            return PromotionResult.Success
        }
        return null
    }

    private suspend fun runAppOpsStep(
        shellExecutor: suspend (String) -> ShellResult,
        cmd: String,
        label: String
    ): Boolean {
        return try {
            val res = shellExecutor(cmd)
            if (!res.isSuccess) {
                Timber.tag(TAG).w(
                    "appops $label returned exit=${res.exitCode}: ${sanitizeUserFacingError(res.combinedOutput(), 200)}"
                )
            }
            res.isSuccess
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "appops $label failed")
            false
        }
    }

    private fun recordGrantFailure(appContext: Context, detail: String, isRealmeOrOppo: Boolean) {
        val oemHint = if (isRealmeOrOppo) "Disable permission monitoring required on OPPO/Realme" else null
        val combined = listOfNotNull(oemHint, detail.takeIf { it.isNotBlank() }).joinToString(" | ")
        Timber.tag(TAG).w("Silent upgrade WRITE_SECURE_SETTINGS grant failed: $combined")
        BlackBoxRecorder.recordPairing(appContext, "SILENT_UPGRADE_WSS_GRANT", isSuccess = false, error = combined)
        BlackBoxRecorder.recordA11y(appContext, action = "SILENT_UPGRADE_WSS_GRANT", isSuccess = false, details = combined)
    }
}

/**
 * Structured outcome returned by [SilentUpgradePostProcessor.applyPostUpgradeActions].
 */
data class SilentUpgradePostResult(
    val activationOutcome: AccessibilityActivationOutcome,
    val wirelessAdbDisabled: Boolean,
    val freezeLedgerPending: Boolean,
    val shouldPromptDisableDevOptions: Boolean,
    val devOptionsDisableOutcome: DeveloperOptionsDisabler.DisableOutcome? = null
)

@VisibleForTesting
internal data class SilentUpgradePostProcessorDeps(
    val ledgerReader: ((Context) -> LedgerReadResult)? = null,
    val disableWirelessAdb: ((Context) -> Boolean)? = null,
    val isDebuggingOrDevOptionsEnabled: ((Context) -> Boolean)? = null,
    val ensureActivatedOrRequireManual: ((Context, Boolean) -> AccessibilityActivationOutcome)? = null,
    val reconcileForceUncloak: ((Context) -> Unit)? = null,
    val notifyCapabilitiesChanged: ((Context) -> Unit)? = null,
    val cancelStaleNotifications: ((Context) -> Unit)? = null,
    val recordSuccess: ((Context, Boolean, SilentUpgradePostResult) -> Unit)? = null
)

/**
 * Post-upgrade cleanup and activation coordinator executed AFTER the ADB client has closed.
 *
 * W07 product rule:
 * - Always checks [ProvisioningFreezeRecoveryStore.readPendingLedgerResult] FIRST. When the ledger
 *   is pending or corrupt, keeps debugging open for recovery and sets `freezeLedgerPending = true`.
 * - When the ledger is empty, disables only `adb_wifi_enabled` (security hygiene) and NEVER
 *   silently disables Developer Options or USB debugging — instead exposes
 *   [SilentUpgradePostResult.shouldPromptDisableDevOptions] so the user chooses explicitly.
 */
object SilentUpgradePostProcessor {

    private const val TAG = "AntiPorn_SilentPost"

    @VisibleForTesting
    @Volatile
    internal var deps = SilentUpgradePostProcessorDeps()

    fun applyPostUpgradeActions(context: Context, allowDirectEnable: Boolean): SilentUpgradePostResult {
        val appCtx = context.applicationContext ?: context
        val currentDeps = deps

        // 1. Check freeze recovery ledger FIRST before closing debugging channels (W07).
        val ledgerResult = try {
            currentDeps.ledgerReader?.invoke(appCtx)
                ?: ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appCtx)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed reading freeze recovery ledger during silent upgrade post-processing")
            LedgerReadResult.Corrupt(t)
        }
        val freezeLedgerPending = ledgerResult !is LedgerReadResult.Empty

        var wirelessAdbDisabled = false
        var shouldPromptDisableDevOptions = false
        if (freezeLedgerPending) {
            Timber.tag(TAG).w(
                "Freeze recovery ledger is not empty (%s); keeping wireless ADB and Developer Options open for recovery",
                ledgerResult.javaClass.simpleName
            )
        } else {
            // 2. Turn off Wireless Debugging only (close open network ADB port).
            val disableWifiOverride = currentDeps.disableWirelessAdb
            wirelessAdbDisabled = if (disableWifiOverride != null) {
                runCatching { disableWifiOverride(appCtx) }.getOrDefault(false)
            } else {
                try {
                    val resolver = appCtx.contentResolver
                    if (resolver != null) {
                        Settings.Global.putInt(resolver, "adb_wifi_enabled", 0)
                    } else {
                        false
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed turning off Wireless Debugging after silent upgrade")
                    false
                }
            }

            // 3. Do NOT silently disable Developer Options (user decision for banking apps).
            shouldPromptDisableDevOptions = try {
                currentDeps.isDebuggingOrDevOptionsEnabled?.invoke(appCtx)
                    ?: isDeveloperOptionsOrUsbDebuggingEnabled(appCtx)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed checking Developer Options / USB debugging state")
                false
            }
        }

        // 4. Activate Accessibility silently when required or directly allowed
        val outcome = try {
            currentDeps.ensureActivatedOrRequireManual?.invoke(appCtx, allowDirectEnable)
                ?: AccessibilityActivationGate.ensureActivatedOrRequireManual(
                    context = appCtx,
                    allowDirectEnableWhenPolicyNotRequired = allowDirectEnable,
                    source = "silent_upgrade_post"
                )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "AccessibilityActivationGate failed during silent upgrade post-processing")
            AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
        }

        if (!allowDirectEnable && outcome == AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION) {
            try {
                currentDeps.reconcileForceUncloak?.invoke(appCtx)
                    ?: AccessibilityPolicyCoordinator.reconcile(appCtx, forceUncloak = true)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "reconcile(forceUncloak = true) failed during silent upgrade post-processing")
            }
        }

        // 5. Notify capability listeners; only clear stale manual-activation notifications when NOT still manual (W06).
        try {
            currentDeps.notifyCapabilitiesChanged?.invoke(appCtx)
                ?: AccessibilityPolicyCoordinator.notifyCapabilitiesChanged(appCtx, recordTamper = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "notifyCapabilitiesChanged failed during silent upgrade post-processing")
        }

        if (outcome != AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION) {
            try {
                currentDeps.cancelStaleNotifications?.invoke(appCtx)
                    ?: AccessibilityPolicyCoordinator.cancelStaleManualActivationNotifications(appCtx)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "cancelStaleManualActivationNotifications failed during silent upgrade post-processing")
            }
        }

        val postResult = SilentUpgradePostResult(
            activationOutcome = outcome,
            wirelessAdbDisabled = wirelessAdbDisabled,
            freezeLedgerPending = freezeLedgerPending,
            shouldPromptDisableDevOptions = shouldPromptDisableDevOptions,
            devOptionsDisableOutcome = null
        )

        // 6. Record accurate telemetry reflecting whether Accessibility still requires manual activation.
        val recordOverride = currentDeps.recordSuccess
        if (recordOverride != null) {
            recordOverride(appCtx, allowDirectEnable, postResult)
        } else {
            BlackBoxRecorder.recordA11y(
                appCtx,
                action = "SILENT_UPGRADE_SUCCESS",
                isSuccess = outcome != AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION,
                details = "allowDirectEnable=$allowDirectEnable, outcome=${outcome.name}, wirelessAdbDisabled=$wirelessAdbDisabled, freezeLedgerPending=$freezeLedgerPending, shouldPromptDevOpts=$shouldPromptDisableDevOptions"
            )
        }
        return postResult
    }

    internal fun isDeveloperOptionsOrUsbDebuggingEnabled(context: Context): Boolean {
        val resolver = context.contentResolver ?: return false
        val devEnabled = runCatching {
            Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val usbEnabled = runCatching {
            Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        return devEnabled || usbEnabled
    }

    @VisibleForTesting
    fun resetForTesting() {
        deps = SilentUpgradePostProcessorDeps()
    }
}
