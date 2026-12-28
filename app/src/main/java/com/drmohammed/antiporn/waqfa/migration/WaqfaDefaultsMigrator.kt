package com.drmohammed.antiporn.waqfa.migration

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.model.WaqfaDhikrOption
import com.drmohammed.antiporn.waqfa.model.WaqfaPauseMode
import com.drmohammed.antiporn.waqfa.model.WaqfaRapidTapAction
import org.json.JSONObject
import timber.log.Timber

/**
 * One-time idempotent migrator for:
 * (A) Pre-Dhikr installations whose persisted policy JSON has no explicit `pauseMode`.
 * (B) Post-DO+WSS auto-activation & seeding of installed infinite-scroll apps on standalone devices.
 *
 * Mirrors the `antiporn_policy_migrations` SharedPreferences pattern used by
 * [com.drmohammed.antiporn.curfew.LegacyCurfewWhitelistMigrator].
 */
object WaqfaDefaultsMigrator {

    private const val TAG = "AntiPorn_WaqfaMigration"
    private val migrationLock = Any()
    internal const val PREFS_NAME = "antiporn_policy_migrations"
    internal const val KEY_PRE_DHIKR_MIGRATED_V1 = "key_waqfa_pre_dhikr_migrated_v1"
    internal const val KEY_POST_ACTIVATION_SEEDED_V1 = "key_waqfa_auto_seeded_v1"

    internal data class StepResult(
        val policy: DevicePolicyBundle,
        val changed: Boolean,
        val markCompleted: Boolean
    )

    data class MigrationResult(
        val policy: DevicePolicyBundle,
        val preDhikrMigrated: Boolean,
        val autoSeeded: Boolean,
        val seededPackages: Set<String>
    ) {
        val changed: Boolean get() = preDhikrMigrated || autoSeeded
    }

    @VisibleForTesting
    internal fun hasExplicitPauseModeInRawJson(rawPolicyJson: String?): Boolean {
        if (rawPolicyJson.isNullOrBlank()) return false
        return try {
            val root = JSONObject(rawPolicyJson)
            if (!root.has("waqfaConfig") || root.isNull("waqfaConfig")) return false
            val waqfa = root.optJSONObject("waqfaConfig") ?: return false
            waqfa.has("pauseMode") &&
                !waqfa.isNull("pauseMode") &&
                waqfa.optString("pauseMode", "").isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    @VisibleForTesting
    internal fun computePreDhikrMigration(
        policy: DevicePolicyBundle,
        hasPersistedPolicy: Boolean,
        hasExplicitPauseMode: Boolean,
        hasGuardians: Boolean,
        alreadyMigrated: Boolean
    ): StepResult {
        if (alreadyMigrated) {
            return StepResult(policy, changed = false, markCompleted = false)
        }
        if (!hasPersistedPolicy) {
            return StepResult(policy, changed = false, markCompleted = true)
        }
        if (policy.isSupervised || !policy.guardianUid.isNullOrBlank() || hasGuardians) {
            return StepResult(policy, changed = false, markCompleted = false)
        }
        if (hasExplicitPauseMode) {
            return StepResult(policy, changed = false, markCompleted = true)
        }

        val migratedWaqfa = policy.waqfaConfig.copy(
            pauseMode = WaqfaPauseMode.DHIKR_COUNTER,
            dhikrOptionId = WaqfaDhikrOption.RANDOM.id,
            dhikrTargetCount = WaqfaConfig.DEFAULT_DHIKR_TARGET_COUNT,
            dhikrRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP
        )
        return StepResult(
            policy = policy.copy(waqfaConfig = migratedWaqfa),
            changed = true,
            markCompleted = true
        )
    }

    @VisibleForTesting
    internal fun computePostActivationAutoSeed(
        policy: DevicePolicyBundle,
        isDeviceOwner: Boolean,
        hasWriteSecureSettings: Boolean,
        hasGuardians: Boolean,
        alreadySeeded: Boolean,
        installedRecommendedPackages: Set<String>
    ): StepResult {
        if (alreadySeeded) {
            return StepResult(policy, changed = false, markCompleted = false)
        }
        if (!isDeviceOwner || !hasWriteSecureSettings) {
            return StepResult(policy, changed = false, markCompleted = false)
        }
        if (policy.isSupervised || !policy.guardianUid.isNullOrBlank() || hasGuardians) {
            return StepResult(policy, changed = false, markCompleted = true)
        }
        if (policy.waqfaConfig.isEnabled || policy.waqfaConfig.targetPackages.isNotEmpty()) {
            return StepResult(policy, changed = false, markCompleted = true)
        }
        if (installedRecommendedPackages.isEmpty()) {
            return StepResult(policy, changed = false, markCompleted = true)
        }

        val seededWaqfa = policy.waqfaConfig.copy(
            isEnabled = true,
            targetPackages = installedRecommendedPackages
        )
        return StepResult(
            policy = policy.copy(waqfaConfig = seededWaqfa),
            changed = true,
            markCompleted = true
        )
    }

    fun markPreDhikrMigrated(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit(commit = true) { putBoolean(KEY_PRE_DHIKR_MIGRATED_V1, true) }
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed persisting %s flag", KEY_PRE_DHIKR_MIGRATED_V1)
        }
    }

    fun markPostActivationSeeded(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit(commit = true) { putBoolean(KEY_POST_ACTIVATION_SEEDED_V1, true) }
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Failed persisting %s flag", KEY_POST_ACTIVATION_SEEDED_V1)
        }
    }

    fun migrateOnColdStart(
        context: Context,
        policy: DevicePolicyBundle,
        rawPolicyJson: String?,
        hasPersistedPolicy: Boolean,
        hasGuardians: Boolean,
        deferCompletionFlag: Boolean = false
    ): MigrationResult = synchronized(migrationLock) {
        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "SharedPreferences unavailable; deferring Waqfa defaults migration")
            return@synchronized MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())
        } ?: return@synchronized MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())

        var workingPolicy = policy
        var preDhikrMigrated = false

        val preDhikrAlreadyMigrated = prefs.getBoolean(KEY_PRE_DHIKR_MIGRATED_V1, false)
        if (!preDhikrAlreadyMigrated) {
            val preDhikrStep = computePreDhikrMigration(
                policy = workingPolicy,
                hasPersistedPolicy = hasPersistedPolicy,
                hasExplicitPauseMode = hasExplicitPauseModeInRawJson(rawPolicyJson),
                hasGuardians = hasGuardians,
                alreadyMigrated = false
            )
            if (preDhikrStep.changed) {
                workingPolicy = preDhikrStep.policy
                preDhikrMigrated = true
            }
            if (preDhikrStep.markCompleted && !(preDhikrStep.changed && deferCompletionFlag)) {
                prefs.edit(commit = true) {
                    putBoolean(KEY_PRE_DHIKR_MIGRATED_V1, true)
                }
            }
            if (preDhikrMigrated) {
                Timber.tag(TAG).i("Migrated pre-Dhikr Waqfa defaults once to DHIKR_COUNTER + RANDOM + 10 + IGNORE_RAPID_TAP")
                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "WAQFA_PRE_DHIKR_MIGRATED",
                    isSuccess = true,
                    details = "enabled=${workingPolicy.waqfaConfig.isEnabled}, apps=${workingPolicy.waqfaConfig.targetPackages.size}"
                )
            }
        }

        val seedResult = runPostActivationSeedLocked(
            appContext = appContext,
            prefs = prefs,
            policy = workingPolicy,
            hasGuardians = hasGuardians,
            deferCompletionFlag = deferCompletionFlag
        )

        return@synchronized MigrationResult(
            policy = seedResult.policy,
            preDhikrMigrated = preDhikrMigrated,
            autoSeeded = seedResult.autoSeeded,
            seededPackages = seedResult.seededPackages
        )
    }

    fun seedAfterActivationIfNeeded(
        context: Context,
        policy: DevicePolicyBundle,
        hasGuardians: Boolean,
        deferCompletionFlag: Boolean = false
    ): MigrationResult = synchronized(migrationLock) {
        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "SharedPreferences unavailable; deferring Waqfa auto-seed")
            return@synchronized MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())
        } ?: return@synchronized MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())

        return@synchronized runPostActivationSeedLocked(
            appContext = appContext,
            prefs = prefs,
            policy = policy,
            hasGuardians = hasGuardians,
            deferCompletionFlag = deferCompletionFlag
        )
    }

    private fun runPostActivationSeedLocked(
        appContext: Context,
        prefs: android.content.SharedPreferences,
        policy: DevicePolicyBundle,
        hasGuardians: Boolean,
        deferCompletionFlag: Boolean
    ): MigrationResult {
        if (prefs.getBoolean(KEY_POST_ACTIVATION_SEEDED_V1, false)) {
            return MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())
        }

        val isDeviceOwner = runCatching { SafeDpmGateway.isDeviceOwner(appContext) }.getOrDefault(false)
        val hasWss = runCatching {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!isDeviceOwner || !hasWss) {
            return MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())
        }

        val isEligibleForLookup = !policy.isSupervised &&
            policy.guardianUid.isNullOrBlank() &&
            !hasGuardians &&
            !policy.waqfaConfig.isEnabled &&
            policy.waqfaConfig.targetPackages.isEmpty()

        val installedRecommended = if (isEligibleForLookup) {
            WaqfaRecommendedAppsCatalog.resolveInstalledRecommendedPackages(
                context = appContext,
                blacklistedPackages = policy.customBlacklistPackages
            )
        } else {
            emptySet()
        }

        val step = computePostActivationAutoSeed(
            policy = policy,
            isDeviceOwner = true,
            hasWriteSecureSettings = true,
            hasGuardians = hasGuardians,
            alreadySeeded = false,
            installedRecommendedPackages = installedRecommended
        )

        if (step.markCompleted && !(step.changed && deferCompletionFlag)) {
            prefs.edit(commit = true) {
                putBoolean(KEY_POST_ACTIVATION_SEEDED_V1, true)
            }
        }

        if (step.changed) {
            val seededPkgs = step.policy.waqfaConfig.targetPackages
            Timber.tag(TAG).i("Auto-activated Waqfa post DO+WSS with %d installed recommended apps", seededPkgs.size)
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "WAQFA_AUTO_SEEDED_POST_DO_WSS",
                isSuccess = true,
                details = "seededCount=${seededPkgs.size}"
            )
            return MigrationResult(
                policy = step.policy,
                preDhikrMigrated = false,
                autoSeeded = true,
                seededPackages = seededPkgs
            )
        }

        return MigrationResult(policy, preDhikrMigrated = false, autoSeeded = false, seededPackages = emptySet())
    }
}
