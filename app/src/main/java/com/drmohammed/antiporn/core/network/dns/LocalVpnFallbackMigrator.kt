package com.drmohammed.antiporn.core.network.dns

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber

/**
 * One-time idempotent migrator that enables [DevicePolicyBundle.isLocalVpnFallbackEnabled]
 * for all existing installations (both standalone and supervised) so users benefit from
 * resilient local DNS VPN fallback by default.
 *
 * Once completed, subsequent manual opt-outs by a user or guardian are permanently respected.
 * Mirrors the `antiporn_policy_migrations` SharedPreferences pattern used by
 * [com.drmohammed.antiporn.waqfa.migration.WaqfaDefaultsMigrator].
 */
object LocalVpnFallbackMigrator {

    private const val TAG = "AntiPorn_VpnFallbackMig"
    private val migrationLock = Any()
    internal const val PREFS_NAME = "antiporn_policy_migrations"
    internal const val KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1 = "key_local_vpn_fallback_migrated_v1"

    private var pendingCompletionTargetVersion: Long? = null

    internal data class StepResult(
        val policy: DevicePolicyBundle,
        val changed: Boolean,
        val markCompleted: Boolean
    )

    data class MigrationResult(
        val policy: DevicePolicyBundle,
        val changed: Boolean
    )

    @VisibleForTesting
    internal fun computeMigration(
        policy: DevicePolicyBundle,
        hasPersistedPolicy: Boolean,
        alreadyMigrated: Boolean
    ): StepResult {
        if (alreadyMigrated) {
            return StepResult(policy, changed = false, markCompleted = false)
        }
        if (!hasPersistedPolicy) {
            return StepResult(policy, changed = false, markCompleted = true)
        }
        if (policy.isLocalVpnFallbackEnabled) {
            return StepResult(policy, changed = false, markCompleted = true)
        }
        return StepResult(
            policy = policy.copy(isLocalVpnFallbackEnabled = true),
            changed = true,
            markCompleted = true
        )
    }

    internal fun setPendingCompletionVersion(targetVersion: Long) {
        synchronized(migrationLock) {
            pendingCompletionTargetVersion = targetVersion
        }
    }

    internal fun markCompletedIfPending(context: Context, persistedPolicy: DevicePolicyBundle) {
        val shouldMark = synchronized(migrationLock) {
            val targetVersion = pendingCompletionTargetVersion ?: return@synchronized false
            persistedPolicy.version >= targetVersion
        }
        if (shouldMark && markCompleted(context)) {
            if (persistedPolicy.isLocalVpnFallbackEnabled) {
                Timber.tag(TAG).i(
                    "Migrated existing install once to enable local VPN fallback (supervised=%b, v=%d)",
                    persistedPolicy.isSupervised,
                    persistedPolicy.version
                )
                BlackBoxRecorder.recordCloudSync(
                    context.applicationContext ?: context,
                    "LOCAL_VPN_FALLBACK_MIGRATED",
                    isSuccess = true,
                    details = "supervised=${persistedPolicy.isSupervised}, v=${persistedPolicy.version}"
                )
            } else {
                Timber.tag(TAG).i(
                    "Marked local VPN fallback migration completed after concurrent opt-out (supervised=%b, v=%d)",
                    persistedPolicy.isSupervised,
                    persistedPolicy.version
                )
            }
        }
    }

    fun markCompleted(context: Context): Boolean = synchronized(migrationLock) {
        val appContext = context.applicationContext ?: context
        val committed = runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1, true)
                .commit()
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed persisting %s flag", KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1)
        }.getOrDefault(false)
        if (committed) {
            pendingCompletionTargetVersion = null
        } else {
            Timber.tag(TAG).w("SharedPreferences commit returned false for %s", KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1)
        }
        committed
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(migrationLock) {
            pendingCompletionTargetVersion = null
        }
    }

    fun migrateOnColdStart(
        context: Context,
        policy: DevicePolicyBundle,
        hasPersistedPolicy: Boolean,
        deferCompletionFlag: Boolean = false
    ): MigrationResult = synchronized(migrationLock) {
        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "SharedPreferences unavailable; deferring local VPN fallback migration")
            return@synchronized MigrationResult(policy, changed = false)
        } ?: return@synchronized MigrationResult(policy, changed = false)

        if (prefs.getBoolean(KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1, false)) {
            return@synchronized MigrationResult(policy, changed = false)
        }

        val step = computeMigration(
            policy = policy,
            hasPersistedPolicy = hasPersistedPolicy,
            alreadyMigrated = false
        )

        val shouldDefer = step.changed && deferCompletionFlag
        var committedImmediately = false
        if (step.markCompleted && !shouldDefer) {
            committedImmediately = runCatching {
                prefs.edit()
                    .putBoolean(KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1, true)
                    .commit()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Failed committing %s flag", KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1)
            }.getOrDefault(false)
            if (!committedImmediately) {
                Timber.tag(TAG).w("SharedPreferences commit returned false for %s", KEY_LOCAL_VPN_FALLBACK_MIGRATED_V1)
            }
        }

        if (step.changed && !shouldDefer && committedImmediately) {
            Timber.tag(TAG).i(
                "Migrated existing install once to enable local VPN fallback (supervised=%b)",
                step.policy.isSupervised
            )
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "LOCAL_VPN_FALLBACK_MIGRATED",
                isSuccess = true,
                details = "supervised=${step.policy.isSupervised}, v=${step.policy.version}"
            )
        }

        return@synchronized MigrationResult(
            policy = step.policy,
            changed = step.changed
        )
    }
}
