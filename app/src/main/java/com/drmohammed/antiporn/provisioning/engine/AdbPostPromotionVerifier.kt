package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SystemAppsHealingManager
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.shields.DnsShield
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Mandatory post-promotion verification gate executed before disabling Wireless ADB.
 *
 * Ensures Device Owner activation actually took effect, repairs `user_setup_complete`,
 * heals any stranded frozen packages, verifies `WRITE_SECURE_SETTINGS`, `GET_USAGE_STATS`,
 * and Private DNS, and triggers initial protection enforcement before closing `adb_wifi_enabled`.
 */
internal object AdbPostPromotionVerifier {

    private const val TAG = "AntiPorn_PostVerify"
    private const val DO_POLL_ATTEMPTS = 10
    private const val DO_POLL_INTERVAL_MS = 200L
    private const val POST_DISABLE_CHECK_DELAY_MS = 300L

    internal data class PostVerifyCapabilities(
        val hasWriteSecureSettings: Boolean,
        val hasUsageStats: Boolean,
        val privateDnsConfigured: Boolean?
    )

    internal fun readLocalAdbWifiEnabled(appContext: Context): Boolean? = try {
        val resolver = appContext.contentResolver ?: return null
        Settings.Global.getInt(resolver, "adb_wifi_enabled", 0) == 1
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).w(e, "Failed reading local adb_wifi_enabled state")
        null
    }

    private const val DISABLE_ADB_WIFI_CMD = "settings put global adb_wifi_enabled 0"

    /**
     * Strict read-only allowlist for automatic reconnect-and-retry when an ADB shell session drops.
     * State-mutating commands (`pm grant`, `appops set`, `settings put`, `pm enable`, `rm`,
     * `dumpsys deviceidle whitelist +...`, `cmd netpolicy add`, or any command containing shell
     * control metacharacters) are NEVER blindly re-executed on response loss.
     */
    @VisibleForTesting
    internal fun isSafeReadOnlyShellCommand(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any {
                it == ';' || it == '&' || it == '|' || it == '`' || it == '$' ||
                    it == '>' || it == '<' || it == '\n' || it == '\r'
            }
        ) {
            return false
        }
        val tokens = trimmed.split(Regex("\\s+"))
        if (tokens.isEmpty()) return false
        return when (tokens[0]) {
            "getprop" -> tokens.size <= 2
            "settings" -> when {
                tokens.size >= 4 && tokens[1] == "get" -> true
                tokens.size >= 6 && tokens[1] == "--user" && tokens[3] == "get" -> true
                else -> false
            }
            "pm" -> tokens.size >= 3 && tokens[1] == "list" && tokens[2] == "packages"
            "dumpsys" -> (tokens.size == 2 && tokens[1] == "deviceidle") ||
                (tokens.size == 3 && tokens[1] == "deviceidle" && tokens[2] == "whitelist")
            "cmd" -> tokens.size >= 3 && tokens[1] == "netpolicy" && tokens[2] == "list"
            else -> false
        }
    }

    @VisibleForTesting
    internal fun createResilientShell(
        initialShell: suspend (String) -> ShellResult,
        reconnectShellProvider: (suspend () -> (suspend (String) -> ShellResult)?)?
    ): suspend (String) -> ShellResult {
        var activeShell = initialShell
        return { cmd ->
            try {
                activeShell(cmd)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val normalizedCmd = cmd.trim()
                if (normalizedCmd == DISABLE_ADB_WIFI_CMD) {
                    // Turning off adb_wifi_enabled tears down ADB immediately by design; do not reconnect.
                    throw e
                }
                val fresh = reconnectShellProvider?.invoke()
                if (fresh != null) {
                    activeShell = fresh
                    if (isSafeReadOnlyShellCommand(normalizedCmd)) {
                        Timber.tag(TAG).i("Reconnected ADB session; retrying safe read-only command")
                        fresh(cmd)
                    } else {
                        Timber.tag(TAG).w(
                            e,
                            "Reconnected ADB session after response loss on state-mutating command; skipping blind replay so caller can verify device state"
                        )
                        throw e
                    }
                } else {
                    throw e
                }
            }
        }
    }

    /**
     * Runs the 7-step post-promotion verification gate.
     * Wireless ADB is disabled ONLY after steps 1–6 pass (including verified healing of all
     * tracked frozen packages and verified grant of every required capability); if verification
     * fails, Wireless ADB remains open for safe retry.
     */
    suspend fun verifyAndFinalize(
        context: Context,
        client: OwnedAdbSession,
        userId: Int,
        didSetupBypass: Boolean,
        reconnectProvider: (suspend () -> OwnedAdbSession?)? = null
    ): PromotionResult {
        val ownedClients = mutableListOf<OwnedAdbSession>()
        val resilientShell = createResilientShell(
            initialShell = { cmd -> client.shell(cmd) },
            reconnectShellProvider = if (reconnectProvider == null) {
                null
            } else {
                {
                    val fresh = reconnectProvider.invoke()
                    if (fresh != null) {
                        ownedClients.add(fresh)
                        val freshShell: suspend (String) -> ShellResult = { cmd -> fresh.shell(cmd) }
                        freshShell
                    } else {
                        null
                    }
                }
            }
        )
        return try {
            verifyAndFinalizeWithShell(
                context = context,
                userId = userId,
                didSetupBypass = didSetupBypass,
                shellExecutor = resilientShell,
                privateDnsProvisioner = { appCtx -> AdbPromotionExecutor.provisionPrivateDnsViaAdbWithShell(appCtx, resilientShell) }
            )
        } finally {
            withContext(NonCancellable) {
                ownedClients.forEach { runCatching { it.close() } }
            }
        }
    }

    @VisibleForTesting
    internal suspend fun verifyAndFinalizeWithShell(
        context: Context,
        userId: Int,
        didSetupBypass: Boolean,
        shellExecutor: suspend (String) -> ShellResult,
        isDeviceOwnerChecker: (Context) -> Boolean = { SafeDpmGateway.isDeviceOwner(it) },
        canWriteSecureSettingsChecker: (Context) -> Boolean = { AccessibilitySelfActivator.canWriteSecureSettings(it) },
        hasUsageStatsChecker: (Context) -> Boolean = { com.drmohammed.antiporn.curfew.CurfewForegroundWatcher.hasUsageStatsPermission(it) },
        privateDnsProvisioner: suspend (Context) -> Unit = {},
        postDoHardeningRunner: (suspend (Context) -> Unit)? = null,
        applyEnforcement: suspend (Context) -> Unit = { appCtx ->
            withContext(Dispatchers.IO) {
                try {
                    ProtectionEngine.applyAllSync(appCtx)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Post-promotion ProtectionEngine.applyAllSync encountered non-fatal error")
                }
                try {
                    com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appCtx).startFirestoreSync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Post-promotion PolicyRepository.startFirestoreSync encountered non-fatal error")
                }
                try {
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.getInstance(appCtx).syncZeroTrustBaselineAndReconcileAsync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Post-promotion syncZeroTrustBaselineAndReconcileAsync encountered non-fatal error")
                }
                try {
                    SystemAppsHealingManager.healPreInstalledStoresSafely(appCtx, force = true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Post-promotion healPreInstalledStoresSafely encountered non-fatal error")
                }
            }
        },
        pollIntervalMs: Long = DO_POLL_INTERVAL_MS,
        sdkInt: Int = Build.VERSION.SDK_INT,
        postDisableCheckDelayMs: Long = POST_DISABLE_CHECK_DELAY_MS,
        localAdbWifiEnabledChecker: (Context) -> Boolean? = { readLocalAdbWifiEnabled(it) }
    ): PromotionResult {
        val appContext = context.applicationContext ?: context

        // 1. Poll SafeDpmGateway.isDeviceOwner up to 2,000ms (10 x 200ms)
        if (!awaitDeviceOwnerConfirmed(appContext, isDeviceOwnerChecker, pollIntervalMs)) {
            Timber.tag(TAG).e("Post-DO verification failed: isDeviceOwner=false after ${DO_POLL_ATTEMPTS * DO_POLL_INTERVAL_MS}ms")
            BlackBoxRecorder.recordPairing(
                appContext,
                "DO_POST_VERIFY_FAILED",
                isSuccess = false,
                error = "isDeviceOwner=false after 2000ms"
            )
            val failureMessage = appContext.safeGetString(R.string.provisioning_error_post_verify_failed)
                ?: "Post-promotion Device Owner verification failed."
            return PromotionResult.Failure(failureMessage)
        }

        try {
            com.drmohammed.antiporn.data.repository.ApprovalRepository
                .getInstance(appContext)
                .recordDeviceOwnerEnabledTimestamp()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed recording DO enabled timestamp in post-verify")
        }

        // 2. Restore and verify user_setup_complete == "1" if setup bypass ran
        if (didSetupBypass) {
            verifyAndRepairSetupComplete(appContext, shellExecutor, userId)
        }

        // 3. Ensure no tracked frozen packages remain disabled
        val allFrozenPackagesHealed = verifyAndHealFrozenPackages(appContext, shellExecutor)

        // 4. Re-check WRITE_SECURE_SETTINGS, GET_USAGE_STATS, and Private DNS
        val caps = verifySecureSettingsAndPrivateDns(
            appContext,
            shellExecutor,
            canWriteSecureSettingsChecker,
            hasUsageStatsChecker,
            privateDnsProvisioner,
            sdkInt
        )

        // 4.5. Apply deferred non-essential system hardening (deviceidle, netpolicy,
        // RUN_ANY_IN_BACKGROUND, Xiaomi 10020/10021) strictly AFTER Device Owner is confirmed
        // and BEFORE disabling Wireless ADB.
        if (postDoHardeningRunner != null) {
            postDoHardeningRunner(appContext)
        } else {
            AdbPromotionExecutor.applyPostDoSystemHardeningWithShell(
                appContext = appContext,
                shellExecutor = shellExecutor,
                isXiaomi = OemProvisioningHelper.isXiaomi(),
                sdkVersion = sdkInt
            )
        }

        if (caps.hasWriteSecureSettings) {
            runCatching {
                com.drmohammed.antiporn.data.repository.PolicyRepository
                    .getInstance(appContext)
                    .ensureWaqfaAutoSeededAfterActivation()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Non-fatal error auto-seeding Waqfa after DO+WSS verification")
            }
        }

        // 5. Apply all shields and heal pre-installed OEM stores on Dispatchers.IO
        // (D11: NEVER skip ProtectionEngine.applyAllSync when WRITE_SECURE_SETTINGS or GET_USAGE_STATS fails!)
        applyEnforcement(appContext)

        if (!allFrozenPackagesHealed) {
            Timber.tag(TAG).e("Post-promotion gate keeping Wireless ADB open: stranded frozen packages still remain.")
            BlackBoxRecorder.recordPairing(
                appContext,
                "DO_POST_VERIFY_STRANDED_REMAIN",
                isSuccess = false,
                error = "userId=$userId, ledgerRemaining=true"
            )
            val healFailureMessage = appContext.safeGetString(R.string.provisioning_error_heal_failed)
                ?: "Could not re-enable stranded apps via Wireless ADB."
            return PromotionResult.Failure(healFailureMessage)
        }

        val missingWss = !caps.hasWriteSecureSettings
        val missingUsage = !caps.hasUsageStats
        val dnsFailed = caps.privateDnsConfigured == false
        if (missingWss || missingUsage) {
            Timber.tag(TAG).w(
                "DO confirmed and freeze ledger clean, but capabilities incomplete (wss=%b, usage=%b, dns=%s); returning PartialSuccess",
                caps.hasWriteSecureSettings, caps.hasUsageStats, caps.privateDnsConfigured
            )
            BlackBoxRecorder.recordPairing(
                appContext,
                "DO_POST_VERIFY_PARTIAL_CAPABILITIES",
                isSuccess = true,
                details = "doConfirmed=true, ledgerClean=true, wss=${caps.hasWriteSecureSettings}, usage=${caps.hasUsageStats}, dns=${caps.privateDnsConfigured}"
            )
            val adbWifiOn = localAdbWifiEnabledChecker(appContext) == true
            val msg = buildPartialSuccessMessage(appContext, missingWss, missingUsage, dnsFailed, adbWifiStillEnabled = adbWifiOn)
            return PromotionResult.PartialSuccess(
                missingWriteSecureSettings = missingWss,
                missingUsageStats = missingUsage,
                privateDnsFailed = dnsFailed,
                adbWifiStillEnabled = adbWifiOn,
                message = msg
            )
        }

        // 6. Record verification success BEFORE disabling wireless ADB
        BlackBoxRecorder.recordPairing(
            appContext,
            "DO_POST_VERIFY_SUCCESS",
            isSuccess = true,
            details = "userId=$userId, didSetupBypass=$didSetupBypass, wss=true, usage=true, dns=${caps.privateDnsConfigured}"
        )

        // 7. Absolute final step: disable Wireless ADB, then verify locally (NEVER over dead ADB shell!)
        disableWirelessAdbSilently(shellExecutor)
        if (postDisableCheckDelayMs > 0L) delay(postDisableCheckDelayMs)
        val adbWifiStillEnabled = localAdbWifiEnabledChecker(appContext) == true
        if (adbWifiStillEnabled || dnsFailed) {
            val msg = buildPartialSuccessMessage(appContext, false, false, dnsFailed, adbWifiStillEnabled)
            BlackBoxRecorder.recordPairing(
                appContext,
                "DO_POST_VERIFY_PARTIAL_POST_DISABLE",
                isSuccess = true,
                details = "adbWifiStillEnabled=$adbWifiStillEnabled, dns=${caps.privateDnsConfigured}"
            )
            return PromotionResult.PartialSuccess(
                missingWriteSecureSettings = false,
                missingUsageStats = false,
                privateDnsFailed = dnsFailed,
                adbWifiStillEnabled = adbWifiStillEnabled,
                message = msg
            )
        }
        return PromotionResult.Success
    }

    private fun buildPartialSuccessMessage(
        appContext: Context,
        missingWss: Boolean,
        missingUsage: Boolean,
        dnsFailed: Boolean,
        adbWifiStillEnabled: Boolean
    ): String {
        val issues = buildList {
            if (missingWss) add(appContext.safeGetString(R.string.provisioning_partial_success_missing_wss) ?: "WRITE_SECURE_SETTINGS missing")
            if (missingUsage) add(appContext.safeGetString(R.string.provisioning_partial_success_missing_usage) ?: "Usage Access missing")
            if (dnsFailed) add(appContext.safeGetString(R.string.provisioning_partial_success_dns_failed) ?: "Private DNS not configured")
            if (adbWifiStillEnabled) add(appContext.safeGetString(R.string.provisioning_partial_success_adb_wifi_on) ?: "Wireless debugging still enabled")
        }
        val joined = issues.joinToString(" • ")
        return appContext.safeGetString(R.string.provisioning_partial_success_desc, joined)
            ?: "Device Owner is active, with pending items: $joined"
    }

    private suspend fun awaitDeviceOwnerConfirmed(
        appContext: Context,
        isDeviceOwnerChecker: (Context) -> Boolean,
        pollIntervalMs: Long
    ): Boolean {
        repeat(DO_POLL_ATTEMPTS) { attempt ->
            if (isDeviceOwnerChecker(appContext)) {
                return true
            }
            if (attempt < DO_POLL_ATTEMPTS - 1 && pollIntervalMs > 0L) {
                delay(pollIntervalMs)
            }
        }
        return isDeviceOwnerChecker(appContext)
    }

    private suspend fun verifyAndRepairSetupComplete(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        userId: Int
    ) {
        try {
            val current = shellExecutor("settings --user $userId get secure user_setup_complete").stdoutText.trim()
            if (current == "1") return

            Timber.tag(TAG).w("user_setup_complete was '$current' after promotion; restoring to 1")
            try {
                shellExecutor("settings --user $userId put secure user_setup_complete 1")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "ADB restore of user_setup_complete failed")
            }
            try {
                com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway.putSecureIntIfChanged(
                    appContext,
                    SetupStateRecoveryGuard.SETTING_USER_SETUP_COMPLETE,
                    1
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "ContentResolver restore of user_setup_complete failed")
            }

            val rechecked = shellExecutor("settings --user $userId get secure user_setup_complete").stdoutText.trim()
            if (rechecked != "1") {
                Timber.tag(TAG).e("user_setup_complete re-verification returned '$rechecked'")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "POST_VERIFY_SETUP_COMPLETE_REPAIR",
                    isSuccess = false,
                    error = "before=$current, after=$rechecked"
                )
            } else {
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "POST_VERIFY_SETUP_COMPLETE_REPAIR",
                    isSuccess = true,
                    details = "repaired from '$current' to '1'"
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed verifying user_setup_complete")
        }
    }

    private suspend fun verifyAndHealFrozenPackages(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult
    ): Boolean {
        return try {
            val stillDisabled = ProvisioningFreezeRecoveryStore.findStillDisabledTrackedPackages(appContext)
            if (stillDisabled.isNotEmpty()) {
                Timber.tag(TAG).w("Found ${stillDisabled.size} still-disabled tracked package(s); healing via ADB")
                AdbPackageFreezeManager.healStrandedPackagesWithShell(appContext, shellExecutor)
            }
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext) is LedgerReadResult.Empty
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed healing stranded packages in post-verify")
            false
        }
    }

    private suspend fun verifySecureSettingsAndPrivateDns(
        appContext: Context,
        shellExecutor: suspend (String) -> ShellResult,
        canWriteSecureSettingsChecker: (Context) -> Boolean,
        hasUsageStatsChecker: (Context) -> Boolean,
        privateDnsProvisioner: suspend (Context) -> Unit,
        sdkInt: Int
    ): PostVerifyCapabilities {
        var hasWriteSecureSettings = canWriteSecureSettingsChecker(appContext)

        if (!hasWriteSecureSettings) {
            var granted = false
            try {
                val res = shellExecutor("pm grant ${appContext.packageName} android.permission.WRITE_SECURE_SETTINGS")
                granted = canWriteSecureSettingsChecker(appContext)
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_WRITE_SECURE_SETTINGS_RETRY",
                    isSuccess = granted,
                    details = AdbShellValidation.sanitizeUserFacingError(res.combinedOutput(), 200).ifBlank { "granted=$granted" }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                granted = canWriteSecureSettingsChecker(appContext)
                Timber.tag(TAG).w(e, "Retry pm grant WRITE_SECURE_SETTINGS lost response; local effect verified granted=$granted")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_WRITE_SECURE_SETTINGS_RETRY",
                    isSuccess = granted,
                    details = "response_lost_local_verify_granted=$granted"
                )
            }
            hasWriteSecureSettings = granted
        }

        var hasUsageStats = hasUsageStatsChecker(appContext)
        if (!hasUsageStats) {
            var granted = false
            try {
                try {
                    val restrictedRes = shellExecutor("appops set ${appContext.packageName} ACCESS_RESTRICTED_SETTINGS allow")
                    if (!restrictedRes.isSuccess) {
                        Timber.tag(TAG).w(
                            "Retry appops ACCESS_RESTRICTED_SETTINGS failed (exit=${restrictedRes.exitCode}): ${
                                AdbShellValidation.sanitizeUserFacingError(restrictedRes.combinedOutput(), 200)
                            }"
                        )
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Retry appops ACCESS_RESTRICTED_SETTINGS threw")
                }
                val res = shellExecutor("appops set ${appContext.packageName} GET_USAGE_STATS allow")
                granted = hasUsageStatsChecker(appContext)
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_GET_USAGE_STATS_RETRY",
                    isSuccess = granted,
                    details = AdbShellValidation.sanitizeUserFacingError(res.combinedOutput(), 200).ifBlank { "granted=$granted" }
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                granted = hasUsageStatsChecker(appContext)
                Timber.tag(TAG).w(e, "Retry appops GET_USAGE_STATS lost response; local effect verified granted=$granted")
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "ADB_GET_USAGE_STATS_RETRY",
                    isSuccess = granted,
                    details = "response_lost_local_verify_granted=$granted"
                )
            }
            hasUsageStats = granted
        }

        var privateDnsConfigured: Boolean? = null
        if (sdkInt >= Build.VERSION_CODES.Q) {
            val resolver = try {
                appContext.contentResolver
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "ContentResolver unavailable while checking Private DNS in post-verify")
                null
            }
            fun checkDnsConfigured(): Boolean {
                if (resolver == null) return false
                return try {
                    val mode = Settings.Global.getString(resolver, "private_dns_mode")
                    val specifier = Settings.Global.getString(resolver, "private_dns_specifier")
                    val expectedHost = DeviceOwnerPromoter.sanitizeDnsHostForAdb(DnsShield.getEffectiveDnsHost(appContext))
                    mode.equals("hostname", ignoreCase = true) && specifier.equals(expectedHost, ignoreCase = true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).w(e, "Failed checking Private DNS configuration in post-verify")
                    false
                }
            }
            var isDnsConfigured = checkDnsConfigured()
            if (!isDnsConfigured) {
                privateDnsProvisioner(appContext)
                isDnsConfigured = checkDnsConfigured()
            }
            // Only flag DNS failure when ContentResolver is available to verify it.
            privateDnsConfigured = if (resolver != null) isDnsConfigured else null
        }
        return PostVerifyCapabilities(hasWriteSecureSettings, hasUsageStats, privateDnsConfigured)
    }

    private suspend fun disableWirelessAdbSilently(shellExecutor: suspend (String) -> ShellResult) {
        try {
            Timber.tag(TAG).i("Disabling adb_wifi_enabled for security cleanup (leaving adb_enabled intact)...")
            shellExecutor("settings put global adb_wifi_enabled 0")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed disabling adb_wifi_enabled")
        }
    }
}
