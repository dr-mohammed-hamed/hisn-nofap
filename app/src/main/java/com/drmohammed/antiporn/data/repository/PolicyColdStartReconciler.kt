package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.core.content.edit
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.dns.LocalVpnFallbackMigrator
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.LegacyCurfewWhitelistMigrator
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.waqfa.engine.WaqfaSessionManager
import com.drmohammed.antiporn.waqfa.migration.WaqfaDefaultsMigrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Handles cold-start fast cache I/O, Room/guardian reconciliation, and post-reconcile
 * subsystem notifications for [PolicyRepository].
 */
internal object PolicyColdStartReconciler {
    private const val TAG = "AntiPorn_PolicyRepo"

    internal data class ReconcileResult(
        val policy: DevicePolicyBundle,
        val needsSave: Boolean,
        val didMigrateLegacyWhitelist: Boolean,
        val didMigrateWaqfaDefaults: Boolean = false,
        val preDhikrMigrated: Boolean = false,
        val autoSeededWaqfa: Boolean = false,
        val didMigrateLocalVpnFallback: Boolean = false
    )

    fun loadFastPolicyFromCache(appContext: Context): DevicePolicyBundle? {
        try {
            val prefs = appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
            val cachedJson = prefs.getString(PolicyRepository.KEY_CACHED_POLICY_JSON, null)
            if (!cachedJson.isNullOrBlank()) {
                val parsed = DevicePolicyBundle.fromJsonOrNull(cachedJson)
                if (parsed != null) {
                    Timber.tag(TAG).d("Fast synchronous policy loaded from SharedPreferences cache (version=%d)", parsed.version)
                    return parsed
                }
                Timber.tag(TAG).w("Corrupted fast policy cache JSON; awaiting asynchronous Room reconcile")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading fast policy cache from SharedPreferences")
        }
        return null
    }

    fun saveFastPolicyCache(appContext: Context, bundle: DevicePolicyBundle, syncCommit: Boolean = false) {
        try {
            val prefs = appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
            val shouldCommit = syncCommit || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
            prefs.edit(commit = shouldCommit) {
                putString(PolicyRepository.KEY_CACHED_POLICY_JSON, bundle.toJson())
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed saving policy to fast SharedPreferences cache")
        }
    }

    suspend fun persistPolicyBundle(
        appContext: Context,
        policyDao: DevicePolicyDao,
        policyPersistMutex: Mutex,
        latestSequenceProvider: () -> Long,
        seq: Long,
        bundle: DevicePolicyBundle
    ) {
        policyPersistMutex.withLock {
            if (seq < latestSequenceProvider()) {
                Timber.tag(TAG).d("Skipping superseded disk persistence for policy v%d (seq=%d < %d)", bundle.version, seq, latestSequenceProvider())
                return@withLock
            }
            saveFastPolicyCache(appContext, bundle, syncCommit = true)
            val entity = DevicePolicyEntity.fromBundle(bundle)
            var lastError: Exception? = null
            for (attempt in 0..2) {
                if (seq < latestSequenceProvider()) {
                    Timber.tag(TAG).d("Aborting superseded Room retry for policy v%d (seq=%d < %d)", bundle.version, seq, latestSequenceProvider())
                    return@withLock
                }
                try {
                    policyDao.saveDevicePolicyBlocking(entity)
                    LocalVpnFallbackMigrator.markCompletedIfPending(appContext, bundle)
                    return@withLock
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    lastError = e
                    if (attempt < 2) {
                        delay(150L * (attempt + 1))
                    }
                }
            }
            Timber.tag(TAG).e(lastError, "Failed persisting device policy v%d to Room after retries", bundle.version)
        }
    }

    suspend fun loadAndReconcilePolicy(
        appContext: Context,
        policyDao: DevicePolicyDao,
        partnerDao: PartnerDao,
        initialPolicy: DevicePolicyBundle,
        hasCachedPolicy: Boolean
    ): ReconcileResult {
        return try {
            val roomEntity = policyDao.getDevicePolicyBlocking()
            val roomBundle = roomEntity?.toBundle()
            val rawPolicyJson = roomEntity?.policyJson ?: runCatching {
                appContext.getSharedPreferences(PolicyRepository.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(PolicyRepository.KEY_CACHED_POLICY_JSON, null)
            }.getOrNull()
            val hasPersistedPolicy = roomBundle != null || hasCachedPolicy
            val loaded = roomBundle ?: initialPolicy
            val hasGuardians = try {
                partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_GUARDIAN).isNotEmpty()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed checking guardians in SQLite during cold boot reconcile")
                false
            }
            if (loaded.isSupervised && !loaded.guardianUid.isNullOrBlank() && !hasGuardians) {
                try {
                    val guardian = PartnerEntity(
                        id = loaded.guardianUid,
                        pairingCode = AccountabilityRepository.CODE_LOCKED,
                        displayName = loaded.guardianName ?: appContext.getString(com.drmohammed.antiporn.R.string.guardian_default_name),
                        role = PartnerEntity.ROLE_GUARDIAN,
                        status = PartnerEntity.STATUS_ACTIVE,
                        createdAt = loaded.updatedAt,
                        lastSyncAt = loaded.updatedAt
                    )
                    partnerDao.savePartnerBlocking(guardian)
                    Timber.tag(TAG).i("Reconciled missing guardian in SQLite on cold boot: %s", AiTelemetryReporter.maskIdentifier(loaded.guardianName))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed reconciling missing guardian in SQLite")
                }
            }

            var workingPolicy = loaded
            var needsSave = false
            if (!hasGuardians && workingPolicy.version == 1L && workingPolicy.isVpnBlackholeEnabled != CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED) {
                workingPolicy = workingPolicy.copy(isVpnBlackholeEnabled = CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED)
                needsSave = true
            }
            if (!hasGuardians &&
                !workingPolicy.isSupervised &&
                workingPolicy.guardianUid.isNullOrBlank() &&
                !workingPolicy.hasAllSelfControlPermissionsEnabled()
            ) {
                workingPolicy = workingPolicy.withAllSelfControlPermissionsEnabled()
                needsSave = true
            }
            var didMigrateLegacyWhitelist = false
            val migration = LegacyCurfewWhitelistMigrator.migrateIfNeeded(appContext, workingPolicy, hasPersistedPolicy)
            if (migration.addedPackages.isNotEmpty()) {
                workingPolicy = migration.policy
                needsSave = true
                didMigrateLegacyWhitelist = true
            }
            var didMigrateWaqfaDefaults = false
            val waqfaMigration = WaqfaDefaultsMigrator.migrateOnColdStart(
                context = appContext,
                policy = workingPolicy,
                rawPolicyJson = rawPolicyJson,
                hasPersistedPolicy = hasPersistedPolicy,
                hasGuardians = hasGuardians,
                deferCompletionFlag = true
            )
            if (waqfaMigration.changed) {
                workingPolicy = waqfaMigration.policy
                needsSave = true
                didMigrateWaqfaDefaults = true
            }
            var didMigrateLocalVpnFallback = false
            val localVpnFallbackMigration = LocalVpnFallbackMigrator.migrateOnColdStart(
                context = appContext,
                policy = workingPolicy,
                hasPersistedPolicy = hasPersistedPolicy,
                deferCompletionFlag = true
            )
            if (localVpnFallbackMigration.changed) {
                workingPolicy = localVpnFallbackMigration.policy
                needsSave = true
                didMigrateLocalVpnFallback = true
            }
            if (needsSave) {
                val reconciled = workingPolicy.copy(
                    version = if (didMigrateWaqfaDefaults || didMigrateLocalVpnFallback) {
                        workingPolicy.version + 1L
                    } else {
                        workingPolicy.version
                    },
                    updatedAt = maxOf(TrustedTimeProvider.currentTimeMillis(appContext), workingPolicy.updatedAt)
                )
                if (didMigrateLocalVpnFallback) {
                    LocalVpnFallbackMigrator.setPendingCompletionVersion(reconciled.version)
                }
                Timber.tag(TAG).i("Prepared standalone device policy reconciliation on cold boot (version=%d)", reconciled.version)
                ReconcileResult(
                    reconciled,
                    needsSave = true,
                    didMigrateLegacyWhitelist = didMigrateLegacyWhitelist,
                    didMigrateWaqfaDefaults = didMigrateWaqfaDefaults,
                    preDhikrMigrated = waqfaMigration.preDhikrMigrated,
                    autoSeededWaqfa = waqfaMigration.autoSeeded,
                    didMigrateLocalVpnFallback = didMigrateLocalVpnFallback
                )
            } else {
                ReconcileResult(
                    loaded,
                    needsSave = false,
                    didMigrateLegacyWhitelist = false,
                    didMigrateWaqfaDefaults = false
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error in loadAndReconcilePolicy")
            ReconcileResult(initialPolicy, needsSave = false, didMigrateLegacyWhitelist = false)
        }
    }

    suspend fun notifyPostReconcileListeners(appContext: Context, effectivePolicy: DevicePolicyBundle) {
        runCatching { AccessibilityModuleRegistry.notifyPolicyUpdated(effectivePolicy) }
            .onFailure { Timber.tag(TAG).w(it, "Failed notifying accessibility modules after cold-start Room reconcile") }
        runCatching { WaqfaSessionManager.getInstance(appContext).updateConfig(effectivePolicy.waqfaConfig) }
            .onFailure { Timber.tag(TAG).w(it, "Failed updating Waqfa config after cold-start Room reconcile") }
        runCatching {
            if (AccessibilityPolicyCoordinator.isAccessibilityRequired(effectivePolicy)) {
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
                    .clearStandbyState(appContext)
            }
            AccessibilityPolicyCoordinator.reconcile(appContext, effectivePolicy)
        }
            .onFailure { Timber.tag(TAG).w(it, "Failed reconciling accessibility after cold-start Room reconcile") }
        runCatching {
            com.drmohammed.antiporn.appschedule.engine.AppScheduleCoordinator
                .resolve(appContext)
                .onPolicyUpdatedAsync(effectivePolicy)
        }
            .onFailure { Timber.tag(TAG).w(it, "Failed reconciling app schedules after cold-start Room reconcile") }
        runCatching {
            com.drmohammed.antiporn.telegramlink.TelegramLinkRouterCoordinator
                .reconcile(appContext, effectivePolicy)
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.tag(TAG).w(it, "Failed reconciling TelegramLinkRouter after cold-start Room reconcile")
        }
    }
}
