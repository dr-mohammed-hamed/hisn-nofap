package com.drmohammed.antiporn.data.repository

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.auth.FirebaseAuthCoordinator
import com.drmohammed.antiporn.cloud.fcm.AntiPornFirebaseMessagingService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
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
    private val listenerLock = Any()
    @Volatile
    private var firestoreListener: ListenerRegistration? = null
    @Volatile
    private var pendingAuthSyncJob: kotlinx.coroutines.Job? = null
    private val firestoreSyncMutex = Mutex()
    private val snapshotProcessingMutex = Mutex()
    private val listenerGeneration = AtomicLong(0L)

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
            lastUnchangedLoggedSignature = null
            lastSyncedCloudVersion = 0L
            lastSyncedPolicyUid = null
            lastSyncedPolicyHash = null
            lastAutoResyncKey = null
            lastAutoResyncElapsedMs = 0L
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
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Timber.tag(TAG).e("[SelfControlDiag] Firestore Snapshot ERROR on /policies/$maskedUid: ${error.message} (code=${error.code})")
                        return@addSnapshotListener
                    }
                    val data = snapshot?.takeIf { it.exists() }?.data ?: return@addSnapshotListener
                    repositoryScope.launch {
                        snapshotProcessingMutex.withLock {
                            processSnapshotLocked(uid, maskedUid, gen, data)
                        }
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

    private suspend fun processSnapshotLocked(
        uid: String,
        maskedUid: String,
        gen: Long,
        data: Map<String, Any>
    ) {
        try {
            if (gen != listenerGeneration.get() ||
                ProtectionTransitionGuard.isTeardownInProgress ||
                !isCloudSyncEnabledProvider()
            ) {
                Timber.tag(TAG).d("Skipping queued snapshot (gen=%d, current=%d)", gen, listenerGeneration.get())
                return
            }

            val cloudPolicy = DevicePolicyBundle.fromMap(data)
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
                val cur = currentPolicyProvider()
                // Preserve offline 1-tap local VPN fallback approval until cloud reflects a newer/equal version
                val preservedOfflineLocalFallback = cur.isLocalVpnFallbackEnabled &&
                    !cloudPolicy.isLocalVpnFallbackEnabled &&
                    cloudPolicy.version < cur.version
                val candidateCloudPolicy = if (preservedOfflineLocalFallback) {
                    cloudPolicy.copy(isLocalVpnFallbackEnabled = true)
                } else {
                    cloudPolicy
                }
                val isFromGuardian = candidateCloudPolicy.isSupervised && !candidateCloudPolicy.guardianUid.isNullOrBlank()
                val migratedExemptPackages = LegacyCurfewWhitelistMigrator.getPendingMigratedExemptPackages(
                    appContext,
                    candidateCloudPolicy.version
                )
                val supervisoryChanged = isFromGuardian && hasSupervisoryDiff(candidateCloudPolicy, cur, migratedExemptPackages)
                val statusChanged = candidateCloudPolicy.breakoutStatus != cur.breakoutStatus ||
                    candidateCloudPolicy.deactivationStatus != cur.deactivationStatus
                val supervisionChanged = cur.isSupervised != candidateCloudPolicy.isSupervised
                val isTimeNewer = candidateCloudPolicy.updatedAt > cur.updatedAt
                val isVersionNewer = candidateCloudPolicy.version > cur.version

                val maskedGuardianUid = AiTelemetryReporter.maskIdentifier(candidateCloudPolicy.guardianUid)
                Timber.tag(TAG).i(
                    "[SelfControlDiag] Cloud policy received on ward /policies/%s: cloudPolicy(v%d, supervised=%b, allowed=%b, guardian='%s') vs local(v%d, supervised=%b, allowed=%b), isVersionNewer=%b, isTimeNewer=%b, supervisoryChanged=%b, statusChanged=%b",
                    maskedUid,
                    candidateCloudPolicy.version,
                    candidateCloudPolicy.isSupervised,
                    candidateCloudPolicy.isSelfControlAllowed,
                    maskedGuardianUid,
                    cur.version,
                    cur.isSupervised,
                    cur.isSelfControlAllowed,
                    isVersionNewer,
                    isTimeNewer,
                    supervisoryChanged,
                    statusChanged
                )

                val isUnchanged = !(isVersionNewer || isTimeNewer || supervisoryChanged || statusChanged || supervisionChanged)
                val hasLocalAheadSelfControlEdits = isFromGuardian &&
                    candidateCloudPolicy.version <= cur.version &&
                    candidateCloudPolicy.remoteSelfControlResetRequestedAt == cur.remoteSelfControlResetRequestedAt &&
                    cur.isSelfControlAllowed &&
                    ((cur.selfControlCurfewAllowed &&
                        (cur.customCurfewWhitelistPackages != candidateCloudPolicy.customCurfewWhitelistPackages ||
                            cur.curfewVpnBypassPackages != candidateCloudPolicy.curfewVpnBypassPackages ||
                            cur.curfewAppMode != candidateCloudPolicy.curfewAppMode ||
                            cur.customCurfewBlacklistPackages != candidateCloudPolicy.customCurfewBlacklistPackages)) ||
                        (cur.selfControlFortressesAllowed &&
                            candidateCloudPolicy.fortressesConfig.getCustomFortresses().isEmpty() &&
                            cur.fortressesConfig.getCustomFortresses().isNotEmpty()) ||
                        (cur.selfControlAppsAllowed &&
                            (cur.appTimerConfig != candidateCloudPolicy.appTimerConfig ||
                                cur.appScheduleConfig != candidateCloudPolicy.appScheduleConfig)))
                if (isUnchanged) {
                    if (preservedOfflineLocalFallback || hasLocalAheadSelfControlEdits) {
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
                    val sig = "${candidateCloudPolicy.version}:${candidateCloudPolicy.updatedAt}:${candidateCloudPolicy.hashCode()}:${cur.version}"
                    if (lastUnchangedLoggedSignature == sig) {
                        return@synchronized
                    }
                    lastUnchangedLoggedSignature = sig
                } else {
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
                val forceOverride = isFromGuardian && (supervisoryChanged || statusChanged || supervisionChanged)
                val enforced = if (forceOverride) {
                    protectedPolicy.copy(version = maxOf(protectedPolicy.version, cur.version + 1))
                } else {
                    protectedPolicy
                }

                Timber.tag(TAG).i(
                    "[SelfControlDiag] Sovereign cloud policy ACCEPTED! Enforcing update on device... (v%d, isSelfControlAllowed=%b, forceOverride=%b)",
                    enforced.version,
                    enforced.isSelfControlAllowed,
                    forceOverride
                )
                val adopted = onApplyCloudPolicy(enforced, forceOverride)
                val adoptedPolicy = currentPolicyProvider()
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
                    acknowledgeCloudPolicyAsync(uid, maskedUid, candidateCloudPolicy, enforced, isTransitionToSupervised, protectedPolicy != candidateCloudPolicy || preservedOfflineLocalFallback)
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
    ): Boolean {
        return cloudPolicy.isSelfControlAllowed != current.isSelfControlAllowed ||
            cloudPolicy.selfControlCurfewAllowed != current.selfControlCurfewAllowed ||
            cloudPolicy.selfControlWebAllowed != current.selfControlWebAllowed ||
            cloudPolicy.selfControlAppsAllowed != current.selfControlAppsAllowed ||
            cloudPolicy.selfControlWaqfaAllowed != current.selfControlWaqfaAllowed ||
            cloudPolicy.selfControlNewAppsAllowed != current.selfControlNewAppsAllowed ||
            cloudPolicy.isCurfewEnabled != current.isCurfewEnabled ||
            cloudPolicy.curfewStartHour != current.curfewStartHour ||
            cloudPolicy.curfewStartMinute != current.curfewStartMinute ||
            cloudPolicy.curfewEndHour != current.curfewEndHour ||
            cloudPolicy.curfewEndMinute != current.curfewEndMinute ||
            cloudPolicy.isWeekendCurfewEnabled != current.isWeekendCurfewEnabled ||
            cloudPolicy.weekendCurfewStartHour != current.weekendCurfewStartHour ||
            cloudPolicy.weekendCurfewStartMinute != current.weekendCurfewStartMinute ||
            cloudPolicy.weekendCurfewEndHour != current.weekendCurfewEndHour ||
            cloudPolicy.weekendCurfewEndMinute != current.weekendCurfewEndMinute ||
            cloudPolicy.isVpnBlackholeEnabled != current.isVpnBlackholeEnabled ||
            cloudPolicy.isIncognitoBlocked != current.isIncognitoBlocked ||
            cloudPolicy.effectiveNewInstallFreezeConfig() != current.effectiveNewInstallFreezeConfig() ||
            cloudPolicy.isScreenAiEnabledGlobally != current.isScreenAiEnabledGlobally ||
            cloudPolicy.customBlacklistPackages != current.customBlacklistPackages ||
            isCurfewListSupervisoryDiff(cloudPolicy, current, migratedExemptPackages) ||
            cloudPolicy.customAiScanPackages != current.customAiScanPackages ||
            cloudPolicy.excludedAiScanPackages != current.excludedAiScanPackages ||
            cloudPolicy.protectedAppPackages != current.protectedAppPackages ||
            cloudPolicy.isDateTimeLocked != current.isDateTimeLocked ||
            cloudPolicy.isClearAppDataAllowed != current.isClearAppDataAllowed ||
            cloudPolicy.isDualAppsAllowed != current.isDualAppsAllowed ||
            cloudPolicy.isGalaxyStoreVisible != current.isGalaxyStoreVisible ||
            cloudPolicy.isBackgroundKeepAliveEnabled != current.isBackgroundKeepAliveEnabled ||
            cloudPolicy.isRecentsLockGuardEnabled != current.isRecentsLockGuardEnabled ||
            cloudPolicy.isTetheringBlocked != current.isTetheringBlocked ||
            cloudPolicy.timeZoneId != current.timeZoneId ||
            cloudPolicy.dnsHost != current.dnsHost ||
            cloudPolicy.browserFilterMode != current.browserFilterMode ||
            cloudPolicy.isFullSystemFilteringEnabled != current.isFullSystemFilteringEnabled ||
            cloudPolicy.isYouTubeRestrictedModeEnabled != current.isYouTubeRestrictedModeEnabled ||
            cloudPolicy.isForceGoogleSearchEnabled != current.isForceGoogleSearchEnabled ||
            cloudPolicy.isAdBlockingEnabled != current.isAdBlockingEnabled ||
            cloudPolicy.isLocalVpnFallbackEnabled != current.isLocalVpnFallbackEnabled ||
            cloudPolicy.isTelegramWebBlocked != current.isTelegramWebBlocked ||
            cloudPolicy.isBlockExternalVpnEnabled != current.isBlockExternalVpnEnabled ||
            cloudPolicy.customBlockedUrls != current.customBlockedUrls ||
            cloudPolicy.customAllowedUrls != current.customAllowedUrls ||
            cloudPolicy.guardianUid != current.guardianUid ||
            cloudPolicy.waqfaConfig != current.waqfaConfig ||
            cloudPolicy.pageShieldConfig != current.pageShieldConfig ||
            cloudPolicy.selfControlPageShieldAllowed != current.selfControlPageShieldAllowed ||
            cloudPolicy.wordShieldConfig != current.wordShieldConfig ||
            cloudPolicy.selfControlWordShieldAllowed != current.selfControlWordShieldAllowed ||
            cloudPolicy.hiddenBrowserShieldConfig != current.hiddenBrowserShieldConfig ||
            cloudPolicy.unmanagedBrowserGuardConfig != current.unmanagedBrowserGuardConfig ||
            cloudPolicy.selfControlHiddenBrowserAllowed != current.selfControlHiddenBrowserAllowed ||
            isAppTimerSupervisoryDiff(cloudPolicy, current) ||
            isAppScheduleSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.selfControlFortressesAllowed != current.selfControlFortressesAllowed ||
            cloudPolicy.selfControlFortressUnlockAllowed != current.selfControlFortressUnlockAllowed ||
            cloudPolicy.selfControlOtherSettingsAllowed != current.selfControlOtherSettingsAllowed ||
            cloudPolicy.selfControlLockSettingsAllowed != current.selfControlLockSettingsAllowed ||
            isFortressSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.remoteModeUnlockTarget != current.remoteModeUnlockTarget ||
            cloudPolicy.remoteModeUnlockRequestedAt != current.remoteModeUnlockRequestedAt ||
            cloudPolicy.remoteSelfControlResetRequestedAt != current.remoteSelfControlResetRequestedAt ||
            cloudPolicy.remoteSelfControlResetTarget != current.remoteSelfControlResetTarget ||
            cloudPolicy.remoteTeardownRequestedAt != current.remoteTeardownRequestedAt ||
            cloudPolicy.guardianLockedTargets != current.guardianLockedTargets
    }

    private fun isAppTimerSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.appTimerConfig.normalized() == current.appTimerConfig.normalized()) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfTimers = isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlAppsAllowed &&
            cloudPolicy.version <= current.version &&
            cloudPolicy.appTimerConfig.guardianFloorLimitsMinutes == current.appTimerConfig.guardianFloorLimitsMinutes
        return !allowWardSelfTimers
    }

    private fun isAppScheduleSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.appScheduleConfig.normalized() == current.appScheduleConfig.normalized()) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfSchedules = isNotReset &&
            current.isSelfControlAllowed &&
            current.selfControlAppsAllowed &&
            cloudPolicy.version <= current.version &&
            cloudPolicy.appScheduleConfig.guardianLockedSchedules == current.appScheduleConfig.guardianLockedSchedules
        return !allowWardSelfSchedules
    }

    private fun isFortressSupervisoryDiff(cloudPolicy: DevicePolicyBundle, current: DevicePolicyBundle): Boolean {
        if (cloudPolicy.fortressesConfig == current.fortressesConfig) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfFortresses = isNotReset && current.isSelfControlAllowed && current.selfControlFortressesAllowed
        return !(allowWardSelfFortresses && cloudPolicy.version <= current.version)
    }

    private fun isCurfewListSupervisoryDiff(
        cloudPolicy: DevicePolicyBundle,
        current: DevicePolicyBundle,
        migratedExemptPackages: Set<String> = emptySet()
    ): Boolean {
        if (cloudPolicy.customCurfewWhitelistPackages == current.customCurfewWhitelistPackages &&
            cloudPolicy.curfewVpnBypassPackages == current.curfewVpnBypassPackages &&
            cloudPolicy.curfewAppMode == current.curfewAppMode &&
            cloudPolicy.customCurfewBlacklistPackages == current.customCurfewBlacklistPackages
        ) return false
        val isNotReset = cloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
        val allowWardSelfCurfew = isNotReset && current.isSelfControlAllowed && current.selfControlCurfewAllowed
        if (allowWardSelfCurfew && cloudPolicy.version <= current.version) return false
        if (isNotReset &&
            cloudPolicy.version <= current.version &&
            migratedExemptPackages.isNotEmpty() &&
            cloudPolicy.curfewVpnBypassPackages == current.curfewVpnBypassPackages &&
            cloudPolicy.curfewAppMode == current.curfewAppMode &&
            cloudPolicy.customCurfewBlacklistPackages == current.customCurfewBlacklistPackages
        ) {
            val symmetricDiff = (current.customCurfewWhitelistPackages - cloudPolicy.customCurfewWhitelistPackages) +
                (cloudPolicy.customCurfewWhitelistPackages - current.customCurfewWhitelistPackages)
            if (symmetricDiff.all { it in migratedExemptPackages && AppPolicyRegistry.isExemptFromCurfew(it) }) {
                return false
            }
        }
        return true
    }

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
        wasReconciled: Boolean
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
                    enforcedPolicy.selfControlFortressesAllowed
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
        val targetVersion = if (bundle.version > cloudVersion) bundle.version else cloudVersion + 1L
        val policyToPush = bundle.copy(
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
            if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
                lastRemotePushFailureWasOffline = true
            }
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
            isSupervised = true,
            guardianUid = resolvedGuardianUid,
            guardianName = resolvedGuardianName,
            guardianPolicySnapshot = null,
            lastSelfModifiedAt = null
        )
        return pushPolicyToWardWithResult(wardUid, updatedPolicy)
    }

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
        data: Map<String, Any>
    ) {
        snapshotProcessingMutex.withLock {
            processSnapshotLocked(uid, AiTelemetryReporter.maskIdentifier(uid), gen, data)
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
        val preservedAppSchedules: Boolean = false
    )

    companion object {
        private const val TAG = "AntiPorn_PolicyRepo"
        private const val REMOTE_SERVER_READ_TIMEOUT_MS = 10_000L
        private const val REMOTE_SERVER_WRITE_TIMEOUT_MS = 12_000L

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
