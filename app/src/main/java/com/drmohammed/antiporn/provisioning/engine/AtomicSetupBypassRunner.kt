package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.settings.SafeSecureSettingsGateway
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.ADMIN_COMPONENT_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.DPM_BEGIN_MARKER
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.DPM_END_MARKER
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.extractDelimitedDpmOutput
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.sanitizeUserFacingError
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.Locale

/**
 * Executes the {@code user_setup_complete} bypass inside a single atomic ADB shell invocation
 * guarded by {@code HUP}/{@code PIPE} immunity, an {@code EXIT} restore trap, and
 * {@link SetupStateRecoveryGuard} crash/reboot recovery.
 */
internal object AtomicSetupBypassRunner {

    private const val TAG = "AntiPorn_AtomicBypass"
    private const val RECOVERY_TIMEOUT_MS = 5_000L
    private const val REFRESH_CLASS_NAME = "com.drmohammed.antiporn.provisioning.engine.SetupStateRefreshMain"
    private const val REFRESH_OK_MARKER = "HISN_SETUP_REFRESH_OK"
    internal const val ABORT_PUT_FAILED_PREFIX = "HISN_SETUP_ABORT=PUT_FAILED:"
    internal const val ABORT_REFRESH_FAILED = "HISN_SETUP_ABORT=REFRESH_FAILED"
    internal const val SETUP_AFTER_PREFIX = "HISN_SETUP_AFTER="
    private const val SETUP_REFRESH_PREFIX = "HISN_SETUP_REFRESH="

    internal val SAFE_APK_PATH_REGEX = Regex("^/[A-Za-z0-9._/~=+:@-]+\\.apk$")

    @VisibleForTesting
    internal fun isSafeApkPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        if (path.contains("..")) return false
        return SAFE_APK_PATH_REGEX.matches(path)
    }

    @VisibleForTesting
    internal fun buildAtomicBypassScript(userId: Int, adminComponent: String, apkPath: String): String {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }
        require(isSafeApkPath(apkPath)) { "Unsafe apkPath: $apkPath" }

        val refreshCmd = "if timeout 1 true >/dev/null 2>&1; then CLASSPATH='$apkPath' timeout 10 app_process /system/bin $REFRESH_CLASS_NAME $userId; else CLASSPATH='$apkPath' app_process /system/bin $REFRESH_CLASS_NAME $userId; fi"
        val dpmPrefix = "if timeout 1 true >/dev/null 2>&1; then timeout 15 "
        return buildString {
            append("trap '' HUP PIPE; ")
            append("did_toggle=0; ")
            append("restore() { trap - EXIT INT TERM; if [ \"\$did_toggle\" = \"1\" ]; then did_toggle=0; ")
            append("settings --user $userId put secure user_setup_complete 1 >/dev/null 2>&1; ")
            append("$refreshCmd >/dev/null 2>&1; fi; }; ")
            append("trap restore EXIT; trap 'restore; exit 130' INT; trap 'restore; exit 143' TERM; ")
            append("orig_setup=\$(settings --user $userId get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n '); ")
            append("orig_prov=\$(settings get global device_provisioned 2>/dev/null | tr -d '\\r\\n '); ")
            append("if [ \"\$orig_setup\" = \"1\" ]; then ")
            append("put_out=\$(settings --user $userId put secure user_setup_complete 0 2>&1); put_rc=\$?; ")
            append("put_lc=\$(printf \"%s\" \"\$put_out\" | tr 'A-Z' 'a-z'); put_denied=0; ")
            append("case \"\$put_lc\" in *securityexception*|*\"permission denial\"*|*\"usb debugging (security settings)\"*|*\"permission monitoring\"*) put_denied=1;; esac; ")
            append("if [ \"\$put_rc\" -ne 0 ] || [ \"\$put_denied\" = \"1\" ]; then ")
            append("printf \"%s%s\\n\" \"$ABORT_PUT_FAILED_PREFIX\" \"\$(printf \"%s\" \"\$put_out\" | tr '\\r\\n' ' ')\"; ")
            append("printf \"$SETUP_AFTER_PREFIX%s\\n\" \"\$(settings --user $userId get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n ')\"; ")
            append("exit 0; fi; did_toggle=1; ")
            append("elif [ \"\$orig_setup\" = \"0\" ] && [ \"\$orig_prov\" = \"1\" ]; then did_toggle=1; fi; ")
            append("refresh_out=\$($refreshCmd 2>&1); refresh_rc=\$?; ")
            append("printf \"$SETUP_REFRESH_PREFIX%s\\n\" \"\$(printf \"%s\" \"\$refresh_out\" | tr '\\r\\n' ' ')\"; ")
            append("refresh_ok=0; case \"\$refresh_out\" in *$REFRESH_OK_MARKER*) [ \"\$refresh_rc\" -eq 0 ] && refresh_ok=1;; esac; ")
            append("if [ \"\$refresh_ok\" != \"1\" ]; then restore; ")
            append("printf \"%s\\n\" \"$ABORT_REFRESH_FAILED\"; ")
            append("printf \"$SETUP_AFTER_PREFIX%s\\n\" \"\$(settings --user $userId get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n ')\"; ")
            append("exit 0; fi; ")
            append("printf \"%s\\n\" \"$DPM_BEGIN_MARKER\"; ")
            append("dpm_attempt=0; dpm_out=\"\"; ")
            append("while [ \"\$dpm_attempt\" -le 1 ]; do ")
            append("dpm_out=\$(${dpmPrefix}dpm set-device-owner --user $userId $adminComponent; else dpm set-device-owner --user $userId $adminComponent; fi 2>&1); ")
            append("dpm_lc=\$(printf \"%s\" \"\$dpm_out\" | tr 'A-Z' 'a-z'); ")
            append("case \"\$dpm_lc\" in *\"unknown option: --user\"*|*\"illegal option\"*) ")
            append("dpm_out=\$(${dpmPrefix}dpm set-device-owner $adminComponent; else dpm set-device-owner $adminComponent; fi 2>&1); ")
            append("dpm_lc=\$(printf \"%s\" \"\$dpm_out\" | tr 'A-Z' 'a-z');; esac; ")
            append("case \"\$dpm_lc\" in *\"being removed\"*|*\"mremovingadmins\"*) ")
            append("if [ \"\$dpm_attempt\" -eq 0 ]; then dpm_attempt=1; sleep 2; continue; fi;; esac; ")
            append("break; done; ")
            append("printf \"%s\\n\" \"\$dpm_out\"; ")
            append("printf \"%s\\n\" \"$DPM_END_MARKER\"; ")
            append("restore; ")
            append("printf \"$SETUP_AFTER_PREFIX%s\\n\" \"\$(settings --user $userId get secure user_setup_complete 2>/dev/null | tr -d '\\r\\n ')\"")
        }
    }

    suspend fun execute(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult,
        adminComponent: String,
        userId: Int,
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        canWriteSecureSettingsChecker: (Context) -> Boolean,
        apkPathProvider: (Context) -> String? = { it.applicationInfo?.sourceDir },
        userSetupWriter: (Context, Int) -> Boolean = { ctx, value ->
            userId == 0 && SafeSecureSettingsGateway.putSecureIntIfChanged(
                ctx,
                SetupStateRecoveryGuard.SETTING_USER_SETUP_COMPLETE,
                value
            )
        },
        recoveryRepair: (Context) -> Boolean = { ctx -> SetupStateRecoveryGuard.repairIfStuck(ctx) }
    ): SetupBypassOutcome {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }

        val appContext = context.applicationContext ?: context
        val apkPath = apkPathProvider(appContext)
        if (!isSafeApkPath(apkPath)) {
            val reason = "Invalid or unsafe APK path"
            Timber.tag(TAG).w("Aborting atomic setup bypass: %s", reason)
            BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_APK_PATH_INVALID", isSuccess = false, error = reason)
            return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = reason)
        }
        val validatedApkPath = apkPath ?: return SetupBypassOutcome.FallbackToPackageFreeze(
            didSetupBypass = false,
            reason = "APK path unavailable"
        )
        if (!canWriteSecureSettingsChecker(appContext)) {
            val reason = "WRITE_SECURE_SETTINGS not granted"
            Timber.tag(TAG).w("Skipping atomic setup bypass: %s", reason)
            BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_BYPASS_NO_WRITE_SECURE", isSuccess = false, error = reason)
            return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = reason)
        }

        if (!SetupStateRecoveryGuard.markPending(appContext)) {
            val reason = "Failed persisting recovery sentinel"
            Timber.tag(TAG).w("Skipping atomic setup bypass: %s", reason)
            BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_SENTINEL_FAILED", isSuccess = false, error = reason)
            return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = reason)
        }

        val beforeBypassEpochSec = AdbPromotionExecutor.captureDeviceEpochSec(shellExecutor)
        val script = buildAtomicBypassScript(userId, adminComponent, validatedApkPath)
        var shellThrew = false
        var didPossiblyToggle = true
        var setupAfter: String? = null

        try {
            val shellRes = try {
                shellExecutor(script)
            } catch (ce: CancellationException) {
                shellThrew = true
                throw ce
            } catch (t: Throwable) {
                shellThrew = true
                val err = sanitizeUserFacingError("${t.javaClass.simpleName}: ${t.message ?: "Atomic bypass threw"}", 300)
                Timber.tag(TAG).w(t, "Atomic setup bypass shell invocation threw")
                BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_ATOMIC_SHELL_ERROR", isSuccess = false, error = err)
                return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = true, reason = err)
            }

            val rawOutput = shellRes.combinedOutput()
            setupAfter = extractPrefixedValue(rawOutput, SETUP_AFTER_PREFIX)
            val refreshDetail = extractPrefixedValue(rawOutput, SETUP_REFRESH_PREFIX).orEmpty()

            extractPrefixedValue(rawOutput, ABORT_PUT_FAILED_PREFIX)?.let { putDetail ->
                didPossiblyToggle = false
                val sanitized = sanitizeUserFacingError(putDetail, 300)
                BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_PUT_FAILED", isSuccess = false, error = sanitized)
                return if (AdbPromotionExecutor.isPermissionDenialOutput(putDetail.lowercase(Locale.ROOT)) && (isXiaomi || isRealmeOrOppo)) {
                    AdbPromotionExecutor.buildOemPermissionOutcome(appContext, putDetail, isRealmeOrOppo)
                } else {
                    SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = false, reason = sanitized.ifBlank { "put 0 failed" })
                }
            }

            if (rawOutput.contains(ABORT_REFRESH_FAILED)) {
                val sanitized = sanitizeUserFacingError(refreshDetail, 300)
                BlackBoxRecorder.recordPairing(appContext, "SETUP_STATE_HELPER_RESULT", isSuccess = false, error = sanitized.ifBlank { "REFRESH_FAILED" })
                return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = true, reason = sanitized.ifBlank { "SetupStateRefreshMain failed" })
            }

            if (refreshDetail.isNotEmpty()) {
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "SETUP_STATE_HELPER_RESULT",
                    isSuccess = refreshDetail.contains(REFRESH_OK_MARKER),
                    details = sanitizeUserFacingError(refreshDetail, 300)
                )
            }

            val beginIdx = rawOutput.indexOf(DPM_BEGIN_MARKER)
            val endIdx = if (beginIdx >= 0) {
                rawOutput.indexOf(DPM_END_MARKER, startIndex = beginIdx + DPM_BEGIN_MARKER.length)
            } else {
                -1
            }
            if (beginIdx < 0 || endIdx < 0) {
                val err = sanitizeUserFacingError(rawOutput, 300).ifBlank { "Atomic bypass returned incomplete output" }
                return SetupBypassOutcome.FallbackToPackageFreeze(didSetupBypass = true, reason = err)
            }

            val dpmOutput = extractDelimitedDpmOutput(rawOutput)
            Timber.tag(TAG).i("Atomic DPM bypass output: %s", sanitizeUserFacingError(dpmOutput))
            val classified = AdbPromotionExecutor.classifySetupBypassOutput(appContext, dpmOutput, isXiaomi, isRealmeOrOppo)
            if (classified is SetupBypassOutcome.HardStopFailure && AdbPromotionExecutor.isSetupStateRejectionOutput(dpmOutput)) {
                return SetupBypassOutcome.AccountsBlockedFailure(dpmOutput)
            }
            if (beforeBypassEpochSec != null &&
                classified is SetupBypassOutcome.HardStopFailure &&
                AdbPromotionExecutor.isGenericCantSetDeviceOwnerError(dpmOutput)
            ) {
                AdbPromotionExecutor.probeDpmAccountCachePoisoned(
                    appContext,
                    shellExecutor,
                    sinceEpochSec = beforeBypassEpochSec
                )?.let { return it }
            }
            return classified
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                    val needsExplicitRepair = shellThrew || (didPossiblyToggle && setupAfter != "1")
                    if (needsExplicitRepair) {
                        var repaired = runCatching { userSetupWriter(appContext, 1) }
                            .onFailure { t -> Timber.tag(TAG).w(t, "ContentResolver fallback repair failed in finally") }
                            .getOrDefault(false)
                        if (!shellThrew) {
                            val recoveryRefreshCmd = "if timeout 1 true >/dev/null 2>&1; then CLASSPATH='$validatedApkPath' timeout 3 app_process /system/bin $REFRESH_CLASS_NAME $userId; else CLASSPATH='$validatedApkPath' app_process /system/bin $REFRESH_CLASS_NAME $userId; fi"
                            if (!repaired) {
                                repaired = withTimeoutOrNull(2_000L) {
                                    runCatching {
                                        shellExecutor("settings --user $userId put secure user_setup_complete 1").isSuccess
                                    }.onFailure { t ->
                                        Timber.tag(TAG).w(t, "ADB fallback user_setup_complete=1 failed in finally")
                                    }.getOrDefault(false)
                                } ?: false
                            }
                            withTimeoutOrNull(2_000L) {
                                runCatching {
                                    shellExecutor(recoveryRefreshCmd)
                                }.onFailure { t ->
                                    Timber.tag(TAG).w(t, "SetupStateRefreshMain fallback failed in finally")
                                }
                            }
                        }
                        if (repaired && !shellThrew) {
                            runCatching { recoveryRepair(appContext) }
                                .onFailure { t -> Timber.tag(TAG).w(t, "SetupStateRecoveryGuard repair failed in finally") }
                        } else {
                            Timber.tag(TAG).w(
                                "Explicit setup-state repair unsuccessful (shellThrew=%s, setupAfter=%s); keeping sentinel",
                                shellThrew,
                                setupAfter
                            )
                        }
                    } else {
                        runCatching { recoveryRepair(appContext) }
                            .onFailure { t -> Timber.tag(TAG).w(t, "SetupStateRecoveryGuard repair failed in finally") }
                    }
                }
            }
        }
    }

    private fun extractPrefixedValue(raw: String, prefix: String): String? =
        raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.trim()
}
