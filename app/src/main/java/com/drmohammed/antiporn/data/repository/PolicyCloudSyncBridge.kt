package com.drmohammed.antiporn.data.repository

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.auth.FirebaseAuthCoordinator
import com.drmohammed.antiporn.cloud.fcm.AntiPornFirebaseMessagingService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.LegacyCurfewWhitelistMigrator
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Bridges bidirectional Firestore synchronization, monotonic snapshot reception,
 * and remote guardian policy patching for [PolicyRepository].
 */
internal class PolicyCloudSyncBridge(
    private val appContext: Context,
    private val partnerDao: PartnerDao,
    private val repositoryScope: CoroutineScope,
    private val currentPolicyProvider: () -> DevicePolicyBundle,
    private val remoteTeardownHandler: RemoteTeardownHandler,
    private val onApplyCloudPolicy: (policy: DevicePolicyBundle, forceSovereignOverride: Boolean) -> Boolean,
    private val isCloudSyncEnabledProvider: () -> Boolean = { CloudSyncManager.isCloudSyncEnabled(appContext) },
    private val policyStateLock: Any = Any()
) {
    private data class SnapshotEvent(
        val uid: String,
        val maskedUid: String,
        val gen: Long,
        val data: Map<String, Any>,
        val isFromCache: Boolean,
        val hasPendingWrites: Boolean = false
    )

    private val listenerLock = Any()
    @Volatile
    private var firestoreListener: ListenerRegistration? = null
    @Volatile
    private var pendingAuthSyncJob: kotlinx.coroutines.Job? = null
    private val firestoreSyncMutex = Mutex()
    private val snapshotProcessingMutex = Mutex()
    private val snapshotQueue = kotlinx.coroutines.channels.Channel<SnapshotEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private val listenerGeneration = AtomicLong(0L)

    init {
        repositoryScope.launch {
            for (event in snapshotQueue) {
                snapshotProcessingMutex.withLock {
                    processSnapshotLocked(
                        uid = event.uid,
                        maskedUid = event.maskedUid,
                        gen = event.gen,
                        data = event.data,
                        isFromCache = event.isFromCache,
                        hasPendingWrites = event.hasPendingWrites
                    )
                }
            }
        }
    }

    @Volatile
    private var lastSyncedCloudVersion: Long = 0L

    @Volatile
    private var lastSyncedPolicyUid: String? = null

    @Volatile
    private var lastSyncedPolicyHash: String? = null

    @Volatile
    private var lastAutoResyncKey: String? = null

    @Volatile
    private var lastAutoResyncElapsedMs: Long = 0L

    @Volatile
    private var lastUnchangedLoggedSignature: String? = null

    @Volatile
    private var lastRejectedStaleSignature: String? = null

    @Volatile
    var lastRemotePushFailureWasOffline: Boolean = false
        private set

    fun startFirestoreSync() {
        if (!isCloudSyncEnabledProvider()) {
            Timber.tag(TAG).i("Cloud sync is disabled; aborting startFirestoreSync (pure offline mode)")
            return
        }
        try {
            val auth = FirebaseAuth.getInstance()
            val user = auth.currentUser
            if (user == null) {
                synchronized(listenerLock) {
                    pendingAuthSyncJob?.cancel()
                    val authGen = listenerGeneration.get()
                    pendingAuthSyncJob = repositoryScope.launch {
                        val uid = try {
                            FirebaseAuthCoordinator.ensureSignedInUid(auth)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w("Failed anonymous auth for policy sync, falling back to persistent device UID: ${e.message}")
                            null
                        }
                        if (!isCloudSyncEnabledProvider() || authGen != listenerGeneration.get()) {
                            Timber.tag(TAG).i("Cloud sync disabled or listener generation changed before anonymous auth completed; skipping listener attachment")
                            return@launch
                        }
                        val repo = AccountabilityRepository.getInstance(appContext)
                        if (!uid.isNullOrBlank()) {
                            repo.persistUid(uid)
                            AntiPornFirebaseMessagingService.syncPersistedToken(appContext, uid)
                            attachPolicyListener(uid)
                            ApprovalRepository.getInstance(appContext).startApprovalsSync(uid)
                            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<UnlockRequestSyncBridge>()?.startIfEligible()
                            val partnerRes = repo.syncPartnersFromCloud()
                            if (partnerRes.isFailure) {
                                repo.checkAndSelfHealSupervisionStatus()
                            }
                        } else {
                            Timber.tag(TAG).w("Anonymous auth returned null UID for policy sync, falling back to persistent device UID")
                            val fallbackUid = repo.getCachedUid()
                            attachPolicyListener(fallbackUid)
                            ApprovalRepository.getInstance(appContext).startApprovalsSync(fallbackUid)
                            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<UnlockRequestSyncBridge>()?.startIfEligible()
                            repo.checkAndSelfHealSupervisionStatus()
                        }
                    }
                }
            } else {
                synchronized(listenerLock) {
                    pendingAuthSyncJob?.cancel()
                    pendingAuthSyncJob = null
                }
                AccountabilityRepository.getInstance(appContext).persistUid(user.uid)
                AntiPornFirebaseMessagingService.syncPersistedToken(appContext, user.uid)
                attachPolicyListener(user.uid)
                ApprovalRepository.getInstance(appContext).startApprovalsSync(user.uid)
                org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<UnlockRequestSyncBridge>()?.startIfEligible()
                repositoryScope.launch {
                    val repo = AccountabilityRepository.getInstance(appContext)
                    val partnerRes = repo.syncPartnersFromCloud()
                    if (partnerRes.isFailure) {
                        repo.checkAndSelfHealSupervisionStatus()
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error initiating Firestore sync; continuing with offline local SQLite policy")
        }
    }

    fun stopFirestoreSync() {
        try {
            synchronized(listenerLock) {
                pendingAuthSyncJob?.cancel()
                pendingAuthSyncJob = null
                listenerGeneration.incrementAndGet()
                firestoreListener?.remove()
                firestoreListener = null
            }
            synchronized(policyStateLock) {
                lastUnchangedLoggedSignature = null
                lastRejectedStaleSignature = null
                lastAutoResyncKey = null
                lastAutoResyncElapsedMs = 0L
            }
            lastSyncedCloudVersion = 0L
            lastSyncedPolicyUid = null
            lastSyncedPolicyHash = null
            ApprovalRepository.getInstance(appContext).stopApprovalsSync()
            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<UnlockRequestSyncBridge>()?.stop()
            Timber.tag(TAG).i("Successfully stopped Firestore policy and approval sync listeners")
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error while stopping Firestore sync listeners: ${e.message}")
        }
    }

    private fun attachPolicyListener(uid: String) {
        val gen = synchronized(listenerLock) {
            if (!isCloudSyncEnabledProvider()) {
                Timber.tag(TAG).i("Cloud sync is disabled; aborting attachPolicyListener")
                return
            }
            val nextGen = listenerGeneration.incrementAndGet()
            firestoreListener?.remove()
            firestoreListener = null
            nextGen
        }
        repositoryScope.launch {
            try {
                AccountabilityRepository.getInstance(appContext).updateHeartbeat()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w("Heartbeat error: ${e.message}")
            }
        }
        try {
            val firestore = FirebaseFirestore.getInstance()
            val maskedUid = AiTelemetryReporter.maskIdentifier(uid)
            Timber.tag(TAG).i("[SelfControlDiag] attachPolicyListener: Attaching Firestore listener to /policies/$maskedUid")
            val registration = firestore.collection("policies").document(uid)
                .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                    if (error != null) {
                        Timber.tag(TAG).e("[SelfControlDiag] Firestore Snapshot ERROR on /policies/$maskedUid: ${error.message} (code=${error.code})")
                        return@addSnapshotListener
                    }
                    val validSnapshot = snapshot?.takeIf { it.exists() } ?: return@addSnapshotListener
                    val hasPendingWrites = validSnapshot.metadata.hasPendingWrites()
                    val isFromCache = validSnapshot.metadata.isFromCache
                    if (hasPendingWrites) {
                        Timber.tag(TAG).d(
                            "[SelfControlDiag] Skipping optimistic local snapshot with pending writes on /policies/%s (fromCache=%s)",
                            maskedUid,
                            isFromCache.toString()
                        )
                        return@addSnapshotListener
                    }
                    val data = validSnapshot.data ?: return@addSnapshotListener
                    val queued = snapshotQueue.trySend(
                        SnapshotEvent(
                            uid = uid,
                            maskedUid = maskedUid,
                            gen = gen,
                            data = data,
                            isFromCache = isFromCache,
                            hasPendingWrites = hasPendingWrites
                        )
                    )
                    if (!queued.isSuccess) {
                        Timber.tag(TAG).w("Snapshot queue unavailable; dropping snapshot for $maskedUid (gen=$gen)")
                    }
                }
            synchronized(listenerLock) {
                if (gen != listenerGeneration.get() || !isCloudSyncEnabledProvider()) {
                    registration.remove()
                    return
                }
                firestoreListener = registration
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error attaching Firestore policy listener")
        }
    }

    private fun maybeAutoResyncLocalAhead(
        uid: String,
        maskedUid: String,
        cur: DevicePolicyBundle,
        preservedOfflineLocalFallback: Boolean,
        hasLocalAheadSelfControlEdits: Boolean
    ) {
        val resyncKey = "$uid:${cur.version}:${cur.updatedAt}:$preservedOfflineLocalFallback:$hasLocalAheadSelfControlEdits"
        val nowElapsed = safeElapsedRealtimeMs()
        val shouldThrottleResync = PolicyPayloadHashGuard.shouldThrottleAutoResync(
            resyncKey = resyncKey,
            lastKey = lastAutoResyncKey,
            lastElapsedMs = lastAutoResyncElapsedMs,
            nowElapsedMs = nowElapsed
        )
        if (!shouldThrottleResync) {
            syncPolicyToCloudAsync(uid, cur, autoResyncKey = resyncKey)
        } else {
            Timber.tag(TAG).d("Throttled repeated local-ahead policy resync for $maskedUid")
        }
    }

    private suspend fun processSnapshotLocked(
        uid: String,
        maskedUid: String,
        gen: Long,
        data: Map<String, Any>,
        isFromCache: Boolean = false,
        hasPendingWrites: Boolean = false
    ) {
        try {
            if (hasPendingWrites) {
                Timber.tag(TAG).d(
                    "[SelfControlDiag] Skipping snapshot with pending local writes on /policies/%s (fromCache=%s, gen=%s)",
                    maskedUid,
                    isFromCache.toString(),
                    gen.toString()
                )
                return
            }
            if (gen != listenerGeneration.get() ||
                ProtectionTransitionGuard.isTeardownInProgress ||
                !isCloudSyncEnabledProvider()
            ) {
                Timber.tag(TAG).d("Skipping queued snapshot (gen=%d, current=%d)", gen, listenerGeneration.get())
                return
            }

            val cloudPolicy: DevicePolicyBundle = runCatching { DevicePolicyBundle.fromMap(data) }
                .onFailure { Timber.tag(TAG).w(it, "Malformed cloud policy payload on /policies/%s; skipping", maskedUid) }
                .getOrNull() ?: return
            val hasExplicitSupervisionFields = data.containsKey("isSupervised") || data.containsKey("guardianUid")
            if (remoteTeardownHandler.checkAndExecutePendingGuardianTeardown(cloudPolicy)) {
                return
            }
            if (gen != listenerGeneration.get() ||
                ProtectionTransitionGuard.isTeardownInProgress ||
                !isCloudSyncEnabledProvider()
            ) {
                return
            }

            synchronized(policyStateLock) {
                if (gen != listenerGeneration.get() ||
                    ProtectionTransitionGuard.isTeardownInProgress ||
                    !isCloudSyncEnabledProvider()
                ) {
                    return@synchronized
                }
                val cur = currentPolicyProvider()
                // Preserve offline 1-tap local VPN fallback approval until cloud reflects a newer/equal version
                val preservedOfflineLocalFallback = cur.isLocalVpnFallbackEnabled &&
                    !cloudPolicy.isLocalVpnFallbackEnabled &&
                    cloudPolicy.version < cur.version
                val candidateCloudPolicy: DevicePolicyBundle = if (preservedOfflineLocalFallback) {
                    cloudPolicy.copy(isLocalVpnFallbackEnabled = true)
                } else {
                    cloudPolicy
                }
                val isCloudEffectivelySupervised = candidateCloudPolicy.isEffectivelySupervised
                val isFromGuardian = isCloudEffectivelySupervised
                val migratedExemptPackages = LegacyCurfewWhitelistMigrator.getPendingMigratedExemptPackages(
                    appContext,
                    candidateCloudPolicy.version
                )
                val supervisoryChanged = isFromGuardian && hasSupervisoryDiff(candidateCloudPolicy, cur, migratedExemptPackages)
                val statusChanged = candidateCloudPolicy.breakoutStatus != cur.breakoutStatus ||
                    candidateCloudPolicy.deactivationStatus != cur.deactivationStatus
                val supervisionChanged = cur.isEffectivelySupervised != isCloudEffectivelySupervised
                val isServerVerifiedRevocation = !isFromCache &&
                    hasExplicitSupervisionFields &&
                    cur.isEffectivelySupervised &&
                    !isCloudEffectivelySupervised
                val isCachedRevocation = isFromCache && cur.isEffectivelySupervised && !isCloudEffectivelySupervised
                val isServerVerifiedStatusChange = !isFromCache && cur.isEffectivelySupervised && statusChanged
                val isTimeNewer: Boolean = candidateCloudPolicy.updatedAt > cur.updatedAt
                val isVersionNewer: Boolean = candidateCloudPolicy.version > cur.version

                val maskedGuardianUid = AiTelemetryReporter.maskIdentifier(candidateCloudPolicy.guardianUid)
                Timber.tag(TAG).i(
                    "[SelfControlDiag] Cloud policy received on ward /policies/%s: cloudPolicy(v%d, supervised=%b, allowed=%b, guardian='%s', fromCache=%b) vs local(v%d, supervised=%b, allowed=%b), isVersionNewer=%b, isTimeNewer=%b, supervisoryChanged=%b, statusChanged=%b, serverRevocation=%b",
                    maskedUid,
                    candidateCloudPolicy.version,
                    candidateCloudPolicy.isSupervised,
                    candidateCloudPolicy.isSelfControlAllowed,
                    maskedGuardianUid,
                    isFromCache,
                    cur.version,
                    cur.isSupervised,
                    cur.isSelfControlAllowed,
                    isVersionNewer,
                    isTimeNewer,
                    supervisoryChanged,
                    statusChanged,
                    isServerVerifiedRevocation
                )

                val isUnchanged = !(isVersionNewer || isTimeNewer || supervisoryChanged || statusChanged || supervisionChanged)
                val hasLocalAheadSelfControlEdits = PolicySupervisoryDiffHelper.hasLocalAheadSelfControlEdits(
                    candidateCloudPolicy = candidateCloudPolicy,
                    cur = cur,
                    isFromGuardian = isFromGuardian
                )
                val isMonotonicStale = candidateCloudPolicy.version < cur.version ||
                    (candidateCloudPolicy.version == cur.version && candidateCloudPolicy.updatedAt < cur.updatedAt)
                val isCachedStaleChange = isFromCache && isMonotonicStale
                val shouldEarlyRejectStale = isCachedRevocation || isCachedStaleChange || (
                    !isFromGuardian &&
                        !isServerVerifiedRevocation &&
                        !supervisoryChanged &&
                        !(cur.isEffectivelySupervised && isServerVerifiedStatusChange) &&
                        isMonotonicStale
                    )
                if (shouldEarlyRejectStale) {
                    if (preservedOfflineLocalFallback) {
                        maybeAutoResyncLocalAhead(
                            uid = uid,
                            maskedUid = maskedUid,
                            cur = cur,
                            preservedOfflineLocalFallback = true,
                            hasLocalAheadSelfControlEdits = false
                        )
                    }
                    lastUnchangedLoggedSignature = null
                    val semanticFp = PolicySnapshotFingerprintHelper.semanticFingerprint(candidateCloudPolicy)
                    val staleSig = "$uid:${candidateCloudPolicy.version}@${candidateCloudPolicy.updatedAt}:$semanticFp:${cur.version}@${cur.updatedAt}"
                    if (lastRejectedStaleSignature != staleSig) {
                        lastRejectedStaleSignature = staleSig
                        BlackBoxRecorder.recordCloudSync(
                            appContext,
                            "POLICY_RECEIVED",
                            isSuccess = true,
                            details = "uid=$maskedUid, v${candidateCloudPolicy.version}, isSupervised=${candidateCloudPolicy.isSupervised}, curfew=${candidateCloudPolicy.isCurfewEnabled}(${candidateCloudPolicy.curfewStartHour}:${candidateCloudPolicy.curfewStartMinute}), isVersionNewer=$isVersionNewer, isTimeNewer=$isTimeNewer, wlCount=${candidateCloudPolicy.customCurfewWhitelistPackages.size}, vpnBypassCount=${candidateCloudPolicy.curfewVpnBypassPackages.size}"
                        )
                        BlackBoxRecorder.recordCloudSync(
                            appContext,
                            "POLICY_REJECTED_STALE",
                            isSuccess = false,
                            error = when {
                                isCachedRevocation -> "Cached revocation deferred pending server confirmation: incoming v${candidateCloudPolicy.version}@${candidateCloudPolicy.updatedAt} vs current v${cur.version}@${cur.updatedAt}"
                                isCachedStaleChange -> "Cached stale policy rejected: incoming v${candidateCloudPolicy.version}@${candidateCloudPolicy.updatedAt} < current v${cur.version}@${cur.updatedAt}"
                                else -> "Monotonic guard reject: incoming v${candidateCloudPolicy.version}@${candidateCloudPolicy.updatedAt} < current v${cur.version}@${cur.updatedAt}"
                            }
                        )
                    } else {
                        Timber.tag(TAG).d(
                            "Suppressed duplicate stale policy rejection log for v%d@%d (current v%d@%d)",
                            candidateCloudPolicy.version,
                            candidateCloudPolicy.updatedAt,
                            cur.version,
                            cur.updatedAt
                        )
                    }
                    return@synchronized
                }
                if (isUnchanged) {
                    if (preservedOfflineLocalFallback || hasLocalAheadSelfControlEdits) {
                        maybeAutoResyncLocalAhead(
                            uid = uid,
                            maskedUid = maskedUid,
                            cur = cur,
                            preservedOfflineLocalFallback = preservedOfflineLocalFallback,
                            hasLocalAheadSelfControlEdits = hasLocalAheadSelfControlEdits
                        )
                    }
                    val semanticFp = PolicySnapshotFingerprintHelper.semanticFingerprint(candidateCloudPolicy)
                    val sig = "${candidateCloudPolicy.version}:${candidateCloudPolicy.updatedAt}:$semanticFp:${cur.version}"
                    if (lastUnchangedLoggedSignature == sig) {
                        return@synchronized
                    }
                    lastUnchangedLoggedSignature = sig
                } else {
                    lastRejectedStaleSignature = null
                    lastUnchangedLoggedSignature = null
                    lastAutoResyncKey = null
                    lastAutoResyncElapsedMs = 0L
                }

                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "POLICY_RECEIVED",
                    isSuccess = true,
                    details = "uid=$maskedUid, v${candidateCloudPolicy.version}, isSupervised=${candidateCloudPolicy.isSupervised}, curfew=${candidateCloudPolicy.isCurfewEnabled}(${candidateCloudPolicy.curfewStartHour}:${candidateCloudPolicy.curfewStartMinute}), isVersionNewer=$isVersionNewer, isTimeNewer=$isTimeNewer, wlCount=${candidateCloudPolicy.customCurfewWhitelistPackages.size}, vpnBypassCount=${candidateCloudPolicy.curfewVpnBypassPackages.size}"
                )

                if (isUnchanged) {
                    return@synchronized
                }

                val isTransitionToSupervised = !cur.isSupervised && candidateCloudPolicy.isSupervised
                val cloudFieldPresence = CloudFieldPresence(
                    hasCurfewWhitelist = data.containsKey("customCurfewWhitelistPackages"),
                    hasCurfewVpnBypass = data.containsKey("curfewVpnBypassPackages"),
                    hasCurfewAppMode = data.containsKey("curfewAppMode"),
                    hasCurfewBlacklist = data.containsKey("customCurfewBlacklistPackages"),
                    hasFortressesConfig = data.containsKey("fortressesConfig"),
                    hasCurfewSchedule = data.containsKey("isCurfewEnabled"),
                    hasAppTimerConfig = data.containsKey("appTimerConfig"),
                    hasAppScheduleConfig = data.containsKey("appScheduleConfig")
                )
                val effectiveCloudPolicy = reconcileTransitionRules(
                    current = cur,
                    cloudPolicy = candidateCloudPolicy,
                    isTransitionToSupervised = isTransitionToSupervised,
                    cloudFieldPresence = cloudFieldPresence
                )
                val preservation = preserveWardSelfEditableFieldsOnEqualVersion(
                    current = cur,
                    effectiveCloudPolicy = effectiveCloudPolicy,
                    candidateCloudVersion = candidateCloudPolicy.version,
                    isFromGuardian = isFromGuardian,
                    migratedExemptPackages = migratedExemptPackages
                )
                val protectedPolicy = preservation.policy
                if (preservation.preservedCustomFortresses) {
                    BlackBoxRecorder.recordCloudSync(
                        appContext,
                        "FORTRESS_PRESERVED_ON_EQUAL_VERSION_SYNC",
                        isSuccess = true,
                        details = "cloudV=${candidateCloudPolicy.version}, localV=${cur.version}, preservedCustoms=${cur.fortressesConfig.getCustomFortresses().size}"
                    )
                }
                if (preservation.preservedCurfewLists) {
                    BlackBoxRecorder.recordCloudSync(
                        appContext,
                        "CURFEW_LISTS_PRESERVED_ON_EQUAL_VERSION_SYNC",
                        isSuccess = true,
                        details = "cloudV=${candidateCloudPolicy.version}, localV=${cur.version}, wlCount=${protectedPolicy.customCurfewWhitelistPackages.size}, vpnBypassCount=${protectedPolicy.curfewVpnBypassPackages.size}"
                    )
                }
                val forceOverride = isServerVerifiedRevocation ||
                    (isFromGuardian && (supervisoryChanged || isServerVerifiedStatusChange || supervisionChanged))
                val nextOverrideVersion = maxOf(
                    candidateCloudPolicy.version,
                    AccountabilityRepository.saturatingNext(cur.version)
                )
                val nextOverrideUpdatedAt = maxOf(
                    candidateCloudPolicy.updatedAt,
                    AccountabilityRepository.saturatingNext(cur.updatedAt)
                )
                val enforced = if (isServerVerifiedRevocation) {
                    AccountabilityRepository.buildLocalPreservingUnsupervisedPolicy(
                        localPolicy = cur,
                        nextVersion = nextOverrideVersion,
                        now = nextOverrideUpdatedAt,
                        breakoutStatus = candidateCloudPolicy.breakoutStatus?.takeIf {
                            it == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                        }
                    )
                } else if (isServerVerifiedStatusChange && isMonotonicStale && !supervisionChanged) {
                    // Merge only status fields on lower-version server updates so newer local settings are preserved
                    cur.copy(
                        breakoutStatus = candidateCloudPolicy.breakoutStatus,
                        breakoutRequestedAt = candidateCloudPolicy.breakoutRequestedAt,
                        breakoutUnlockAt = candidateCloudPolicy.breakoutUnlockAt,
                        deactivationStatus = candidateCloudPolicy.deactivationStatus,
                        deactivationRequestedAt = candidateCloudPolicy.deactivationRequestedAt,
                        deactivationUnlockAt = candidateCloudPolicy.deactivationUnlockAt,
                        deactivationHasQr = candidateCloudPolicy.deactivationHasQr,
                        version = nextOverrideVersion,
                        updatedAt = nextOverrideUpdatedAt
                    )
                } else if (forceOverride) {
                    protectedPolicy.copy(
                        version = maxOf(protectedPolicy.version, AccountabilityRepository.saturatingNext(cur.version)),
                        updatedAt = maxOf(protectedPolicy.updatedAt, AccountabilityRepository.saturatingNext(cur.updatedAt))
                    )
                } else {
                    protectedPolicy
                }

                Timber.tag(TAG).i(
                    "[SelfControlDiag] Sovereign cloud policy ACCEPTED! Enforcing update on device... (v%d, isSupervised=%b, isSelfControlAllowed=%b, forceOverride=%b, serverRevocation=%b)",
                    enforced.version,
                    enforced.isSupervised,
                    enforced.isSelfControlAllowed,
                    forceOverride,
                    isServerVerifiedRevocation
                )
                val adopted = onApplyCloudPolicy(enforced, forceOverride)
                val adoptedPolicy = currentPolicyProvider()
                if (adopted) {
                    val semanticFp = PolicySnapshotFingerprintHelper.semanticFingerprint(candidateCloudPolicy)
                    lastUnchangedLoggedSignature =
                        "${candidateCloudPolicy.version}:${candidateCloudPolicy.updatedAt}:$semanticFp:${adoptedPolicy.version}"
                }
                if (adopted && enforced.fortressesConfig != cur.fortressesConfig) {
                    BlackBoxRecorder.recordCloudSync(
                        appContext,
                        "FORTRESS_CONFIG_UPDATED_FROM_CLOUD",
                        isSuccess = true,
                        details = "cloudV=${candidateCloudPolicy.version}, localV=${cur.version}, customCount=${enforced.fortressesConfig.getCustomFortresses().size}"
                    )
                }
                if (adopted &&
                    adoptedPolicy.version == enforced.version &&
                    adoptedPolicy.isSupervised &&
                    !adoptedPolicy.guardianUid.isNullOrBlank()
                ) {
                    saveDetectedGuardianPartner(adoptedPolicy, maskedGuardianUid)
                }

                if (adopted && isFromGuardian) {
                    acknowledgeCloudPolicyAsync(
                        uid = uid,
                        maskedUid = maskedUid,
                        cloudPolicy = candidateCloudPolicy,
                        enforcedPolicy = enforced,
                        isTransitionToSupervised = isTransitionToSupervised,
                        wasReconciled = protectedPolicy != candidateCloudPolicy || preservedOfflineLocalFallback,
                        preservedAiTuning = preservation.preservedAiTuning
                    )
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "Error handling policy update from cloud")
        }
    }

    private fun hasSupervisoryDiff(
        cloudPolicy: DevicePolicyBundle,
        current: DevicePolicyBundle,
        migratedExemptPackages: Set<String> = emptySet()
    ): Boolean = PolicySupervisoryDiffHelper.hasSupervisoryDiff(cloudPolicy, current, migratedExemptPackages)

    private fun saveDetectedGuardianPartner(adoptedPolicy: DevicePolicyBundle, maskedGuardianUid: String) {
        val guardianUid = adoptedPolicy.guardianUid ?: return
        Timber.tag(TAG).i(
            "Guardian detected from cloud snapshot: ${AiTelemetryReporter.maskIdentifier(adoptedPolicy.guardianName)} ($maskedGuardianUid)"
        )
        partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_GUARDIAN)
            .filter { it.id != guardianUid }
            .forEach { partnerDao.deletePartnerByIdAndRoleBlocking(it.id, PartnerEntity.ROLE_GUARDIAN) }
        val existingGuardian = partnerDao.getPartnerByIdAndRoleBlocking(guardianUid, PartnerEntity.ROLE_GUARDIAN)
        val now = TrustedTimeProvider.currentTimeMillis(appContext)
        val displayName = existingGuardian?.displayName?.takeIf { it.isNotBlank() }
            ?: adoptedPolicy.guardianName?.takeIf { it.isNotBlank() }
            ?: runCatching { appContext.getString(R.string.guardian_default_name) }.getOrDefault("Guardian")
        val partner = PartnerEntity(
            id = guardianUid,
            pairingCode = AccountabilityRepository.CODE_LOCKED,
            displayName = displayName,
            role = PartnerEntity.ROLE_GUARDIAN,
            status = PartnerEntity.STATUS_ACTIVE,
            createdAt = existingGuardian?.createdAt ?: now,
            lastSyncAt = now
        )
        partnerDao.savePartnerBlocking(partner)
    }

    private fun acknowledgeCloudPolicyAsync(
        uid: String,
        maskedUid: String,
        cloudPolicy: DevicePolicyBundle,
        enforcedPolicy: DevicePolicyBundle,
        isTransitionToSupervised: Boolean,
        wasReconciled: Boolean,
        preservedAiTuning: Boolean = false
    ) {
        repositoryScope.launch {
            try {
                FirebaseFirestore.getInstance().collection("policies").document(uid).update(
                    mapOf(
                        "acknowledgedVersion" to cloudPolicy.version,
                        "lastAcknowledgedAt" to TrustedTimeProvider.currentTimeMillis(appContext)
                    )
                ).await()
                Timber.tag(TAG).i("[SelfControlDiag] Acknowledged policy v${cloudPolicy.version} back to Firestore /policies/$maskedUid")
                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "POLICY_ACKNOWLEDGED",
                    isSuccess = true,
                    details = "acknowledgedVersion=${cloudPolicy.version} on /policies/$maskedUid"
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w("Failed writing policy acknowledgment: ${e.message}")
            }
            val canSyncReconciledToCloud = !enforcedPolicy.isSupervised ||
                (enforcedPolicy.isSelfControlAllowed && (
                    enforcedPolicy.selfControlCurfewAllowed ||
                    enforcedPolicy.selfControlAppsAllowed ||
                    enforcedPolicy.selfControlFortressesAllowed ||
                    preservedAiTuning
                )) ||
                isTransitionToSupervised
            if (wasReconciled && canSyncReconciledToCloud) {
                try {
                    syncPolicyToCloudAsync(uid, enforcedPolicy)
                } catch (syncEx: Exception) {
                    if (syncEx is CancellationException) throw syncEx
                    val reason = if (isTransitionToSupervised) "Initial transition" else "Reconciled"
                    Timber.tag(TAG).w(syncEx, "%s cloud policy sync deferred: %s", reason, syncEx.message)
                }
            }
        }
    }

    suspend fun pushPolicyToWard(wardUid: String, bundle: DevicePolicyBundle): Boolean =
        pushPolicyToWardWithResult(wardUid, bundle) != null

    private suspend fun pushPolicyToWardWithResult(wardUid: String, bundle: DevicePolicyBundle): DevicePolicyBundle? {
        lastRemotePushFailureWasOffline = false
        if (wardUid.isBlank()) {
            Timber.tag(TAG).e("Refusing pushPolicyToWard: wardUid is blank")
            return null
        }
        if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
            lastRemotePushFailureWasOffline = true
            Timber.tag(TAG).w("Aborting pushPolicyToWard immediately: guardian device is offline (no ghost write)")
            return null
        }
        val maskedWardUid = AiTelemetryReporter.maskIdentifier(wardUid)
        val firestore = FirebaseFirestore.getInstance()
        val snap = try {
            withTimeout(REMOTE_SERVER_READ_TIMEOUT_MS) {
                firestore.collection("policies").document(wardUid).get(Source.SERVER).await()
            }
        } catch (e: TimeoutCancellationException) {
            lastRemotePushFailureWasOffline = true
            Timber.tag(TAG).w(e, "Timed out reading cloud policy version from server for wardUid=$maskedWardUid; aborting push before write")
            return null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            lastRemotePushFailureWasOffline = isOfflinePushFailure(e, NetworkConnectivityMonitor.isOnlineNow(appContext))
            Timber.tag(TAG).w(e, "Failed reading current cloud policy version from server for wardUid=$maskedWardUid; aborting push")
            return null
        }
        val cloudVersion = snap?.getLong("version") ?: 0L
        val cloudSchemaVersion = snap?.getLong("screenAiSchemaVersion")?.toInt() ?: 0
        val targetVersion = if (bundle.version > cloudVersion) bundle.version else cloudVersion + 1L
        val policyToPush = bundle.copy(
            screenAiSchemaVersion = maxOf(
                bundle.screenAiSchemaVersion,
                cloudSchemaVersion,
                DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            ),
            version = targetVersion,
            updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
        )
        Timber.tag(TAG).i("[SelfControlDiag] pushPolicyToWard: writing to Firestore /policies/$maskedWardUid: isSelfControlAllowed=${policyToPush.isSelfControlAllowed}, version=$targetVersion")
        BlackBoxRecorder.recordCloudSync(
            appContext,
            "PUSH_TO_WARD_INITIATED",
            isSuccess = true,
            details = "wardUid=$maskedWardUid, version=$targetVersion, cloudVersion=$cloudVersion, curfew=${policyToPush.isCurfewEnabled}(${policyToPush.curfewStartHour}:${policyToPush.curfewStartMinute})"
        )
        return try {
            withTimeout(REMOTE_SERVER_WRITE_TIMEOUT_MS) {
                firestore.collection("policies").document(wardUid)
                    .set(policyToPush.toMap(), SetOptions.merge())
                    .await()
            }
            lastRemotePushFailureWasOffline = false
            Timber.tag(TAG).i("[SelfControlDiag] pushPolicyToWard SUCCESS for wardUid=$maskedWardUid (isSelfControlAllowed=${policyToPush.isSelfControlAllowed}, v$targetVersion)")
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "PUSH_TO_WARD_SUCCESS",
                isSuccess = true,
                details = "wardUid=$maskedWardUid, version=$targetVersion"
            )
            policyToPush
        } catch (e: TimeoutCancellationException) {
            // Firestore SDK keeps the write queued after coroutine timeout; do not misreport as unsent offline abort.
            lastRemotePushFailureWasOffline = false
            Timber.tag(TAG).e(e, "[SelfControlDiag] pushPolicyToWard TIMED OUT mid-flight for wardUid=$maskedWardUid (v$targetVersion); pending write may still sync later")
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "PUSH_TO_WARD_TIMEOUT",
                isSuccess = false,
                error = "write_timeout",
                details = "wardUid=$maskedWardUid, version=$targetVersion"
            )
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            lastRemotePushFailureWasOffline = isOfflinePushFailure(e, NetworkConnectivityMonitor.isOnlineNow(appContext))
            Timber.tag(TAG).e(e, "[SelfControlDiag] pushPolicyToWard FAILED for wardUid=$maskedWardUid: ${e.message}")
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "PUSH_TO_WARD_FAILED",
                isSuccess = false,
                error = e.message,
                details = "wardUid=$maskedWardUid, version=$targetVersion"
            )
            null
        }
    }

    suspend fun mergeAndPushRemotePolicyPatch(
        wardUid: String,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?,
        requireRemotePolicy: Boolean = false,
        transform: (DevicePolicyBundle) -> DevicePolicyBundle
    ): DevicePolicyBundle? {
        lastRemotePushFailureWasOffline = false
        if (wardUid.isBlank()) {
            Timber.tag(TAG).e("Refusing remote policy patch push: wardUid is blank")
            return null
        }
        if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
            lastRemotePushFailureWasOffline = true
            Timber.tag(TAG).w("Aborting mergeAndPushRemotePolicyPatch immediately: guardian device is offline (no ghost write)")
            return null
        }
        val snap = try {
            withTimeout(REMOTE_SERVER_READ_TIMEOUT_MS) {
                FirebaseFirestore.getInstance()
                    .collection("policies")
                    .document(wardUid)
                    .get(Source.SERVER)
                    .await()
            }
        } catch (e: TimeoutCancellationException) {
            lastRemotePushFailureWasOffline = true
            Timber.tag(TAG).w(e, "Timed out fetching latest cloud policy from server before remote patch push; aborting before write")
            return null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            lastRemotePushFailureWasOffline = isOfflinePushFailure(e, NetworkConnectivityMonitor.isOnlineNow(appContext))
            Timber.tag(TAG).w(e, "Failed fetching latest cloud policy from server before remote patch push; aborting before write")
            return null
        }
        val data = snap?.data
        val latestCloudPolicy = if (snap != null && snap.exists() && data != null) {
            try {
                DevicePolicyBundle.fromMap(data)
            } catch (e: Exception) {
                lastRemotePushFailureWasOffline = false
                Timber.tag(TAG).e(e, "Failed deserializing latest cloud policy before remote patch push")
                return null
            }
        } else {
            null
        }
        if (shouldAbortRemotePolicyPatch(latestCloudPolicy, fallbackPolicy, requireRemotePolicy)) {
            Timber.tag(TAG).e(
                "Aborting remote patch push: latest cloud doc unavailable (requireRemotePolicy=%b, fallbackSupervised=%b)",
                requireRemotePolicy,
                fallbackPolicy.isSupervised
            )
            return null
        }
        val basePolicy = latestCloudPolicy ?: fallbackPolicy
        val transformedPolicy = transform(basePolicy)
        if (requireRemotePolicy && transformedPolicy == basePolicy) {
            Timber.tag(TAG).d(
                "Skipping no-op remote policy patch push for wardUid=%s",
                AiTelemetryReporter.maskIdentifier(wardUid)
            )
            return basePolicy
        }
        val resolvedGuardianUid = basePolicy.guardianUid?.takeIf { it.isNotBlank() }
            ?: fallbackPolicy.guardianUid?.takeIf { it.isNotBlank() }
            ?: guardianUidFallback?.takeIf { it.isNotBlank() }
        val resolvedGuardianName = basePolicy.guardianName?.takeIf { it.isNotBlank() }
            ?: fallbackPolicy.guardianName?.takeIf { it.isNotBlank() }
            ?: guardianNameFallback?.takeIf { it.isNotBlank() }
        val updatedPolicy = transformedPolicy.copy(
            screenAiSchemaVersion = maxOf(
                basePolicy.screenAiSchemaVersion,
                transformedPolicy.screenAiSchemaVersion,
                DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
            ),
            isSupervised = true,
            guardianUid = resolvedGuardianUid,
            guardianName = resolvedGuardianName,
            guardianPolicySnapshot = null,
            lastSelfModifiedAt = null
        )
        return pushPolicyToWardWithResult(wardUid, updatedPolicy)
    }

    /**
     * Atomically merges modified AI settings into the latest server policy document inside a
     * Firestore transaction. Performs zero UI side effects inside the retriable block, detects
     * same-field conflicts without overwriting, and preserves unknown fields and future schema
     * versions (>= 3).
     */
    suspend fun mergeAndPushRemoteAiPolicyPatch(
        request: RemoteAiPolicyPatchRequest,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?
    ): AiPolicyMergeOutcome = PolicyCloudAiPatchHandler.mergeAndPushRemoteAiPolicyPatch(
        appContext = appContext,
        request = request,
        fallbackPolicy = fallbackPolicy,
        guardianUidFallback = guardianUidFallback,
        guardianNameFallback = guardianNameFallback,
        isOfflinePushFailure = ::isOfflinePushFailure,
        setLastRemotePushFailureWasOffline = { lastRemotePushFailureWasOffline = it }
    )

    internal fun currentListenerGeneration(): Long = listenerGeneration.get()

    internal fun isOfflinePushFailure(e: Exception, isOnline: Boolean): Boolean {
        val code = (e as? FirebaseFirestoreException)?.code
        return !isOnline ||
            code == FirebaseFirestoreException.Code.UNAVAILABLE ||
            code == FirebaseFirestoreException.Code.DEADLINE_EXCEEDED
    }

    internal fun advanceListenerGenerationForTesting(): Long = listenerGeneration.incrementAndGet()

    internal suspend fun processSnapshotForTesting(
        uid: String,
        gen: Long,
        data: Map<String, Any>,
        isFromCache: Boolean = false,
        hasPendingWrites: Boolean = false
    ) {
        snapshotProcessingMutex.withLock {
            processSnapshotLocked(
                uid = uid,
                maskedUid = AiTelemetryReporter.maskIdentifier(uid),
                gen = gen,
                data = data,
                isFromCache = isFromCache,
                hasPendingWrites = hasPendingWrites
            )
        }
    }

    fun syncPolicyToCloudAsync(
        uid: String,
        bundle: DevicePolicyBundle,
        autoResyncKey: String? = null
    ): kotlinx.coroutines.Job? {
        if (uid.isBlank()) return null
        if (!isCloudSyncEnabledProvider()) {
            Timber.tag(TAG).d("Cloud sync is disabled; skipping syncPolicyToCloudAsync (offline mode)")
            return null
        }
        val syncGen = listenerGeneration.get()
        val maskedUid = AiTelemetryReporter.maskIdentifier(uid)
        val payloadMap = bundle.toMap()
        val payloadHash = computePolicyPayloadHash(uid, payloadMap)
        return repositoryScope.launch {
            firestoreSyncMutex.withLock {
                try {
                    if (!isCloudSyncEnabledProvider() || listenerGeneration.get() != syncGen) {
                        Timber.tag(TAG).d("Skipping policy cloud sync: sync stopped or disabled before write ($maskedUid)")
                        return@withLock
                    }
                    if (lastSyncedPolicyUid != null && lastSyncedPolicyUid != uid) {
                        lastSyncedCloudVersion = 0L
                        lastSyncedPolicyHash = null
                    }
                    if (shouldSkipPolicyUpload(
                            uid = uid,
                            version = bundle.version,
                            payloadHash = payloadHash,
                            lastUid = lastSyncedPolicyUid,
                            lastVersion = lastSyncedCloudVersion,
                            lastHash = lastSyncedPolicyHash
                        )
                    ) {
                        if (autoResyncKey != null) {
                            lastAutoResyncKey = autoResyncKey
                            lastAutoResyncElapsedMs = safeElapsedRealtimeMs()
                        }
                        Timber.tag(TAG).d("Skipping redundant cloud sync for identical policy v${bundle.version} ($maskedUid)")
                        return@withLock
                    }
                    if (bundle.version >= lastSyncedCloudVersion) {
                        FirebaseFirestore.getInstance().collection("policies").document(uid)
                            .set(payloadMap, SetOptions.merge())
                            .await()
                        if (isCloudSyncEnabledProvider() && listenerGeneration.get() == syncGen) {
                            lastSyncedCloudVersion = bundle.version
                            lastSyncedPolicyUid = uid
                            lastSyncedPolicyHash = payloadHash
                            if (autoResyncKey != null) {
                                lastAutoResyncKey = autoResyncKey
                                lastAutoResyncElapsedMs = safeElapsedRealtimeMs()
                            }
                        }
                        Timber.tag(TAG).i("Successfully synced policy v${bundle.version} to cloud ($maskedUid)")
                    } else {
                        Timber.tag(TAG).d("Skipping cloud sync for stale policy v${bundle.version} (already at v$lastSyncedCloudVersion)")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (autoResyncKey != null && lastAutoResyncKey == autoResyncKey) {
                        lastAutoResyncKey = null
                        lastAutoResyncElapsedMs = 0L
                    }
                    Timber.tag(TAG).w("Policy cloud sync deferred (offline or error): ${e.message}")
                }
            }
        }
    }

    internal data class CloudFieldPresence(
        val hasCurfewWhitelist: Boolean = true,
        val hasCurfewVpnBypass: Boolean = true,
        val hasCurfewAppMode: Boolean = true,
        val hasCurfewBlacklist: Boolean = true,
        val hasFortressesConfig: Boolean = true,
        val hasCurfewSchedule: Boolean = true,
        val hasAppTimerConfig: Boolean = true,
        val hasAppScheduleConfig: Boolean = true
    )

    internal data class EqualVersionPreservationResult(
        val policy: DevicePolicyBundle,
        val preservedCustomFortresses: Boolean,
        val preservedCurfewLists: Boolean,
        val preservedAppTimers: Boolean = false,
        val preservedAppSchedules: Boolean = false,
        val preservedAiTuning: Boolean = false
    )

    companion object {
        private const val TAG = "AntiPorn_PolicyRepo"
        private const val REMOTE_SERVER_READ_TIMEOUT_MS = 10_000L
        private const val REMOTE_SERVER_WRITE_TIMEOUT_MS = 12_000L

        internal fun isAiTuningSupervisoryDiff(
            cloudPolicy: DevicePolicyBundle,
            current: DevicePolicyBundle
        ): Boolean = PolicySupervisoryDiffHelper.isAiTuningSupervisoryDiff(cloudPolicy, current)

        internal fun buildRemoteAiPatchMap(
            request: RemoteAiPolicyPatchRequest,
            finalPolicy: DevicePolicyBundle,
            rawCloudSchemaVersion: Int,
            resolvedGuardianUid: String?,
            resolvedGuardianName: String?
        ): MutableMap<String, Any?> = PolicyCloudAiPatchHandler.buildRemoteAiPatchMap(
            request = request,
            finalPolicy = finalPolicy,
            rawCloudSchemaVersion = rawCloudSchemaVersion,
            resolvedGuardianUid = resolvedGuardianUid,
            resolvedGuardianName = resolvedGuardianName
        )

        @androidx.annotation.VisibleForTesting
        internal fun shouldAbortRemotePolicyPatch(
            latestCloudPolicy: DevicePolicyBundle?,
            fallbackPolicy: DevicePolicyBundle,
            requireRemotePolicy: Boolean
        ): Boolean = latestCloudPolicy == null && (requireRemotePolicy || !fallbackPolicy.isSupervised)

        @androidx.annotation.VisibleForTesting
        internal fun shouldSkipPolicyUpload(
            uid: String,
            version: Long,
            payloadHash: String,
            lastUid: String?,
            lastVersion: Long,
            lastHash: String?
        ): Boolean = PolicyPayloadHashGuard.shouldSkipPolicyUpload(
            uid = uid,
            version = version,
            payloadHash = payloadHash,
            lastUid = lastUid,
            lastVersion = lastVersion,
            lastHash = lastHash
        )

        @androidx.annotation.VisibleForTesting
        internal fun computePolicyPayloadHash(uid: String, payload: Map<String, Any?>): String =
            PolicyPayloadHashGuard.computePolicyPayloadHash(uid, payload)

        @androidx.annotation.VisibleForTesting
        internal fun reconcileTransitionRules(
            current: DevicePolicyBundle,
            cloudPolicy: DevicePolicyBundle,
            isTransitionToSupervised: Boolean,
            cloudFieldPresence: CloudFieldPresence = CloudFieldPresence()
        ): DevicePolicyBundle = PolicyCloudReconciler.reconcileTransitionRules(
            current = current,
            cloudPolicy = cloudPolicy,
            isTransitionToSupervised = isTransitionToSupervised,
            cloudFieldPresence = cloudFieldPresence
        )

        @androidx.annotation.VisibleForTesting
        internal fun preserveWardSelfEditableFieldsOnEqualVersion(
            current: DevicePolicyBundle,
            effectiveCloudPolicy: DevicePolicyBundle,
            candidateCloudVersion: Long,
            isFromGuardian: Boolean,
            migratedExemptPackages: Set<String> = emptySet()
        ): EqualVersionPreservationResult = PolicyCloudReconciler.preserveWardSelfEditableFieldsOnEqualVersion(
            current = current,
            effectiveCloudPolicy = effectiveCloudPolicy,
            candidateCloudVersion = candidateCloudVersion,
            isFromGuardian = isFromGuardian,
            migratedExemptPackages = migratedExemptPackages
        )
    }
}
