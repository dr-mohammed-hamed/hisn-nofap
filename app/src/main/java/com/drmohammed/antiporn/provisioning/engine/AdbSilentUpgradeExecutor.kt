package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.banking.DeveloperOptionsDisabler
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.PACKAGE_NAME_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.sanitizeUserFacingError
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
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

    @VisibleForTesting
    internal suspend fun executeSilentPermissionUpgradeWithShell(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult,
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        isXiaomi: Boolean = OemProvisioningHelper.isXiaomi(),
        isRealmeOrOppo: Boolean = OemProvisioningHelper.isRealmeOrOppo()
    ): PromotionResult {
        val appContext = context.applicationContext ?: context
        val pkg = appContext.packageName
        if (!PACKAGE_NAME_REGEX.matches(pkg)) {
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown) ?: "Invalid package name."
            )
        }

        var grantOutput = ""
        try {
            val res = shellExecutor("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
            grantOutput = res.combinedOutput()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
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

        val sanitizedGrant = sanitizeUserFacingError(grantOutput, maxLength = 300)
        if (!canWriteSecureSettingsChecker(appContext)) {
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

        BlackBoxRecorder.recordPairing(
            appContext,
            "SILENT_UPGRADE_WSS_GRANT",
            isSuccess = true,
            details = sanitizedGrant.ifBlank { "granted=true" }
        )

        val restrictedOk = runAppOpsStep(
            shellExecutor = shellExecutor,
            cmd = "appops set $pkg ACCESS_RESTRICTED_SETTINGS allow",
            label = "ACCESS_RESTRICTED_SETTINGS"
        )
        val usageStatsOk = runAppOpsStep(
            shellExecutor = shellExecutor,
            cmd = "appops set $pkg GET_USAGE_STATS allow",
            label = "GET_USAGE_STATS"
        )

        BlackBoxRecorder.recordA11y(
            appContext,
            action = "SILENT_UPGRADE_PERMISSIONS_GRANTED",
            isSuccess = true,
            details = "restricted=$restrictedOk, usageStats=$usageStatsOk"
        )
        return PromotionResult.Success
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

@VisibleForTesting
internal data class SilentUpgradePostProcessorDeps(
    val disableWirelessAdb: ((Context) -> Unit)? = null,
    val disableDeveloperOptions: ((Context) -> DeveloperOptionsDisabler.DisableOutcome)? = null,
    val ensureActivatedOrRequireManual: ((Context, Boolean) -> AccessibilityActivationOutcome)? = null,
    val reconcileForceUncloak: ((Context) -> Unit)? = null,
    val notifyCapabilitiesChanged: ((Context) -> Unit)? = null,
    val cancelStaleNotifications: ((Context) -> Unit)? = null,
    val recordSuccess: ((Context, Boolean) -> Unit)? = null
)

/**
 * Post-upgrade cleanup and activation coordinator executed AFTER the ADB client has closed.
 */
object SilentUpgradePostProcessor {

    private const val TAG = "AntiPorn_SilentPost"

    @VisibleForTesting
    @Volatile
    internal var deps = SilentUpgradePostProcessorDeps()

    fun applyPostUpgradeActions(context: Context, allowDirectEnable: Boolean) {
        val appCtx = context.applicationContext ?: context
        val currentDeps = deps

        // 1. Turn off Wireless Debugging
        val disableWifiOverride = currentDeps.disableWirelessAdb
        if (disableWifiOverride != null) {
            disableWifiOverride(appCtx)
        } else {
            try {
                val resolver = appCtx.contentResolver
                if (resolver != null) {
                    Settings.Global.putInt(resolver, "adb_wifi_enabled", 0)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed turning off Wireless Debugging after silent upgrade")
            }
        }

        // 2. Silently disable Developer Options (never sets DPM restrictions)
        try {
            currentDeps.disableDeveloperOptions?.invoke(appCtx)
                ?: DeveloperOptionsDisabler.tryDisableSilently(appCtx)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed silently disabling Developer Options after silent upgrade")
        }

        // 3. Activate Accessibility silently when required or directly allowed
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

        // 4. Notify capability listeners and clear stale manual-activation notifications
        try {
            currentDeps.notifyCapabilitiesChanged?.invoke(appCtx)
                ?: AccessibilityPolicyCoordinator.notifyCapabilitiesChanged(appCtx, recordTamper = false)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "notifyCapabilitiesChanged failed during silent upgrade post-processing")
        }

        try {
            currentDeps.cancelStaleNotifications?.invoke(appCtx)
                ?: AccessibilityPolicyCoordinator.cancelStaleManualActivationNotifications(appCtx)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "cancelStaleManualActivationNotifications failed during silent upgrade post-processing")
        }

        // 5. Record SILENT_UPGRADE_SUCCESS
        val recordOverride = currentDeps.recordSuccess
        if (recordOverride != null) {
            recordOverride(appCtx, allowDirectEnable)
        } else {
            BlackBoxRecorder.recordA11y(
                appCtx,
                action = "SILENT_UPGRADE_SUCCESS",
                isSuccess = true,
                details = "allowDirectEnable=$allowDirectEnable, outcome=${outcome.name}"
            )
        }
    }

    @VisibleForTesting
    fun resetForTesting() {
        deps = SilentUpgradePostProcessorDeps()
    }
}
