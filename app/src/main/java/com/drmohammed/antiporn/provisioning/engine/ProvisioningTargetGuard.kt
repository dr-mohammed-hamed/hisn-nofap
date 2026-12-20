package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
import android.os.UserManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Guards Device Owner promotion and silent permission upgrades against unsupported
 * Android user contexts (secondary OS users or Headless System User Mode).
 */
internal object ProvisioningTargetGuard {

    private const val TAG = "AntiPorn_TargetGuard"
    private const val DEFAULT_UNSUPPORTED_USER_MESSAGE =
        "Hisn can only be activated on the primary (owner) user, and headless system user mode is not supported."

    /**
     * Verifies the local process runs on the primary/system user and NOT in Headless System User Mode.
     * Returns a localized user-facing error message if unsupported, or `null` if permitted.
     */
    fun checkLocalTargetUser(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
        isSystemUserChecker: ((Context) -> Boolean?)? = null,
        isHeadlessSystemUserModeChecker: (() -> Boolean?)? = null
    ): String? {
        val appContext = context.applicationContext ?: context
        val errorMsg = appContext.safeGetString(R.string.provisioning_error_unsupported_user)
            ?: DEFAULT_UNSUPPORTED_USER_MESSAGE

        val isSystemUser: Boolean? = if (isSystemUserChecker != null) {
            runCatching { isSystemUserChecker(appContext) }.getOrElse { e ->
                Timber.tag(TAG).w(e, "Failed checking isSystemUser override")
                null
            }
        } else if (sdkInt >= Build.VERSION_CODES.M) {
            runCatching {
                val um = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
                um?.isSystemUser
            }.getOrElse { e ->
                Timber.tag(TAG).w(e, "Failed checking UserManager.isSystemUser")
                null
            }
        } else {
            null
        }
        if (isSystemUser == false) {
            Timber.tag(TAG).w("Provisioning rejected: app is not running on the system user")
            BlackBoxRecorder.recordPairing(appContext, "PROVISION_BLOCKED_NON_SYSTEM_USER", isSuccess = false, error = "isSystemUser=false")
            return errorMsg
        }

        val isHeadless: Boolean? = if (isHeadlessSystemUserModeChecker != null) {
            runCatching { isHeadlessSystemUserModeChecker() }.getOrElse { e ->
                Timber.tag(TAG).w(e, "Failed checking isHeadlessSystemUserMode override")
                null
            }
        } else if (sdkInt >= Build.VERSION_CODES.S && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { UserManager.isHeadlessSystemUserMode() }.getOrElse { e ->
                Timber.tag(TAG).w(e, "Failed checking UserManager.isHeadlessSystemUserMode()")
                null
            }
        } else {
            null
        }
        if (isHeadless == true) {
            Timber.tag(TAG).w("Provisioning rejected: device uses Headless System User Mode (HSUM)")
            BlackBoxRecorder.recordPairing(appContext, "PROVISION_BLOCKED_HSUM", isSuccess = false, error = "isHeadlessSystemUserMode=true")
            return errorMsg
        }

        return null
    }

    /**
     * Checks `am get-current-user` via ADB shell.
     * Refuses with a localized error if the command clearly reports a non-zero integer user ID.
     * Fails open when the shell output is unavailable/non-numeric (e.g. legacy OEM builds or mocks).
     */
    suspend fun checkShellCurrentUserIsZero(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult
    ): String? {
        val appContext = context.applicationContext ?: context
        val currentUser = try {
            val res = shellExecutor("am get-current-user")
            if (!res.isSuccess) return null
            res.stdoutText.trim().toIntOrNull() ?: return null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).d(e, "Could not query am get-current-user")
            return null
        }
        if (currentUser != 0) {
            Timber.tag(TAG).w("Provisioning rejected: active foreground user is $currentUser (expected 0)")
            BlackBoxRecorder.recordPairing(
                appContext,
                "ADB_UNSUPPORTED_CURRENT_USER",
                isSuccess = false,
                details = "currentUser=$currentUser",
                error = "Expected primary user 0"
            )
            return appContext.safeGetString(R.string.provisioning_error_unsupported_user)
                ?: DEFAULT_UNSUPPORTED_USER_MESSAGE
        }
        return null
    }
}
