package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale

/**
 * Explicit outcome of a Guardian-initiated supervision revocation attempt.
 * Distinguishes server-verified revocation from `PERMISSION_DENIED` (where supervision
 * state on the ward's server policy document could not be verified) and transient failures.
 */
sealed class SupervisionRevocationOutcome {
    object RevokedOnServer : SupervisionRevocationOutcome()
    data class UnverifiedPermissionDenied(val wardUid: String) : SupervisionRevocationOutcome()
    data class Failed(val cause: Throwable) : SupervisionRevocationOutcome()
}

/**
 * Typed domain exception carrying a localized string resource ID safe for foreground UI display.
 */
class AccountabilityUserMessageException(
    @StringRes val messageRes: Int,
    cause: Throwable? = null,
    resolvedMessage: String? = null
) : IllegalStateException(resolvedMessage, cause)

/**
 * Resolves throwables from accountability operations into localized, user-safe messages.
 * Never exposes raw exception messages, Firebase error strings, or internal UIDs to UI.
 */
object AccountabilityErrorResolver {

    @StringRes
    fun resolveMessageRes(error: Throwable?): Int {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 4) {
            if (current is AccountabilityUserMessageException) {
                return current.messageRes
            }
            current = current.cause
            depth++
        }
        return R.string.error_unknown
    }

    fun resolveMessage(context: Context, error: Throwable?): String {
        val resId = resolveMessageRes(error)
        val localizedContext = runCatching { context.withAppLocale() }.getOrDefault(context)
        return localizedContext.resources.getString(resId)
    }

    /**
     * Determines whether server-side revocation succeeded across resolved ward UIDs.
     * When a ward migrated from [originalWardUid] to a distinct [resolvedActiveUid],
     * verifying revocation on [resolvedActiveUid] is authoritative even if the legacy
     * pre-migration document returns `PERMISSION_DENIED` (already detached).
     */
    internal fun isAuthoritativeRevocationVerified(
        originalWardUid: String,
        resolvedActiveUid: String,
        targetUids: Set<String>,
        revokedTargets: Set<String>,
        hasTransientFailure: Boolean
    ): Boolean {
        if (targetUids.isEmpty()) return false
        if (revokedTargets.containsAll(targetUids)) return true
        val hasMigratedActiveUid = resolvedActiveUid.isNotBlank() && resolvedActiveUid != originalWardUid
        return hasMigratedActiveUid && resolvedActiveUid in revokedTargets && !hasTransientFailure
    }
}
