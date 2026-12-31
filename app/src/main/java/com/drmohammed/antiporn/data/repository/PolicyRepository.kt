package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.annotation.VisibleForTesting
import timber.log.Timber
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiPolicyPatchMerger
import com.drmohammed.antiporn.ai.core.policy.AiProtectionLevel
import com.drmohammed.antiporn.ai.core.policy.AiSensitivity
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.engine.DeviceOwnerTeardownManager
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.accessibility.core.AccessibilityCoreBootstrap
import com.drmohammed.antiporn.accessibility.core.AccessibilityModuleRegistry
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.waqfa.migration.WaqfaDefaultsMigrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Single Source of Truth (SSOT) repository for device protection policies.
 * Delegates Firestore bidirectional sync to [PolicyCloudSyncBridge] and remote teardown
 * execution to [RemoteTeardownHandler].
 */
class PolicyRepository(
    context: Context,
    private val policyDao: DevicePolicyDao = HisnRoomDatabase.getInstance(context).devicePolicyDao(),
    private val partnerDao: PartnerDao = HisnRoomDatabase.getInstance(context).partnerDao()
) {

    private val appContext = context.applicationContext ?: context
    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val policyStateLock = Any()

    private val _currentPolicyFlow: MutableStateFlow<DevicePolicyBundle>
    val currentPolicyFlow: StateFlow<DevicePolicyBundle>

    private val _lastBlockedGuardianTargets = MutableStateFlow<Set<String>>(emptySet())
    val lastBlockedGuardianTargets: StateFlow<Set<String>> = _lastBlockedGuardianTargets.asStateFlow()

    fun consumeLastBlockedGuardianTargets(): Set<String> {
        while (true) {
            val current = _lastBlockedGuardianTargets.value
            if (current.isEmpty() || _lastBlockedGuardianTargets.compareAndSet(current, emptySet())) {
                return current
            }
        }
    }

    private val policyPersistMutex = Mutex()
    private val persistSequence = AtomicLong(0L)
    private val roomSaveChannel = Channel<Pair<Long, DevicePolicyBundle>>(Channel.UNLIMITED)
    private val enforcementHandler = PolicyEnforcementHandler(appContext, repositoryScope)
    private val remoteTeardownHandler = RemoteTeardownHandler(appContext)
    private val cloudSyncBridge = PolicyCloudSyncBridge(
        appContext = appContext,
        partnerDao = partnerDao,
        repositoryScope = repositoryScope,
        currentPolicyProvider = { _currentPolicyFlow.value },
        remoteTeardownHandler = remoteTeardownHandler,
        onApplyCloudPolicy = { policy, forceOverride ->
            updateLocalPolicyAndEnforce(policy, forceSovereignOverride = forceOverride)
        },
        policyStateLock = policyStateLock
    )

    @Volatile
    var isInitialPolicyLoaded: Boolean = false
        private set

    @androidx.annotation.VisibleForTesting
    internal var isDeviceOwnerProvider: (Context) -> Boolean = {
        com.drmohammed.antiporn.core.engine.ProtectionEngine.isDeviceOwner(it)
    }

    @VisibleForTesting
    internal var guardianGrantStoreProvider: () -> com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore? = {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull()
    }

    @VisibleForTesting
    internal var selfControlLockStoreProvider: () -> com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore? = {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull()
    }

    @VisibleForTesting
    internal var unlockRequestSyncBridgeProvider: () -> UnlockRequestSyncBridge? = {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull()
    }

    @VisibleForTesting
    internal var unlockRequestRepositoryProvider: () -> UnlockRequestRepository? = {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull()
    }

    private val initialPolicyReady = CompletableDeferred<Unit>()

    val isInitialReconciliationComplete: Boolean
        get() = initialPolicyReady.isCompleted

    init {
        val cachedPolicy = loadFastPolicyFromCache()
        val hasCachedPolicy = cachedPolicy != null
        isInitialPolicyLoaded = hasCachedPolicy
        val initialPolicy = cachedPolicy ?: DevicePolicyBundle.defaultPolicy()
        _currentPolicyFlow = MutableStateFlow(initialPolicy)
        currentPolicyFlow = _currentPolicyFlow.asStateFlow()
        if (!AccessibilityCoreBootstrap.ensureInitializedInternal(appContext, initialPolicy)) {
            AccessibilityModuleRegistry.notifyPolicyUpdated(initialPolicy)
        }
        SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = initialPolicy.isSelfControlAllowed

        repositoryScope.launch {
            for ((seq, policyToSave) in roomSaveChannel) {
                persistPolicyBundle(seq, policyToSave)
            }
        }

        repositoryScope.launch {
            var didMigrateLegacyWhitelist = false
            var didMigrateWaqfaDefaults = false
            var didMigrateLocalVpnFallback = false
            var preDhikrMigrated = false
            var autoSeededWaqfa = false
            var wasAdopted = false
            var effectivePolicyAfterReconcile = initialPolicy
            try {
                val reconcileResult = loadAndReconcilePolicy(initialPolicy, hasCachedPolicy)
                val reconciled = reconcileResult.policy
                val needsSave = reconcileResult.needsSave
                didMigrateLegacyWhitelist = reconcileResult.didMigrateLegacyWhitelist
                didMigrateWaqfaDefaults = reconcileResult.didMigrateWaqfaDefaults
                didMigrateLocalVpnFallback = reconcileResult.didMigrateLocalVpnFallback
                preDhikrMigrated = reconcileResult.preDhikrMigrated
                autoSeededWaqfa = reconcileResult.autoSeededWaqfa
                val (adopted, effectivePolicy) = synchronized(policyStateLock) {
                    val current = _currentPolicyFlow.value
                    val noConcurrentUpdate = current == initialPolicy
                    val shouldAdoptInitialRoomLoad = !hasCachedPolicy && noConcurrentUpdate
                    val isNewerOrEqualReconciled = reconciled != current &&
                        (shouldAdoptInitialRoomLoad ||
                            reconciled.version > current.version ||
                            (reconciled.version == current.version &&
                                (reconciled.updatedAt > current.updatedAt ||
                                    (noConcurrentUpdate && reconciled.updatedAt >= current.updatedAt))))
                    val didAdopt = if (isNewerOrEqualReconciled) {
                        _currentPolicyFlow.value = reconciled
                        SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = reconciled.isSelfControlAllowed
                        if (needsSave || !hasCachedPolicy) {
                            schedulePolicyPersistenceLocked(reconciled)
                        }
                        true
                    } else if (!hasCachedPolicy && reconciled == current) {
                        schedulePolicyPersistenceLocked(current)
                        true
                    } else {
                        false
                    }
                    isInitialPolicyLoaded = true
                    didAdopt to _currentPolicyFlow.value
                }
                wasAdopted = adopted
                effectivePolicyAfterReconcile = effectivePolicy
                if (wasAdopted) {
                    if (preDhikrMigrated) {
                        WaqfaDefaultsMigrator.markPreDhikrMigrated(appContext)
                    }
                    if (autoSeededWaqfa) {
                        WaqfaDefaultsMigrator.markPostActivationSeeded(appContext)
                    }
                } else if (didMigrateLocalVpnFallback) {
                    // A newer/concurrent policy superseded cold-start migration; mark complete so opt-outs aren't overridden next boot.
                    com.drmohammed.antiporn.core.network.dns.LocalVpnFallbackMigrator.markCompleted(appContext)
                }
                // Fast cache write is handled serially inside persistPolicyBundle under policyPersistMutex.
                if (adopted || effectivePolicy != initialPolicy) {
                    PolicyColdStartReconciler.notifyPostReconcileListeners(appContext, effectivePolicy)
                }
                if (adopted) {
                    remoteTeardownHandler.checkAndApplyRemoteSelfControlReset(reconciled)
                    RemoteModeUnlockHandler.checkAndApplyRemoteModeUnlock(appContext, reconciled)
                }
            } finally {
                isInitialPolicyLoaded = true
                initialPolicyReady.complete(Unit)
            }

            if (didMigrateLocalVpnFallback && wasAdopted) {
                runCatching {
                    com.drmohammed.antiporn.core.network.dns.DnsFallbackConsentNotifier.cancelNotification(appContext)
                    com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.triggerImmediateEvaluationForActiveNetwork(appContext)
                }.onFailure {
                    Timber.tag(TAG).w(it, "Failed triggering DNS evaluation after local VPN fallback migration")
                }
            }

            if (didMigrateLegacyWhitelist) {
                runCatching {
                    CurfewAppResolver.invalidateCache()
                    if (CurfewEnforcer.isEffectiveBlockActive(appContext)) {
                        CurfewEnforcer.syncBlockState(appContext)
                    }
                }.onFailure {
                    Timber.tag(TAG).w(it, "Failed syncing curfew state after legacy whitelist migration")
                }

                if (CloudSyncManager.isCloudSyncEnabled(appContext) &&
                    (!effectivePolicyAfterReconcile.isSupervised ||
                        (effectivePolicyAfterReconcile.isSelfControlAllowed && effectivePolicyAfterReconcile.selfControlCurfewAllowed))
                ) {
                    cloudSyncBridge.syncPolicyToCloudAsync(
                        AccountabilityRepository.getInstance(appContext).getCachedUid(),
                        effectivePolicyAfterReconcile
                    )
                }
            } else if ((didMigrateWaqfaDefaults || didMigrateLocalVpnFallback) && wasAdopted) {
                if (CloudSyncManager.isCloudSyncEnabled(appContext) &&
                    !effectivePolicyAfterReconcile.isEffectivelySupervised
                ) {
                    cloudSyncBridge.syncPolicyToCloudAsync(
                        AccountabilityRepository.getInstance(appContext).getCachedUid(),
                        effectivePolicyAfterReconcile
                    )
                }
            }

            try {
                if (CloudSyncManager.isCloudSyncEnabled(appContext)) {
                    startFirestoreSync()
                } else {
                    safeLogInfo("Cloud sync is disabled; skipping startup Firestore sync (pure offline mode)")
                }
            } catch (t: Throwable) {
                safeLogWarn("Skipped startup cloud sync initialization: ${t.message}")
            }
        }
    }

    private fun safeLogInfo(message: String) {
        Timber.tag(TAG).i("%s", message)
    }

    private fun safeLogWarn(message: String) {
        Timber.tag(TAG).w("%s", message)
    }

    private fun loadFastPolicyFromCache(): DevicePolicyBundle? =
        PolicyColdStartReconciler.loadFastPolicyFromCache(appContext)

    private fun saveFastPolicyCache(bundle: DevicePolicyBundle, syncCommit: Boolean = false) =
        PolicyColdStartReconciler.saveFastPolicyCache(appContext, bundle, syncCommit)

    private fun schedulePolicyPersistenceLocked(bundle: DevicePolicyBundle) {
        val seq = persistSequence.incrementAndGet()
        val sendResult = roomSaveChannel.trySend(seq to bundle)
        if (!sendResult.isSuccess) {
            Timber.tag(TAG).w("Policy persistence channel unavailable; writing asynchronously on IO")
            repositoryScope.launch {
                persistPolicyBundle(seq, bundle)
            }
        }
    }

    private suspend fun persistPolicyBundle(seq: Long, bundle: DevicePolicyBundle) =
        PolicyColdStartReconciler.persistPolicyBundle(
            appContext = appContext,
            policyDao = policyDao,
            policyPersistMutex = policyPersistMutex,
            latestSequenceProvider = { persistSequence.get() },
            seq = seq,
            bundle = bundle
        )

    private suspend fun loadAndReconcilePolicy(
        initialPolicy: DevicePolicyBundle,
        hasCachedPolicy: Boolean
    ): PolicyColdStartReconciler.ReconcileResult = PolicyColdStartReconciler.loadAndReconcilePolicy(
        appContext = appContext,
        policyDao = policyDao,
        partnerDao = partnerDao,
        initialPolicy = initialPolicy,
        hasCachedPolicy = hasCachedPolicy
    )

    suspend fun awaitInitialPolicy(): DevicePolicyBundle {
        initialPolicyReady.await()
        return _currentPolicyFlow.value
    }

    fun getCurrentPolicy(): DevicePolicyBundle = _currentPolicyFlow.value

    fun startFirestoreSync() = cloudSyncBridge.startFirestoreSync()

    fun stopFirestoreSync() = cloudSyncBridge.stopFirestoreSync()

    fun updateLocalPolicyWithoutEnforcing(bundle: DevicePolicyBundle) {
        synchronized(policyStateLock) {
            _currentPolicyFlow.value = bundle
            SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = bundle.isSelfControlAllowed
            schedulePolicyPersistenceLocked(bundle)
        }
    }

    /**
     * Atomically transforms and persists the current in-memory policy under [policyStateLock]
     * without re-enforcing DPM shields, preventing TOCTOU overwrites of concurrent cloud updates.
     */
    fun updateLocalPolicyWithoutEnforcing(transform: (DevicePolicyBundle) -> DevicePolicyBundle): DevicePolicyBundle {
        return synchronized(policyStateLock) {
            val updated = transform(_currentPolicyFlow.value)
            _currentPolicyFlow.value = updated
            SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = updated.isSelfControlAllowed
            schedulePolicyPersistenceLocked(updated)
            updated
        }
    }

    /**
     * Flushes the latest in-memory policy snapshot to Room and FastCache so callers reading
     * Room directly (e.g., offline auto-rollback checks) observe the latest persisted state.
     */
    suspend fun flushPendingPersistence() {
        val (seq, bundle) = synchronized(policyStateLock) {
            persistSequence.get() to _currentPolicyFlow.value
        }
        withContext(Dispatchers.IO) {
            persistPolicyBundle(seq, bundle)
        }
    }

    /**
     * Updates policy locally without re-enforcing DPM shields and synchronously flushes
     * both FastCache and Room before returning, preventing auto-rollback races during teardown.
     */
    suspend fun updateLocalPolicyWithoutEnforcingAndFlush(bundle: DevicePolicyBundle) {
        val seq = synchronized(policyStateLock) {
            _currentPolicyFlow.value = bundle
            SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = bundle.isSelfControlAllowed
            persistSequence.incrementAndGet()
        }
        withContext(Dispatchers.IO) {
            persistPolicyBundle(seq, bundle)
        }
    }

    /**
     * Dispatches [ensureWaqfaAutoSeededAfterActivation] on [repositoryScope] so callers like
     * ProtectionEngine.applyAllSync never block on Room/SharedPreferences/PackageManager IPC.
     */
    fun enqueueWaqfaAutoSeedIfNeeded() {
        repositoryScope.launch {
            runCatching {
                ensureWaqfaAutoSeededAfterActivation()
            }.onFailure { e ->
                Timber.tag(TAG).w(e, "Non-fatal error in background Waqfa auto-seed check")
            }
        }
    }

    /**
     * Idempotently auto-seeds Waqfa with installed recommended infinite-scroll apps once
     * Device Owner + WRITE_SECURE_SETTINGS are both active on a standalone device.
     * Safe to call from any background thread (e.g. post-promotion verifier).
     */
    fun ensureWaqfaAutoSeededAfterActivation(): Boolean {
        if (!isInitialPolicyLoaded) return false
        val current = _currentPolicyFlow.value
        val hasGuardians = runCatching {
            partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_GUARDIAN).isNotEmpty()
        }.getOrDefault(false)
        val result = WaqfaDefaultsMigrator.seedAfterActivationIfNeeded(
            context = appContext,
            policy = current,
            hasGuardians = hasGuardians,
            deferCompletionFlag = true
        )
        if (!result.changed) return false
        val updated = result.policy.copy(
            version = current.version + 1L,
            updatedAt = maxOf(TrustedTimeProvider.currentTimeMillis(appContext), current.updatedAt + 1L)
        )
        val applied = updateLocalPolicyAndEnforce(updated)
        if (applied) {
            WaqfaDefaultsMigrator.markPostActivationSeeded(appContext)
        }
        return applied
    }

    fun updateLocalPolicyAndEnforce(bundle: DevicePolicyBundle, forceSovereignOverride: Boolean = false): Boolean {
        val effectiveBundle = if (!bundle.isEffectivelySupervised && bundle.guardianLockedTargets.isNotEmpty()) {
            bundle.copy(guardianLockedTargets = emptyMap())
        } else {
            bundle
        }
        var shouldTeardown = false
        val currentBeforeUpdate = synchronized(policyStateLock) {
            val current = _currentPolicyFlow.value
            Timber.tag(TAG).i(
                "[SelfControlDiag] updateLocalPolicyAndEnforce: v%d, isSupervised=%b, isSelfControlAllowed=%b, forceOverride=%b",
                effectiveBundle.version,
                effectiveBundle.isSupervised,
                effectiveBundle.isSelfControlAllowed,
                forceSovereignOverride
            )
            val isBreakoutStatusChange = current.isEffectivelySupervised && (
                effectiveBundle.breakoutStatus != current.breakoutStatus ||
                    effectiveBundle.deactivationStatus != current.deactivationStatus
                )
            if (!forceSovereignOverride &&
                (effectiveBundle.version < current.version || (!isBreakoutStatusChange && effectiveBundle.version == current.version && effectiveBundle.updatedAt < current.updatedAt))
            ) {
                Timber.tag(TAG).w(
                    "Monotonic guard: rejected stale/out-of-order policy v%d@%d (current is v%d@%d)",
                    effectiveBundle.version,
                    effectiveBundle.updatedAt,
                    current.version,
                    current.updatedAt
                )
                return@synchronized null to current
            }
            _currentPolicyFlow.value = effectiveBundle
            SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = effectiveBundle.isSelfControlAllowed
            schedulePolicyPersistenceLocked(effectiveBundle)
            val lastProcessedTeardown = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_PROCESSED_REMOTE_TEARDOWN_AT, 0L)
            shouldTeardown = shouldExecuteGuardianTeardown(effectiveBundle, lastProcessedTeardown)
            current to current
        }

        val previous = currentBeforeUpdate.first
        if (previous == null) {
            val current = currentBeforeUpdate.second
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "POLICY_REJECTED_STALE",
                isSuccess = false,
                error = "Monotonic guard reject: incoming v${effectiveBundle.version}@${effectiveBundle.updatedAt} < current v${current.version}@${current.updatedAt}"
            )
            return false
        }
        if (shouldTeardown) {
            repositoryScope.launch {
                checkAndExecutePendingGuardianTeardown(effectiveBundle)
            }
        } else {
            RemoteModeUnlockHandler.checkAndApplyRemoteModeUnlock(appContext, effectiveBundle)
            enforcementHandler.enqueueApply(effectiveBundle, previous)
        }
        recordAndHandleSupervisionChange(effectiveBundle, previous)
        remoteTeardownHandler.checkAndApplyRemoteSelfControlReset(effectiveBundle)
        return true
    }

    private fun recordAndHandleSupervisionChange(bundle: DevicePolicyBundle, previous: DevicePolicyBundle) {
        BlackBoxRecorder.recordCloudSync(
            appContext,
            "POLICY_ENFORCED_LOCALLY",
            isSuccess = true,
            details = "v${bundle.version}, curfew=${bundle.isCurfewEnabled}(${bundle.curfewStartHour}:${bundle.curfewStartMinute}-${bundle.curfewEndHour}:${bundle.curfewEndMinute}), weekend=${bundle.isWeekendCurfewEnabled}(${bundle.weekendCurfewStartHour}:${bundle.weekendCurfewStartMinute}), vpn=${bundle.isVpnBlackholeEnabled}, dns=${bundle.dnsHost}, supervised=${bundle.isSupervised}, wlCount=${bundle.customCurfewWhitelistPackages.size}, vpnBypassCount=${bundle.curfewVpnBypassPackages.size}"
        )

        if (previous.isEffectivelySupervised && !bundle.isEffectivelySupervised) {
            Timber.tag(TAG).i("Supervision revocation detected in updateLocalPolicyAndEnforce! Restoring standalone mode...")
            releaseGuardianApprovalStateSafely()
            repositoryScope.launch {
                try {
                    AccountabilityRepository.getInstance(appContext).onSupervisionRevokedLocally()
                    ApprovalRepository.getInstance(appContext).stopApprovalsSync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).e(e, "Error cleaning up supervision state on revocation")
                }
            }
        } else if (previous.isEffectivelySupervised && bundle.isEffectivelySupervised && previous.guardianUid != bundle.guardianUid) {
            Timber.tag(TAG).i("Guardian reassignment detected in updateLocalPolicyAndEnforce; clearing transient grants and reconciling listener")
            runCatching { guardianGrantStoreProvider()?.clearAll() }
                .onFailure { Timber.tag(TAG).w(it, "Failed clearing transient guardian approval grants on guardian reassignment") }
            runCatching { unlockRequestSyncBridgeProvider()?.reconcile(bundle) }
                .onFailure { Timber.tag(TAG).w(it, "Failed reconciling UnlockRequestSyncBridge on guardian reassignment") }
        } else if (!previous.isEffectivelySupervised && bundle.isEffectivelySupervised) {
            runCatching { unlockRequestSyncBridgeProvider()?.reconcile(bundle) }
                .onFailure { Timber.tag(TAG).w(it, "Failed starting UnlockRequestSyncBridge on supervision attach") }
        }
    }

    @VisibleForTesting
    internal fun releaseGuardianApprovalStateSafely() {
        runCatching { unlockRequestSyncBridgeProvider()?.stop() }
            .onFailure { Timber.tag(TAG).w(it, "Failed stopping UnlockRequestSyncBridge on supervision end") }
        val lockStore = selfControlLockStoreProvider()
        if (lockStore != null) {
            runCatching { lockStore.releaseAllGuardianApprovalLocks() }
                .onFailure {
                    Timber.tag(TAG).w(it, "Failed releasing guardian approval locks on supervision end")
                    runCatching { guardianGrantStoreProvider()?.clearAll() }
                        .onFailure { grantErr ->
                            Timber.tag(TAG).w(grantErr, "Failed clearing guardian approval grants after lock release failure")
                        }
                }
        } else {
            runCatching { guardianGrantStoreProvider()?.clearAll() }
                .onFailure { Timber.tag(TAG).w(it, "Failed clearing guardian approval grants on supervision end") }
        }
    }

    @Deprecated("Legacy convenience method")
    fun updateSelfControlAllowed(allowed: Boolean) {
        val current = _currentPolicyFlow.value
        if (current.isSelfControlAllowed == allowed) return
        val updated = current.copy(
            isSelfControlAllowed = allowed,
            updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
        )
        updateLocalPolicyAndEnforce(updated)
    }

    fun applyPolicyToSystem(bundle: DevicePolicyBundle, previousPolicy: DevicePolicyBundle = _currentPolicyFlow.value) {
        enforcementHandler.enqueueApply(bundle, previousPolicy)
    }

    val lastRemotePushFailureWasOffline: Boolean
        get() = cloudSyncBridge.lastRemotePushFailureWasOffline

    suspend fun pushPolicyToWard(wardUid: String, bundle: DevicePolicyBundle): Boolean =
        cloudSyncBridge.pushPolicyToWard(wardUid, bundle)

    suspend fun mergeAndPushRemotePolicyPatch(
        wardUid: String,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?,
        requireRemotePolicy: Boolean = false,
        transform: (DevicePolicyBundle) -> DevicePolicyBundle
    ): DevicePolicyBundle? = cloudSyncBridge.mergeAndPushRemotePolicyPatch(
        wardUid = wardUid,
        fallbackPolicy = fallbackPolicy,
        guardianUidFallback = guardianUidFallback,
        guardianNameFallback = guardianNameFallback,
        requireRemotePolicy = requireRemotePolicy,
        transform = transform
    )

    suspend fun mergeAndPushRemoteAiPolicyPatch(
        request: RemoteAiPolicyPatchRequest,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?
    ): AiPolicyMergeOutcome = cloudSyncBridge.mergeAndPushRemoteAiPolicyPatch(
        request = request,
        fallbackPolicy = fallbackPolicy,
        guardianUidFallback = guardianUidFallback,
        guardianNameFallback = guardianNameFallback
    )

    /**
     * Safely updates `screenAiProtectionLevel` and/or `screenAiSensitivity` locally with
     * strict write validation and a second-pass supervision permission check under `policyStateLock`.
     */
    suspend fun updateLocalScreenAiProfile(
        newProtectionLevel: String? = null,
        newSensitivity: String? = null,
        awaitCloudSync: Boolean = false,
        requireDeviceOwner: Boolean = true
    ): AiPolicyMergeOutcome = withContext(Dispatchers.IO) {
        try {
            if (requireDeviceOwner && !isDeviceOwnerProvider(appContext)) {
                Timber.tag(TAG).w("Rejected updateLocalScreenAiProfile: Device Owner is not active")
                return@withContext AiPolicyMergeOutcome.Unauthorized("device_owner_not_active")
            }
            initialPolicyReady.await()
            val outcomeTriple = synchronized(policyStateLock) {
                val repoSupervised = try {
                    AccountabilityRepository.getInstance(appContext).isSupervised()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to query accountability supervision in updateLocalScreenAiProfile")
                    false
                }
                val current = _currentPolicyFlow.value
                val isEffectivelySupervised = current.isEffectivelySupervised || repoSupervised
                val mergeOutcome = AiPolicyPatchMerger.mergeLocalSelfAiPatch(
                    current = current,
                    isEffectivelySupervised = isEffectivelySupervised,
                    newProtectionLevel = newProtectionLevel,
                    newSensitivity = newSensitivity
                )
                if (mergeOutcome !is AiPolicyMergeOutcome.Merged) {
                    return@synchronized Triple<AiPolicyMergeOutcome, DevicePolicyBundle?, List<String>>(
                        mergeOutcome,
                        null,
                        emptyList()
                    )
                }
                if (mergeOutcome.changedFields.isEmpty()) {
                    return@synchronized Triple<AiPolicyMergeOutcome, DevicePolicyBundle?, List<String>>(
                        mergeOutcome,
                        null,
                        emptyList()
                    )
                }
                val effectiveBaseline = if (isEffectivelySupervised && !current.isSupervised) {
                    current.copy(isSupervised = true)
                } else {
                    current
                }
                val candidatePolicy = mergeOutcome.policy.copy(isSupervised = isEffectivelySupervised)
                if (isEffectivelySupervised) {
                    val grantStore = guardianGrantStoreProvider()
                    val sanitization = GuardianLockedTargetSanitizer.sanitize(
                        sanitized = candidatePolicy,
                        current = effectiveBaseline,
                        hasValidReadyGrant = { targetId -> grantStore?.hasValidReadyGrant(targetId) == true }
                    )
                    _lastBlockedGuardianTargets.value = sanitization.blockedTargetIds
                    if (sanitization.blockedTargetIds.isNotEmpty()) {
                        Timber.tag(TAG).w(
                            "Rejected updateLocalScreenAiProfile due to guardian-locked targets: %s",
                            sanitization.blockedTargetIds.joinToString()
                        )
                        return@synchronized Triple<AiPolicyMergeOutcome, DevicePolicyBundle?, List<String>>(
                            AiPolicyMergeOutcome.Unauthorized("guardian_target_locked"),
                            null,
                            emptyList()
                        )
                    }
                } else {
                    _lastBlockedGuardianTargets.value = emptySet()
                }
                val now = TrustedTimeProvider.currentTimeMillis(appContext)
                val newPolicy = candidatePolicy.copy(
                    isSupervised = isEffectivelySupervised,
                    guardianPolicySnapshot = if (isEffectivelySupervised) {
                        current.guardianPolicySnapshot ?: current.toJson()
                    } else {
                        null
                    },
                    lastSelfModifiedAt = if (isEffectivelySupervised) now else null,
                    version = current.version + 1,
                    updatedAt = now
                )
                val consumedTargetIds = if (isEffectivelySupervised) {
                    consumeAuthorizedGuardianGrantsLocked(effectiveBaseline, newPolicy)
                } else {
                    emptyList()
                }
                _currentPolicyFlow.value = newPolicy
                schedulePolicyPersistenceLocked(newPolicy)
                enforcementHandler.enqueueApply(newPolicy, current)
                Triple<AiPolicyMergeOutcome, DevicePolicyBundle?, List<String>>(
                    AiPolicyMergeOutcome.Merged(
                        policy = newPolicy,
                        changedFields = mergeOutcome.changedFields,
                        savedVersion = newPolicy.version,
                        wardAckConfirmed = true
                    ),
                    newPolicy,
                    consumedTargetIds
                )
            }

            val (outcome, updated, consumedTargetIds) = outcomeTriple
            if (updated != null) {
                ackConsumedGuardianGrantsRemotely(consumedTargetIds)
                val myUid = AccountabilityRepository.getInstance(appContext).getCachedUid()
                val syncJob = cloudSyncBridge.syncPolicyToCloudAsync(myUid, updated)
                if (awaitCloudSync) {
                    syncJob?.join()
                }
            }
            outcome
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error in updateLocalScreenAiProfile")
            AiPolicyMergeOutcome.Error(e.message ?: "unknown_error", e)
        }
    }

    suspend fun saveAndEnforceSelfPolicy(bundle: DevicePolicyBundle): Boolean =
        mergeAndSaveSelfPolicyPatch { bundle } != null

    suspend fun mergeAndSaveSelfPolicyPatch(
        awaitCloudSync: Boolean = false,
        requireDeviceOwner: Boolean = true,
        transform: (DevicePolicyBundle) -> DevicePolicyBundle
    ): DevicePolicyBundle? = withContext(Dispatchers.IO) {
        try {
            if (requireDeviceOwner && !isDeviceOwnerProvider(appContext)) {
                Timber.tag(TAG).w("Rejected mergeAndSaveSelfPolicyPatch: Device Owner is not active")
                return@withContext null
            }
            initialPolicyReady.await()
            val saved = synchronized(policyStateLock) {
                val repoSupervised = try {
                    AccountabilityRepository.getInstance(appContext).isSupervised()
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to query accountability supervision in mergeAndSaveSelfPolicyPatch")
                    false
                }
                val current = _currentPolicyFlow.value
                val bundle = transform(current)
                val isSupervised = current.isEffectivelySupervised || bundle.isEffectivelySupervised || repoSupervised
                Timber.tag(TAG).i(
                    "[SelfControlDiag] saveAndEnforceSelfPolicy called: isSupervised=%b, current.isSelfControlAllowed=%b, bundle.isSelfControlAllowed=%b",
                    isSupervised,
                    current.isSelfControlAllowed,
                    bundle.isSelfControlAllowed
                )

                if (isSupervised && (!current.isSelfControlAllowed || !bundle.isSelfControlAllowed)) {
                    null
                } else {
                    var sanitized = bundle.copy(
                        guardianUid = current.guardianUid,
                        guardianName = current.guardianName,
                        isSupervised = isSupervised,
                        isSelfControlAllowed = current.isSelfControlAllowed,
                        selfControlCurfewAllowed = current.selfControlCurfewAllowed,
                        selfControlWebAllowed = current.selfControlWebAllowed,
                        selfControlAppsAllowed = current.selfControlAppsAllowed,
                        selfControlWaqfaAllowed = current.selfControlWaqfaAllowed,
                        selfControlPageShieldAllowed = current.selfControlPageShieldAllowed,
                        selfControlWordShieldAllowed = current.selfControlWordShieldAllowed,
                        selfControlHiddenBrowserAllowed = current.selfControlHiddenBrowserAllowed,
                        selfControlNewAppsAllowed = current.selfControlNewAppsAllowed,
                        selfControlFortressesAllowed = current.selfControlFortressesAllowed,
                        selfControlFortressUnlockAllowed = current.selfControlFortressUnlockAllowed,
                        selfControlOtherSettingsAllowed = current.selfControlOtherSettingsAllowed,
                        selfControlLockSettingsAllowed = current.selfControlLockSettingsAllowed,
                        guardianLockedTargets = if (isSupervised) current.guardianLockedTargets else emptyMap(),
                        remoteModeUnlockTarget = current.remoteModeUnlockTarget,
                        remoteModeUnlockRequestedAt = current.remoteModeUnlockRequestedAt
                    )
                    if (isSupervised) {
                        sanitized = sanitizeSupervisedSelfPolicy(sanitized, current)
                    } else {
                        _lastBlockedGuardianTargets.value = emptySet()
                    }

                    val normalizedLevel = when {
                        sanitized.screenAiProtectionLevel != current.screenAiProtectionLevel &&
                            !AiProtectionLevel.isSupportedWireValue(sanitized.screenAiProtectionLevel) -> {
                            Timber.tag(TAG).w(
                                "Rejected unsupported screenAiProtectionLevel write '%s' in mergeAndSaveSelfPolicyPatch",
                                sanitized.screenAiProtectionLevel
                            )
                            current.screenAiProtectionLevel
                        }
                        else -> AiProtectionLevel.normalizeForRoundTrip(sanitized.screenAiProtectionLevel)
                    }
                    val normalizedSensitivity = when {
                        sanitized.screenAiSensitivity != current.screenAiSensitivity &&
                            !AiSensitivity.isSupportedWireValue(sanitized.screenAiSensitivity) -> {
                            Timber.tag(TAG).w(
                                "Rejected unsupported screenAiSensitivity write '%s' in mergeAndSaveSelfPolicyPatch",
                                sanitized.screenAiSensitivity
                            )
                            current.screenAiSensitivity
                        }
                        else -> AiSensitivity.normalizeForRoundTrip(sanitized.screenAiSensitivity)
                    }

                    val now = TrustedTimeProvider.currentTimeMillis(appContext)
                    val newPolicy = sanitized.copy(
                        screenAiSchemaVersion = maxOf(
                            current.screenAiSchemaVersion,
                            sanitized.screenAiSchemaVersion,
                            DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
                        ),
                        screenAiProtectionLevel = normalizedLevel,
                        screenAiSensitivity = normalizedSensitivity,
                        fortressesConfig = sanitized.fortressesConfig.normalized(),
                        wordShieldConfig = sanitized.wordShieldConfig.normalized(),
                        hiddenBrowserShieldConfig = sanitized.hiddenBrowserShieldConfig.normalized(),
                        unmanagedBrowserGuardConfig = sanitized.unmanagedBrowserGuardConfig.normalized(),
                        guardianPolicySnapshot = if (isSupervised) (current.guardianPolicySnapshot ?: current.toJson()) else null,
                        lastSelfModifiedAt = if (isSupervised) now else null,
                        version = current.version + 1,
                        updatedAt = now
                    )
                    val consumedTargetIds = consumeAuthorizedGuardianGrantsLocked(current, newPolicy)
                    _currentPolicyFlow.value = newPolicy
                    SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = newPolicy.isSelfControlAllowed
                    schedulePolicyPersistenceLocked(newPolicy)
                    enforcementHandler.enqueueApply(newPolicy, current)
                    SavedPolicyResult(current, newPolicy, consumedTargetIds)
                }
            }

            if (saved == null) {
                Timber.tag(TAG).w("[SelfControlDiag] saveAndEnforceSelfPolicy REJECTED: self-control is disabled by supervisor!")
                BlackBoxRecorder.recordGate(
                    appContext,
                    "SELF_CONTROL_SAVE_REJECTED",
                    isSuccess = false,
                    error = "Access denied: self-control is disabled by supervisor"
                )
                return@withContext null
            }

            val previous = saved.previous
            val updated = saved.updated
            recordAndHandleSupervisionChange(updated, previous)
            ackConsumedGuardianGrantsRemotely(saved.consumedTargetIds)
            BlackBoxRecorder.recordGate(
                appContext,
                "SELF_CONTROL_POLICY_SAVED",
                isSuccess = true,
                details = "v${updated.version}, curfew=${updated.isCurfewEnabled}(${updated.curfewStartHour}:${updated.curfewStartMinute}), wlCount=${updated.customCurfewWhitelistPackages.size}, vpnBypassCount=${updated.curfewVpnBypassPackages.size}"
            )
            val myUid = AccountabilityRepository.getInstance(appContext).getCachedUid()
            val syncJob = cloudSyncBridge.syncPolicyToCloudAsync(myUid, updated)
            if (awaitCloudSync) {
                syncJob?.join()
            }
            updated
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error in mergeAndSaveSelfPolicyPatch")
            null
        }
    }

    /**
     * Approves local VPN DNS fallback on this device without weakening any existing
     * restriction, allowing supervised wards to grant 1-tap resilience consent offline.
     */
    suspend fun approveLocalVpnFallbackLocally(): DevicePolicyBundle? = withContext(Dispatchers.IO) {
        try {
            initialPolicyReady.await()
            var alreadyEnabled: DevicePolicyBundle? = null
            val acceptedPair = synchronized(policyStateLock) {
                val current = _currentPolicyFlow.value
                if (current.isLocalVpnFallbackEnabled) {
                    alreadyEnabled = current
                    null
                } else {
                    val newPolicy = current.copy(
                        isLocalVpnFallbackEnabled = true,
                        version = current.version + 1,
                        updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
                    )
                    _currentPolicyFlow.value = newPolicy
                    schedulePolicyPersistenceLocked(newPolicy)
                    enforcementHandler.enqueueApply(newPolicy, current)
                    current to newPolicy
                }
            }
            if (alreadyEnabled != null) return@withContext alreadyEnabled

            val (_, updated) = acceptedPair ?: return@withContext null
            BlackBoxRecorder.recordGate(
                appContext,
                "LOCAL_VPN_FALLBACK_APPROVED",
                isSuccess = true,
                details = "v${updated.version}, supervised=${updated.isSupervised}"
            )
            val myUid = AccountabilityRepository.getInstance(appContext).getCachedUid()
            cloudSyncBridge.syncPolicyToCloudAsync(myUid, updated)
            updated
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error in approveLocalVpnFallbackLocally")
            null
        }
    }

    @VisibleForTesting
    internal fun sanitizeSupervisedSelfPolicy(
        bundle: DevicePolicyBundle,
        current: DevicePolicyBundle
    ): DevicePolicyBundle {
        val result = PolicySupervisorySanitizer.sanitizeSupervisedSelfPolicy(
            bundle = bundle,
            current = current,
            grantStore = guardianGrantStoreProvider()
        )
        _lastBlockedGuardianTargets.value = result.blockedTargetIds
        return result.policy
    }

    private data class SavedPolicyResult(
        val previous: DevicePolicyBundle,
        val updated: DevicePolicyBundle,
        val consumedTargetIds: List<String>
    )

    private fun consumeAuthorizedGuardianGrantsLocked(
        previous: DevicePolicyBundle,
        updated: DevicePolicyBundle
    ): List<String> = PolicySupervisorySanitizer.consumeAuthorizedGuardianGrantsLocked(
        previous = previous,
        updated = updated,
        grantStore = guardianGrantStoreProvider(),
        lockStore = selfControlLockStoreProvider()
    )

    private suspend fun ackConsumedGuardianGrantsRemotely(consumedTargetIds: List<String>) =
        PolicySupervisorySanitizer.ackConsumedGuardianGrantsRemotely(
            unlockRepo = unlockRequestRepositoryProvider(),
            consumedTargetIds = consumedTargetIds
        )

    suspend fun addAppToCurfewWhitelist(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        try {
            initialPolicyReady.await()
            var alreadyWhitelisted = false
            var blockedByPolicy = false
            val saved = synchronized(policyStateLock) {
                val current = _currentPolicyFlow.value
                if (current.customCurfewWhitelistPackages.contains(packageName)) {
                    alreadyWhitelisted = true
                    null
                } else if (CurfewConfig.KNOWN_APP_STORES.contains(packageName) ||
                    CurfewConfig.CURFEW_SEARCH_APPS.contains(packageName) ||
                    current.customBlacklistPackages.contains(packageName)
                ) {
                    null
                } else {
                    val candidate = current.copy(
                        customCurfewWhitelistPackages = current.customCurfewWhitelistPackages + packageName
                    )
                    val effective = if (current.isEffectivelySupervised) {
                        sanitizeSupervisedSelfPolicy(candidate, current)
                    } else {
                        candidate
                    }
                    if (packageName !in effective.customCurfewWhitelistPackages) {
                        blockedByPolicy = true
                        null
                    } else {
                        val newPolicy = effective.copy(
                            version = current.version + 1,
                            updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
                        )
                        val consumedTargetIds = consumeAuthorizedGuardianGrantsLocked(current, newPolicy)
                        _currentPolicyFlow.value = newPolicy
                        SelfControlAccessGateRegistry.isSelfControlAllowedWhenSupervised = newPolicy.isSelfControlAllowed
                        schedulePolicyPersistenceLocked(newPolicy)
                        enforcementHandler.enqueueApply(newPolicy, current)
                        SavedPolicyResult(current, newPolicy, consumedTargetIds)
                    }
                }
            }

            if (alreadyWhitelisted) return@withContext true
            if (saved == null) {
                if (blockedByPolicy) {
                    Timber.tag(TAG).w("Blocked auto-whitelisting app %s in curfew due to supervision/guardian lock policy", packageName)
                } else {
                    Timber.tag(TAG).w("Refusing to add restricted or blacklisted package to curfew whitelist: %s", packageName)
                }
                return@withContext false
            }

            val previous = saved.previous
            val updated = saved.updated
            recordAndHandleSupervisionChange(updated, previous)
            ackConsumedGuardianGrantsRemotely(saved.consumedTargetIds)
            val myUid = AccountabilityRepository.getInstance(appContext).getCachedUid()
            cloudSyncBridge.syncPolicyToCloudAsync(myUid, updated)
            Timber.tag(TAG).i("Auto-whitelisted new Islamic/productive app in curfew: %s", packageName)
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Failed auto-whitelisting app %s in curfew", packageName)
            false
        }
    }

    internal suspend fun awaitEnforcementIdleForTeardown() = enforcementHandler.awaitIdle()

    suspend fun awaitLatestEnforcement() = enforcementHandler.awaitLatestApply()

    @VisibleForTesting
    internal fun shouldExecuteGuardianTeardown(
        cloudPolicy: DevicePolicyBundle,
        lastProcessedRequestedAt: Long
    ): Boolean = Companion.shouldExecuteGuardianTeardown(cloudPolicy, lastProcessedRequestedAt)

    internal suspend fun checkAndExecutePendingGuardianTeardown(cloudPolicy: DevicePolicyBundle): Boolean =
        remoteTeardownHandler.checkAndExecutePendingGuardianTeardown(cloudPolicy)

    internal suspend fun retryPendingGuardianTeardownIfNeeded(): Boolean =
        remoteTeardownHandler.retryPendingGuardianTeardownIfNeeded(_currentPolicyFlow.value)

    suspend fun requestDeviceOwnerDeactivation(hasQr: Boolean): Result<Long> =
        AccountabilityRepository.getInstance(appContext).requestDeviceOwnerDeactivation(hasQr)

    suspend fun cancelDeviceOwnerDeactivation(): Result<Unit> =
        AccountabilityRepository.getInstance(appContext).cancelDeviceOwnerDeactivation()

    suspend fun executeDeviceOwnerTeardown(): Result<Unit> =
        DeviceOwnerTeardownManager.executeTeardown(appContext)

    companion object {
        private const val TAG = "AntiPorn_PolicyRepo"
        const val PREFS_NAME = "hisn_policy_fast_cache"
        const val KEY_CACHED_POLICY_JSON = "cached_policy_json"
        const val KEY_LAST_PROCESSED_REMOTE_RESET_AT = "last_processed_remote_reset_at"
        const val KEY_LAST_PROCESSED_REMOTE_TEARDOWN_AT = "last_processed_remote_teardown_at"
        const val KEY_LAST_PROCESSED_REMOTE_MODE_UNLOCK_AT = "last_processed_remote_mode_unlock_at"

        @VisibleForTesting
        internal fun shouldExecuteGuardianTeardown(
            cloudPolicy: DevicePolicyBundle,
            lastProcessedRequestedAt: Long
        ): Boolean = RemoteTeardownHandler.shouldExecuteGuardianTeardown(cloudPolicy, lastProcessedRequestedAt)

        @Volatile
        private var instance: PolicyRepository? = null

        fun getInstance(context: Context): PolicyRepository {
            val appContext = context.applicationContext ?: context
            return instance ?: synchronized(this) {
                instance ?: (try {
                    org.koin.core.context.GlobalContext.getOrNull()?.get<PolicyRepository>()
                } catch (t: Throwable) {
                    Timber.tag(TAG).d(t, "Koin PolicyRepository lookup unavailable; falling back to direct instance")
                    null
                } ?: PolicyRepository(appContext)).also {
                    instance = it
                }
            }
        }

        @VisibleForTesting
        fun setInstance(repo: PolicyRepository?) {
            instance = repo
        }
    }
}
