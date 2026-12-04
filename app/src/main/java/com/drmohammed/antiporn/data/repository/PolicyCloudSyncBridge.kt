package com.drmohammed.antiporn.data.repository

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.cloud.fcm.AntiPornFirebaseMessagingService
import com.drmohammed.antiporn.core.engine.ProtectionTransitionGuard
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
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
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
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
    private val isCloudSyncEnabledProvider: () -> Boolean = { CloudSyncManager.isCloudSyncEnabled(appContext) }
) {
    private var firestoreListener: ListenerRegistration? = null
    private val firestoreSyncMutex = Mutex()
    private val snapshotProcessingMutex = Mutex()
    private val listenerGeneration = AtomicLong(0L)

    @Volatile
    private var lastSyncedCloudVersion: Long = 0L

    @Volatile
    private var lastUnchangedLoggedSignature: String? = null

    fun startFirestoreSync() {
        if (!isCloudSyncEnabledProvider()) {
            Timber.tag(TAG).i("Cloud sync is disabled; aborting startFirestoreSync (pure offline mode)")
            return
        }
        try {
            val auth = FirebaseAuth.getInstance()
            val user = auth.currentUser
            if (user == null) {
                auth.signInAnonymously()
                    .addOnSuccessListener { result ->
                        result.user?.uid?.let { uid ->
                            AccountabilityRepository.getInstance(appContext).persistUid(uid)
                            AntiPornFirebaseMessagingService.syncPersistedToken(appContext, uid)
                            attachPolicyListener(uid)
                            ApprovalRepository.getInstance(appContext).startApprovalsSync(uid)
                            repositoryScope.launch {
                                AccountabilityRepository.getInstance(appContext).syncPartnersFromCloud()
                                AccountabilityRepository.getInstance(appContext).checkAndSelfHealSupervisionStatus()
                            }
                        }
                    }
                    .addOnFailureListener { e ->
                        Timber.tag(TAG).w("Failed anonymous auth for policy sync, falling back to persistent device UID: ${e.message}")
                        val fallbackUid = AccountabilityRepository.getInstance(appContext).getCachedUid()
                        attachPolicyListener(fallbackUid)
                        ApprovalRepository.getInstance(appContext).startApprovalsSync(fallbackUid)
                        repositoryScope.launch {
                            AccountabilityRepository.getInstance(appContext).checkAndSelfHealSupervisionStatus()
                        }
                    }
            } else {
                AccountabilityRepository.getInstance(appContext).persistUid(user.uid)
                AntiPornFirebaseMessagingService.syncPersistedToken(appContext, user.uid)
                attachPolicyListener(user.uid)
                ApprovalRepository.getInstance(appContext).startApprovalsSync(user.uid)
                repositoryScope.launch {
                    AccountabilityRepository.getInstance(appContext).syncPartnersFromCloud()
                    AccountabilityRepository.getInstance(appContext).checkAndSelfHealSupervisionStatus()
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error initiating Firestore sync; continuing with offline local SQLite policy")
        }
    }

    fun stopFirestoreSync() {
        try {
            listenerGeneration.incrementAndGet()
            firestoreListener?.remove()
            firestoreListener = null
            lastUnchangedLoggedSignature = null
            ApprovalRepository.getInstance(appContext).stopApprovalsSync()
            Timber.tag(TAG).i("Successfully stopped Firestore policy and approval sync listeners")
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error while stopping Firestore sync listeners: ${e.message}")
        }
    }

    private fun attachPolicyListener(uid: String) {
        val gen = listenerGeneration.incrementAndGet()
        firestoreListener?.remove()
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
            firestoreListener = firestore.collection("policies").document(uid)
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

            val current = currentPolicyProvider()
            // Preserve offline 1-tap local VPN fallback approval until cloud reflects a newer/equal version
            val preservedOfflineLocalFallback = current.isLocalVpnFallbackEnabled &&
                !cloudPolicy.isLocalVpnFallbackEnabled &&
                cloudPolicy.version < current.version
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
            val supervisoryChanged = isFromGuardian && hasSupervisoryDiff(candidateCloudPolicy, current, migratedExemptPackages)
            val statusChanged = candidateCloudPolicy.breakoutStatus != current.breakoutStatus ||
                candidateCloudPolicy.deactivationStatus != current.deactivationStatus
            val supervisionChanged = current.isSupervised != candidateCloudPolicy.isSupervised
            val isTimeNewer = candidateCloudPolicy.updatedAt > current.updatedAt
            val isVersionNewer = candidateCloudPolicy.version > current.version

            val maskedGuardianUid = AiTelemetryReporter.maskIdentifier(candidateCloudPolicy.guardianUid)
            Timber.tag(TAG).i(
                "[SelfControlDiag] Cloud policy received on ward /policies/%s: cloudPolicy(v%d, supervised=%b, allowed=%b, guardian='%s') vs local(v%d, supervised=%b, allowed=%b), isVersionNewer=%b, isTimeNewer=%b, supervisoryChanged=%b, statusChanged=%b",
                maskedUid,
                candidateCloudPolicy.version,
                candidateCloudPolicy.isSupervised,
                candidateCloudPolicy.isSelfControlAllowed,
                maskedGuardianUid,
                current.version,
                current.isSupervised,
                current.isSelfControlAllowed,
                isVersionNewer,
                isTimeNewer,
                supervisoryChanged,
                statusChanged
            )

            val isUnchanged = !(isVersionNewer || isTimeNewer || supervisoryChanged || statusChanged || supervisionChanged)
            val hasLocalAheadSelfControlEdits = isFromGuardian &&
                candidateCloudPolicy.version <= current.version &&
                candidateCloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt &&
                current.isSelfControlAllowed &&
                ((current.selfControlCurfewAllowed &&
                    (current.customCurfewWhitelistPackages != candidateCloudPolicy.customCurfewWhitelistPackages ||
                        current.curfewVpnBypassPackages != candidateCloudPolicy.curfewVpnBypassPackages ||
                        current.curfewAppMode != candidateCloudPolicy.curfewAppMode ||
                        current.customCurfewBlacklistPackages != candidateCloudPolicy.customCurfewBlacklistPackages)) ||
                    (current.selfControlFortressesAllowed &&
                        candidateCloudPolicy.fortressesConfig.getCustomFortresses().isEmpty() &&
                        current.fortressesConfig.getCustomFortresses().isNotEmpty()) ||
                    (current.selfControlAppsAllowed &&
                        current.appTimerConfig != candidateCloudPolicy.appTimerConfig))
            if (isUnchanged) {
                if (preservedOfflineLocalFallback || hasLocalAheadSelfControlEdits) {
                    syncPolicyToCloudAsync(uid, current)
                }
                val sig = "${candidateCloudPolicy.version}:${candidateCloudPolicy.updatedAt}:${candidateCloudPolicy.hashCode()}:${current.version}"
                if (lastUnchangedLoggedSignature == sig) {
                    return
                }
                lastUnchangedLoggedSignature = sig
            } else {
                lastUnchangedLoggedSignature = null
            }

            BlackBoxRecorder.recordCloudSync(
                appContext,
                "POLICY_RECEIVED",
                isSuccess = true,
                details = "uid=$maskedUid, v${candidateCloudPolicy.version}, isSupervised=${candidateCloudPolicy.isSupervised}, curfew=${candidateCloudPolicy.isCurfewEnabled}(${candidateCloudPolicy.curfewStartHour}:${candidateCloudPolicy.curfewStartMinute}), isVersionNewer=$isVersionNewer, isTimeNewer=$isTimeNewer, wlCount=${candidateCloudPolicy.customCurfewWhitelistPackages.size}, vpnBypassCount=${candidateCloudPolicy.curfewVpnBypassPackages.size}"
            )

            if (isUnchanged) {
                return
            }

            val isTransitionToSupervised = !current.isSupervised && candidateCloudPolicy.isSupervised
            val cloudFieldPresence = CloudFieldPresence(
                hasCurfewWhitelist = data.containsKey("customCurfewWhitelistPackages"),
                hasCurfewVpnBypass = data.containsKey("curfewVpnBypassPackages"),
                hasCurfewAppMode = data.containsKey("curfewAppMode"),
                hasCurfewBlacklist = data.containsKey("customCurfewBlacklistPackages"),
                hasFortressesConfig = data.containsKey("fortressesConfig"),
                hasCurfewSchedule = data.containsKey("isCurfewEnabled"),
                hasAppTimerConfig = data.containsKey("appTimerConfig")
            )
            val effectiveCloudPolicy = reconcileTransitionRules(
                current = current,
                cloudPolicy = candidateCloudPolicy,
                isTransitionToSupervised = isTransitionToSupervised,
                cloudFieldPresence = cloudFieldPresence
            )
            val preservation = preserveWardSelfEditableFieldsOnEqualVersion(
                current = current,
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
                    details = "cloudV=${candidateCloudPolicy.version}, localV=${current.version}, preservedCustoms=${current.fortressesConfig.getCustomFortresses().size}"
                )
            }
            if (preservation.preservedCurfewLists) {
                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "CURFEW_LISTS_PRESERVED_ON_EQUAL_VERSION_SYNC",
                    isSuccess = true,
                    details = "cloudV=${candidateCloudPolicy.version}, localV=${current.version}, wlCount=${protectedPolicy.customCurfewWhitelistPackages.size}, vpnBypassCount=${protectedPolicy.curfewVpnBypassPackages.size}"
                )
            }
            val forceOverride = isFromGuardian && (supervisoryChanged || statusChanged || supervisionChanged)
            val enforcedPolicy = if (forceOverride) {
                protectedPolicy.copy(version = maxOf(protectedPolicy.version, current.version + 1))
            } else {
                protectedPolicy
            }

            Timber.tag(TAG).i(
                "[SelfControlDiag] Sovereign cloud policy ACCEPTED! Enforcing update on device... (v%d, isSelfControlAllowed=%b, forceOverride=%b)",
                enforcedPolicy.version,
                enforcedPolicy.isSelfControlAllowed,
                forceOverride
            )
            val adopted = onApplyCloudPolicy(enforcedPolicy, forceOverride)
            val adoptedPolicy = currentPolicyProvider()
            if (adopted && enforcedPolicy.fortressesConfig != current.fortressesConfig) {
                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "FORTRESS_CONFIG_UPDATED_FROM_CLOUD",
                    isSuccess = true,
                    details = "cloudV=${candidateCloudPolicy.version}, localV=${current.version}, customCount=${enforcedPolicy.fortressesConfig.getCustomFortresses().size}"
                )
            }
            if (adopted &&
                adoptedPolicy.version == enforcedPolicy.version &&
                adoptedPolicy.isSupervised &&
                !adoptedPolicy.guardianUid.isNullOrBlank()
            ) {
                saveDetectedGuardianPartner(adoptedPolicy, maskedGuardianUid)
            }

            if (adopted && isFromGuardian) {
                acknowledgeCloudPolicyAsync(uid, maskedUid, candidateCloudPolicy, enforcedPolicy, isTransitionToSupervised, protectedPolicy != candidateCloudPolicy || preservedOfflineLocalFallback)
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
            cloudPolicy.lockNewInstallsUntilApproved != current.lockNewInstallsUntilApproved ||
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
            cloudPolicy.timeZoneId != current.timeZoneId ||
            cloudPolicy.dnsHost != current.dnsHost ||
            cloudPolicy.browserFilterMode != current.browserFilterMode ||
            cloudPolicy.isFullSystemFilteringEnabled != current.isFullSystemFilteringEnabled ||
            cloudPolicy.isYouTubeRestrictedModeEnabled != current.isYouTubeRestrictedModeEnabled ||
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
            isAppTimerSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.selfControlFortressesAllowed != current.selfControlFortressesAllowed ||
            cloudPolicy.selfControlFortressUnlockAllowed != current.selfControlFortressUnlockAllowed ||
            cloudPolicy.selfControlOtherSettingsAllowed != current.selfControlOtherSettingsAllowed ||
            isFortressSupervisoryDiff(cloudPolicy, current) ||
            cloudPolicy.remoteModeUnlockTarget != current.remoteModeUnlockTarget ||
            cloudPolicy.remoteModeUnlockRequestedAt != current.remoteModeUnlockRequestedAt ||
            cloudPolicy.remoteSelfControlResetRequestedAt != current.remoteSelfControlResetRequestedAt ||
            cloudPolicy.remoteTeardownRequestedAt != current.remoteTeardownRequestedAt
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

    suspend fun pushPolicyToWard(wardUid: String, bundle: DevicePolicyBundle): Boolean {
        if (wardUid.isBlank()) {
            Timber.tag(TAG).e("Refusing pushPolicyToWard: wardUid is blank")
            return false
        }
        val maskedWardUid = AiTelemetryReporter.maskIdentifier(wardUid)
        val firestore = FirebaseFirestore.getInstance()
        val snap = try {
            firestore.collection("policies").document(wardUid).get().await()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed reading current cloud policy version for wardUid=$maskedWardUid")
            null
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
            firestore.collection("policies").document(wardUid)
                .set(policyToPush.toMap(), SetOptions.merge())
                .await()
            Timber.tag(TAG).i("[SelfControlDiag] pushPolicyToWard SUCCESS for wardUid=$maskedWardUid (isSelfControlAllowed=${policyToPush.isSelfControlAllowed}, v$targetVersion)")
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "PUSH_TO_WARD_SUCCESS",
                isSuccess = true,
                details = "wardUid=$maskedWardUid, version=$targetVersion"
            )
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).e(e, "[SelfControlDiag] pushPolicyToWard FAILED for wardUid=$maskedWardUid: ${e.message}")
            BlackBoxRecorder.recordCloudSync(
                appContext,
                "PUSH_TO_WARD_FAILED",
                isSuccess = false,
                error = e.message,
                details = "wardUid=$maskedWardUid, version=$targetVersion"
            )
            false
        }
    }

    suspend fun mergeAndPushRemotePolicyPatch(
        wardUid: String,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?,
        transform: (DevicePolicyBundle) -> DevicePolicyBundle
    ): DevicePolicyBundle? {
        if (wardUid.isBlank()) {
            Timber.tag(TAG).e("Refusing remote policy patch push: wardUid is blank")
            return null
        }
        val latestCloudPolicy = try {
            val snap = FirebaseFirestore.getInstance()
                .collection("policies")
                .document(wardUid)
                .get()
                .await()
            val data = snap?.data
            if (snap != null && snap.exists() && data != null) {
                DevicePolicyBundle.fromMap(data)
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed fetching latest cloud policy before remote patch push")
            null
        }
        if (latestCloudPolicy == null && !fallbackPolicy.isSupervised) {
            Timber.tag(TAG).e("Aborting remote patch push: latest cloud doc unavailable and fallbackPolicy is unsupervised")
            return null
        }
        val basePolicy = latestCloudPolicy ?: fallbackPolicy
        val resolvedGuardianUid = basePolicy.guardianUid?.takeIf { it.isNotBlank() }
            ?: fallbackPolicy.guardianUid?.takeIf { it.isNotBlank() }
            ?: guardianUidFallback?.takeIf { it.isNotBlank() }
        val resolvedGuardianName = basePolicy.guardianName?.takeIf { it.isNotBlank() }
            ?: fallbackPolicy.guardianName?.takeIf { it.isNotBlank() }
            ?: guardianNameFallback?.takeIf { it.isNotBlank() }
        val updatedPolicy = transform(basePolicy).copy(
            isSupervised = true,
            guardianUid = resolvedGuardianUid,
            guardianName = resolvedGuardianName,
            guardianPolicySnapshot = null,
            lastSelfModifiedAt = null
        )
        return if (pushPolicyToWard(wardUid, updatedPolicy)) updatedPolicy else null
    }

    internal fun currentListenerGeneration(): Long = listenerGeneration.get()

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

    fun syncPolicyToCloudAsync(uid: String, bundle: DevicePolicyBundle): kotlinx.coroutines.Job? {
        if (uid.isBlank()) return null
        if (!isCloudSyncEnabledProvider()) {
            Timber.tag(TAG).d("Cloud sync is disabled; skipping syncPolicyToCloudAsync (offline mode)")
            return null
        }
        val maskedUid = AiTelemetryReporter.maskIdentifier(uid)
        return repositoryScope.launch {
            firestoreSyncMutex.withLock {
                try {
                    if (bundle.version >= lastSyncedCloudVersion) {
                        FirebaseFirestore.getInstance().collection("policies").document(uid)
                            .set(bundle.toMap(), SetOptions.merge())
                            .await()
                        lastSyncedCloudVersion = bundle.version
                        Timber.tag(TAG).i("Successfully synced policy v${bundle.version} to cloud ($maskedUid)")
                    } else {
                        Timber.tag(TAG).d("Skipping cloud sync for stale policy v${bundle.version} (already at v$lastSyncedCloudVersion)")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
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
        val hasAppTimerConfig: Boolean = true
    )

    internal data class EqualVersionPreservationResult(
        val policy: DevicePolicyBundle,
        val preservedCustomFortresses: Boolean,
        val preservedCurfewLists: Boolean,
        val preservedAppTimers: Boolean = false
    )

    companion object {
        private const val TAG = "AntiPorn_PolicyRepo"

        @androidx.annotation.VisibleForTesting
        internal fun reconcileTransitionRules(
            current: DevicePolicyBundle,
            cloudPolicy: DevicePolicyBundle,
            isTransitionToSupervised: Boolean,
            cloudFieldPresence: CloudFieldPresence = CloudFieldPresence()
        ): DevicePolicyBundle {
            if (!isTransitionToSupervised) return cloudPolicy
            val preserveBlocked = cloudPolicy.customBlockedUrls.isEmpty() && current.customBlockedUrls.isNotEmpty()
            val preserveAllowed = cloudPolicy.customAllowedUrls.isEmpty() && current.customAllowedUrls.isNotEmpty()
            val preserveCurfewWhitelist = !cloudFieldPresence.hasCurfewWhitelist &&
                current.customCurfewWhitelistPackages.isNotEmpty()
            val preserveCurfewVpnBypass = !cloudFieldPresence.hasCurfewVpnBypass &&
                current.curfewVpnBypassPackages.isNotEmpty()
            val preserveCurfewAppMode = !cloudFieldPresence.hasCurfewAppMode &&
                current.curfewAppMode != cloudPolicy.curfewAppMode
            val preserveCurfewBlacklist = !cloudFieldPresence.hasCurfewBlacklist &&
                current.customCurfewBlacklistPackages.isNotEmpty()
            val preserveFortresses = !cloudFieldPresence.hasFortressesConfig &&
                current.fortressesConfig.getCustomFortresses().isNotEmpty()
            val preserveCurfewSchedule = !cloudFieldPresence.hasCurfewSchedule && current.isCurfewEnabled
            val preserveAppTimer = !cloudFieldPresence.hasAppTimerConfig &&
                current.appTimerConfig.dailyLimitsMinutes.isNotEmpty()

            if (!preserveBlocked &&
                !preserveAllowed &&
                !preserveCurfewWhitelist &&
                !preserveCurfewVpnBypass &&
                !preserveCurfewAppMode &&
                !preserveCurfewBlacklist &&
                !preserveFortresses &&
                !preserveCurfewSchedule &&
                !preserveAppTimer
            ) {
                return cloudPolicy
            }

            val restoredBlocked = if (preserveBlocked) current.customBlockedUrls else cloudPolicy.customBlockedUrls
            val restoredAllowed = if (preserveAllowed) current.customAllowedUrls else cloudPolicy.customAllowedUrls
            val restoredFilterMode = if (cloudPolicy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_OFF && current.browserFilterMode != DevicePolicyBundle.BROWSER_FILTER_OFF) {
                current.browserFilterMode
            } else if (cloudPolicy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_OFF && (restoredBlocked.isNotEmpty() || restoredAllowed.isNotEmpty())) {
                DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
            } else {
                cloudPolicy.browserFilterMode
            }
            val restoredWhitelist = if (!cloudFieldPresence.hasCurfewWhitelist) {
                current.customCurfewWhitelistPackages
            } else {
                cloudPolicy.customCurfewWhitelistPackages
            }
            val restoredVpnBypass = if (!cloudFieldPresence.hasCurfewVpnBypass) {
                current.curfewVpnBypassPackages
            } else {
                cloudPolicy.curfewVpnBypassPackages
            }
            val restoredCurfewAppMode = if (!cloudFieldPresence.hasCurfewAppMode) {
                current.curfewAppMode
            } else {
                cloudPolicy.curfewAppMode
            }
            val restoredCurfewBlacklist = if (!cloudFieldPresence.hasCurfewBlacklist) {
                current.customCurfewBlacklistPackages
            } else {
                cloudPolicy.customCurfewBlacklistPackages
            }
            val restoredFortresses = if (preserveFortresses) {
                current.fortressesConfig.normalized()
            } else {
                cloudPolicy.fortressesConfig
            }
            Timber.tag(TAG).i(
                "[PairingSync] Reconciled initial supervised policy: preserving %d blocked URLs, %d allowed URLs (mode=%d), curfewWl=%b, vpnBypass=%b, curfewMode=%b, curfewBl=%b, fortresses=%b, curfewSchedule=%b",
                restoredBlocked.size,
                restoredAllowed.size,
                restoredFilterMode,
                preserveCurfewWhitelist,
                preserveCurfewVpnBypass,
                preserveCurfewAppMode,
                preserveCurfewBlacklist,
                preserveFortresses,
                preserveCurfewSchedule
            )
            return cloudPolicy.copy(
                customBlockedUrls = restoredBlocked,
                customAllowedUrls = restoredAllowed,
                browserFilterMode = restoredFilterMode,
                customCurfewWhitelistPackages = restoredWhitelist,
                curfewVpnBypassPackages = restoredVpnBypass,
                curfewAppMode = restoredCurfewAppMode,
                customCurfewBlacklistPackages = restoredCurfewBlacklist,
                fortressesConfig = restoredFortresses,
                isCurfewEnabled = if (preserveCurfewSchedule) current.isCurfewEnabled else cloudPolicy.isCurfewEnabled,
                curfewStartHour = if (preserveCurfewSchedule) current.curfewStartHour else cloudPolicy.curfewStartHour,
                curfewStartMinute = if (preserveCurfewSchedule) current.curfewStartMinute else cloudPolicy.curfewStartMinute,
                curfewEndHour = if (preserveCurfewSchedule) current.curfewEndHour else cloudPolicy.curfewEndHour,
                curfewEndMinute = if (preserveCurfewSchedule) current.curfewEndMinute else cloudPolicy.curfewEndMinute,
                isWeekendCurfewEnabled = if (preserveCurfewSchedule) current.isWeekendCurfewEnabled else cloudPolicy.isWeekendCurfewEnabled,
                weekendCurfewStartHour = if (preserveCurfewSchedule) current.weekendCurfewStartHour else cloudPolicy.weekendCurfewStartHour,
                weekendCurfewStartMinute = if (preserveCurfewSchedule) current.weekendCurfewStartMinute else cloudPolicy.weekendCurfewStartMinute,
                weekendCurfewEndHour = if (preserveCurfewSchedule) current.weekendCurfewEndHour else cloudPolicy.weekendCurfewEndHour,
                weekendCurfewEndMinute = if (preserveCurfewSchedule) current.weekendCurfewEndMinute else cloudPolicy.weekendCurfewEndMinute,
                isVpnBlackholeEnabled = if (preserveCurfewSchedule) current.isVpnBlackholeEnabled else cloudPolicy.isVpnBlackholeEnabled,
                appTimerConfig = if (preserveAppTimer) current.appTimerConfig else cloudPolicy.appTimerConfig
            )
        }

        @androidx.annotation.VisibleForTesting
        internal fun preserveWardSelfEditableFieldsOnEqualVersion(
            current: DevicePolicyBundle,
            effectiveCloudPolicy: DevicePolicyBundle,
            candidateCloudVersion: Long,
            isFromGuardian: Boolean,
            migratedExemptPackages: Set<String> = emptySet()
        ): EqualVersionPreservationResult {
            val isNotReset = effectiveCloudPolicy.remoteSelfControlResetRequestedAt == current.remoteSelfControlResetRequestedAt
            val shouldPreserveWardCustomFortresses = isFromGuardian &&
                isNotReset &&
                current.isSelfControlAllowed &&
                current.selfControlFortressesAllowed &&
                candidateCloudVersion <= current.version &&
                effectiveCloudPolicy.fortressesConfig.getCustomFortresses().isEmpty() &&
                current.fortressesConfig.getCustomFortresses().isNotEmpty()

            val shouldPreserveWardCurfewLists = isFromGuardian &&
                isNotReset &&
                current.isSelfControlAllowed &&
                current.selfControlCurfewAllowed &&
                candidateCloudVersion <= current.version &&
                (current.customCurfewWhitelistPackages != effectiveCloudPolicy.customCurfewWhitelistPackages ||
                    current.curfewVpnBypassPackages != effectiveCloudPolicy.curfewVpnBypassPackages ||
                    current.curfewAppMode != effectiveCloudPolicy.curfewAppMode ||
                    current.customCurfewBlacklistPackages != effectiveCloudPolicy.customCurfewBlacklistPackages)

            val preservedMigratedExempt = if (isFromGuardian &&
                isNotReset &&
                candidateCloudVersion <= current.version &&
                migratedExemptPackages.isNotEmpty()
            ) {
                migratedExemptPackages.filterTo(linkedSetOf()) { pkg ->
                    pkg in current.customCurfewWhitelistPackages &&
                        AppPolicyRegistry.isExemptFromCurfew(pkg) &&
                        pkg !in effectiveCloudPolicy.customBlacklistPackages
                }
            } else {
                emptySet()
            }

            var updatedPolicy = effectiveCloudPolicy
            if (shouldPreserveWardCustomFortresses) {
                updatedPolicy = updatedPolicy.copy(
                    fortressesConfig = FortressesConfig(
                        profiles = listOf(effectiveCloudPolicy.fortressesConfig.getEmergencyFortress()) +
                            current.fortressesConfig.getCustomFortresses()
                    ).normalized()
                )
            }

            var actuallyPreservedCurfewLists = false
            if (shouldPreserveWardCurfewLists) {
                val preservedWhitelist = current.customCurfewWhitelistPackages - effectiveCloudPolicy.customBlacklistPackages
                val preservedVpnBypass = current.curfewVpnBypassPackages - effectiveCloudPolicy.customBlacklistPackages
                val preservedAppMode = current.curfewAppMode
                val preservedBlacklist = current.customCurfewBlacklistPackages
                if (preservedWhitelist != updatedPolicy.customCurfewWhitelistPackages ||
                    preservedVpnBypass != updatedPolicy.curfewVpnBypassPackages ||
                    preservedAppMode != updatedPolicy.curfewAppMode ||
                    preservedBlacklist != updatedPolicy.customCurfewBlacklistPackages
                ) {
                    updatedPolicy = updatedPolicy.copy(
                        customCurfewWhitelistPackages = preservedWhitelist,
                        curfewVpnBypassPackages = preservedVpnBypass,
                        curfewAppMode = preservedAppMode,
                        customCurfewBlacklistPackages = preservedBlacklist
                    )
                    actuallyPreservedCurfewLists = true
                }
            } else if (preservedMigratedExempt.isNotEmpty()) {
                val mergedWhitelist = updatedPolicy.customCurfewWhitelistPackages + preservedMigratedExempt
                if (mergedWhitelist != updatedPolicy.customCurfewWhitelistPackages) {
                    updatedPolicy = updatedPolicy.copy(customCurfewWhitelistPackages = mergedWhitelist)
                    actuallyPreservedCurfewLists = true
                }
            }

            val preservedTimersConfig = AppTimerPolicySanitizer.preserveWardTimersOnEqualVersion(
                current = current,
                effectiveCloudPolicy = updatedPolicy,
                candidateCloudVersion = candidateCloudVersion,
                isFromGuardian = isFromGuardian
            )
            var preservedTimers = false
            if (preservedTimersConfig != null) {
                updatedPolicy = updatedPolicy.copy(appTimerConfig = preservedTimersConfig)
                preservedTimers = true
            }

            val shouldPreserveLockNewInstalls = isFromGuardian &&
                isNotReset &&
                candidateCloudVersion <= current.version &&
                current.lockNewInstallsUntilApproved &&
                !updatedPolicy.lockNewInstallsUntilApproved &&
                ((current.isSelfControlAllowed && current.selfControlNewAppsAllowed) ||
                    (current.lastSelfModifiedAt != null && current.lastSelfModifiedAt >= updatedPolicy.updatedAt))
            if (shouldPreserveLockNewInstalls) {
                updatedPolicy = updatedPolicy.copy(lockNewInstallsUntilApproved = true)
            }

            return EqualVersionPreservationResult(
                policy = updatedPolicy,
                preservedCustomFortresses = shouldPreserveWardCustomFortresses,
                preservedCurfewLists = actuallyPreservedCurfewLists,
                preservedAppTimers = preservedTimers
            )
        }
    }
}
