package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.HisnAccessibilityService
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewForegroundWatcher
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val TAG = "AntiPorn_AccBreakout"
internal const val CAPABILITIES_SYNC_COOLDOWN_MS = 10L * 60L * 1000L

internal data class WardCapabilitiesFingerprint(
    val uid: String,
    val fieldsWithoutTimestamp: Map<String, Any>
)

internal object WardCapabilitiesSyncGuard {
    private data class SyncedCapabilitiesState(
        val fingerprint: WardCapabilitiesFingerprint,
        val elapsedMs: Long
    )

    @Volatile
    private var lastSyncedState: SyncedCapabilitiesState? = null

    @VisibleForTesting
    internal fun extractFingerprint(uid: String, payload: Map<String, Any>): WardCapabilitiesFingerprint {
        val stable = payload.filterKeys {
            it != "wardCapabilitiesUpdatedAt" && it != "lastHeartbeat"
        }
        return WardCapabilitiesFingerprint(uid = uid, fieldsWithoutTimestamp = stable)
    }

    @VisibleForTesting
    internal fun shouldSkipSync(
        current: WardCapabilitiesFingerprint,
        recordTamper: Boolean,
        nowElapsedMs: Long,
        cooldownMs: Long = CAPABILITIES_SYNC_COOLDOWN_MS
    ): Boolean {
        if (recordTamper) return false
        val previous = lastSyncedState ?: return false
        if (previous.elapsedMs <= 0L || nowElapsedMs < previous.elapsedMs) return false
        return previous.fingerprint == current && (nowElapsedMs - previous.elapsedMs) < cooldownMs
    }

    internal fun recordSynced(fingerprint: WardCapabilitiesFingerprint, nowElapsedMs: Long) {
        lastSyncedState = SyncedCapabilitiesState(fingerprint = fingerprint, elapsedMs = nowElapsedMs)
    }

    @VisibleForTesting
    internal fun reset() {
        lastSyncedState = null
    }
}

/**
 * Per-ward monotonic backoff guard for `PERMISSION_DENIED` errors when fetching ward policies.
 * Uses [SystemClock.elapsedRealtime] (injected in tests) to avoid wall-clock manipulation and
 * eliminates tight retry storms when a ward's policy is temporarily or permanently unreadable.
 */
internal class WardPolicyPermissionBackoffGuard(
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private data class BackoffState(
        val failureCount: Int,
        val blockedUntilElapsedMs: Long
    )

    private val states = ConcurrentHashMap<String, BackoffState>()

    fun shouldSkip(wardUid: String): Boolean {
        if (wardUid.isBlank()) return false
        val state = states[wardUid] ?: return false
        return elapsedRealtimeMs() < state.blockedUntilElapsedMs
    }

    fun recordPermissionDenied(wardUid: String): Long {
        if (wardUid.isBlank()) return 0L
        var appliedDelayMs = 0L
        states.compute(wardUid) { _, existing ->
            val now = elapsedRealtimeMs()
            val nextCount = (existing?.failureCount ?: 0) + 1
            val delayMs = backoffDelayMs(nextCount)
            appliedDelayMs = delayMs
            BackoffState(
                failureCount = nextCount,
                blockedUntilElapsedMs = now + delayMs
            )
        } ?: return 0L
        return appliedDelayMs
    }

    fun clear(wardUid: String? = null) {
        if (wardUid == null) {
            states.clear()
        } else {
            states.remove(wardUid)
        }
    }

    companion object {
        private val BACKOFF_STEPS_MS = longArrayOf(
            30_000L,    // 30s
            120_000L,   // 2m
            600_000L,   // 10m
            1_800_000L  // 30m cap
        )

        internal fun backoffDelayMs(failureCount: Int): Long {
            val index = (failureCount - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
            return BACKOFF_STEPS_MS[index]
        }

        internal val defaultInstance = WardPolicyPermissionBackoffGuard()

        fun shouldSkip(wardUid: String): Boolean = defaultInstance.shouldSkip(wardUid)

        fun recordPermissionDenied(wardUid: String): Long = defaultInstance.recordPermissionDenied(wardUid)

        fun clear(wardUid: String? = null) = defaultInstance.clear(wardUid)
    }
}

internal fun clearWardPolicyBackoff(wardUid: String? = null) {
    WardPolicyPermissionBackoffGuard.clear(wardUid)
}

private fun isPermissionDeniedError(throwable: Throwable): Boolean {
    var current: Throwable? = throwable
    var depth = 0
    while (current != null && depth < 8) {
        if (current is FirebaseFirestoreException &&
            current.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
        ) {
            return true
        }
        val msg = current.message
        if (!msg.isNullOrBlank() && msg.contains("PERMISSION_DENIED", ignoreCase = true)) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

/**
 * Collects the ward device's current runtime capability telemetry fields for Firestore sync.
 * Auto-clears [wardA11yTamperAt] back to 0L once Accessibility is active again.
 */
internal fun collectWardCapabilityFields(
    appContext: Context,
    now: Long,
    recordTamper: Boolean = false
): Map<String, Any> {
    val hasA11y = com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
        .isEffectivelyProtectedByAccessibility(appContext)
    val hasUsageStats = CurfewForegroundWatcher.hasUsageStatsPermission(appContext)
    val canWriteSecure = AccessibilitySelfActivator.canWriteSecureSettings(appContext)

    val fields = mutableMapOf<String, Any>(
        "wardHasAccessibilityService" to hasA11y,
        "wardHasUsageStats" to hasUsageStats,
        "wardCanWriteSecureSettings" to canWriteSecure,
        "wardLocalVpnFallbackActive" to com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.isLocalVpnFallbackActive(),
        "wardCapabilitiesUpdatedAt" to now,
        "wardSdkInt" to android.os.Build.VERSION.SDK_INT,
        "wardNeedsGalaxyStoreKsp" to com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.isDeviceAffectedByKnoxGalaxyStoreLock(appContext),
        "wardHasKnoxServicePlugin" to com.drmohammed.antiporn.shields.SamsungGalaxyStoreHelper.isKspInstalled(appContext),
        "wardSupportsDualApps" to (
            com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper.isXiaomi() ||
                com.drmohammed.antiporn.shields.XiaomiDualAppsHelper.isEnginePresent(appContext)
            )
    )
    if (recordTamper) {
        fields["wardA11yTamperAt"] = now
    } else if (hasA11y) {
        fields["wardA11yTamperAt"] = 0L
    }
    return fields
}

/**
 * Updates the device's heartbeat timestamp and runtime capability telemetry in Firestore /policies/{myUid}.
 * Lightweight operation invoked periodically or on app foreground.
 */
internal suspend fun AccountabilityRepository.updateHeartbeatInternal(): Result<Unit> = withContext(Dispatchers.IO) {
    capabilitiesSyncMutex.withLock {
        if (!isSupervised() || !com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
            WardCapabilitiesSyncGuard.reset()
            Log.d(TAG, "Skipping heartbeat: device is not an active supervised ward or cloud sync is disabled")
            return@withLock Result.success(Unit)
        }
        try {
            val myUid = getOrCreateCurrentUid()
            val now = TrustedTimeProvider.currentTimeMillis(appContext)
            val capabilityFields = collectWardCapabilityFields(appContext, now, recordTamper = false)
            val payload = HashMap<String, Any>(capabilityFields.size + 1).apply {
                put("lastHeartbeat", now)
                putAll(capabilityFields)
            }
            firestore.collection("policies").document(myUid)
                .set(payload, SetOptions.merge())
                .await()
            if (isSupervised() && com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
                WardCapabilitiesSyncGuard.recordSynced(
                    WardCapabilitiesSyncGuard.extractFingerprint(myUid, capabilityFields),
                    safeElapsedRealtimeMs()
                )
            } else {
                WardCapabilitiesSyncGuard.reset()
            }
            Log.d(TAG, "Heartbeat and ward capabilities updated successfully at $now")
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Non-critical heartbeat update failed: ${e.message}")
            Result.failure(e)
        }
    }
}

/**
 * Syncs the ward device's capability flags (Accessibility, Usage Stats, WRITE_SECURE_SETTINGS)
 * and optional tamper timestamp to Firestore /policies/{myUid} using merge semantics.
 * Deduplicates identical payloads within [CAPABILITIES_SYNC_COOLDOWN_MS] unless [recordTamper] is true.
 */
internal suspend fun AccountabilityRepository.syncWardCapabilitiesInternal(
    recordTamper: Boolean = false
): Result<Unit> = withContext(Dispatchers.IO) {
    capabilitiesSyncMutex.withLock {
        if (!isSupervised() || !com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
            WardCapabilitiesSyncGuard.reset()
            Log.d(TAG, "Skipping ward capabilities sync: device is not an active supervised ward or cloud sync is disabled")
            return@withLock Result.success(Unit)
        }
        try {
            val myUid = getOrCreateCurrentUid()
            if (myUid.startsWith("dev_") && auth.currentUser == null) {
                Log.d(TAG, "Skipping ward capabilities sync: device not authenticated")
                return@withLock Result.success(Unit)
            }
            val now = TrustedTimeProvider.currentTimeMillis(appContext)
            val payload = collectWardCapabilityFields(appContext, now, recordTamper = recordTamper)
            val fingerprint = WardCapabilitiesSyncGuard.extractFingerprint(myUid, payload)
            val nowElapsed = safeElapsedRealtimeMs()
            if (WardCapabilitiesSyncGuard.shouldSkipSync(fingerprint, recordTamper, nowElapsed)) {
                Log.d(TAG, "Skipping redundant ward capabilities sync (unchanged within cooldown)")
                return@withLock Result.success(Unit)
            }
            firestore.collection("policies").document(myUid)
                .set(payload, SetOptions.merge())
                .await()
            if (isSupervised() && com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
                WardCapabilitiesSyncGuard.recordSynced(fingerprint, nowElapsed)
            } else {
                WardCapabilitiesSyncGuard.reset()
            }
            Log.d(TAG, "Ward capabilities synced successfully at $now (recordTamper=$recordTamper)")
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Non-critical ward capabilities sync failed: ${e.message}")
            Result.failure(e)
        }
    }
}

private fun sanitizedBreakoutErrorCode(error: Throwable): String = when (error) {
    is FirebaseFirestoreException -> "FIRESTORE_${error.code.name}"
    else -> error::class.java.simpleName.ifBlank { "UNKNOWN" }
}

/**
 * Initiates a 24-hour Emergency Breakout request for a supervised ward device.
 * All protection policies remain 100% active during the 24-hour grace period.
 */
internal suspend fun AccountabilityRepository.requestEmergencyBreakoutInternal(): Result<Long> = withContext(Dispatchers.IO) {
    try {
        val myUid = getOrCreateCurrentUid()
        val docRef = firestore.collection("policies").document(myUid)
        val snapshot = docRef.get(Source.SERVER).await()
        if (!snapshot.exists()) {
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "NO_POLICY_DOC")
            return@withContext Result.failure(IllegalStateException("Policy document does not exist"))
        }

        val data = snapshot.data
            ?: run {
                BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "EMPTY_POLICY_DATA")
                return@withContext Result.failure(IllegalStateException("Policy document data is empty"))
            }
        val cloudPolicy = runCatching { DevicePolicyBundle.fromMap(data) }
            .onFailure { Timber.tag(TAG).w(it, "Malformed cloud policy payload during breakout request") }
            .getOrNull()
            ?: run {
                BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "MALFORMED_POLICY")
                return@withContext Result.failure(IllegalStateException("Policy document is unreadable"))
            }
        val hasExplicitSupervisionFields = data.containsKey("isSupervised") || data.containsKey("guardianUid")
        val isCloudSupervised = cloudPolicy.isEffectivelySupervised
        val policyRepo = PolicyRepository.getInstance(appContext)
        if (hasExplicitSupervisionFields && !isCloudSupervised) {
            val localPolicy = if (policyRepo.isInitialPolicyLoaded) {
                policyRepo.getCurrentPolicy()
            } else {
                policyDao.getDevicePolicyBlocking()?.toBundle() ?: policyRepo.getCurrentPolicy()
            }
            val now = maxOf(
                TrustedTimeProvider.currentTimeMillis(appContext),
                AccountabilityRepository.saturatingNext(localPolicy.updatedAt)
            )
            val nextVersion = AccountabilityRepository.saturatingNext(maxOf(cloudPolicy.version, localPolicy.version))
            val healedPolicy = AccountabilityRepository.buildLocalPreservingUnsupervisedPolicy(
                localPolicy = localPolicy,
                nextVersion = nextVersion,
                now = now,
                breakoutStatus = cloudPolicy.breakoutStatus?.takeIf {
                    it == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                }
            )
            val adopted = policyRepo.updateLocalPolicyAndEnforce(healedPolicy, forceSovereignOverride = true)
            if (adopted) {
                BlackBoxRecorder.recordPairing(
                    appContext,
                    "SUPERVISION_HEALED",
                    isSuccess = true,
                    details = "Self-healed during emergency breakout request (v${healedPolicy.version})"
                )
                onSupervisionRevokedLocally()
            } else {
                Timber.tag(TAG).w("Failed adopting unsupervised policy during breakout request (v%d)", healedPolicy.version)
            }
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "ALREADY_UNSUPERVISED")
            return@withContext Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.toast_supervision_revoked_ward,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.toast_supervision_revoked_ward)
                    }.getOrNull()
                )
            )
        }

        val currentStatus = snapshot.getString("breakoutStatus")
        if (currentStatus == DevicePolicyBundle.BREAKOUT_STATUS_PENDING) {
            val serverRequestedAt = snapshot.getLong("breakoutRequestedAt")
            val serverUnlockAt = snapshot.getLong("breakoutUnlockAt")
            if (serverUnlockAt != null && serverUnlockAt > 0L) {
                val unlockAtMs: Long = serverUnlockAt
                val serverVersion = snapshot.getLong("version") ?: 0L
                val serverUpdatedAt = snapshot.getLong("updatedAt") ?: 0L
                val nowTrusted = TrustedTimeProvider.currentTimeMillis(appContext)
                policyRepo.awaitInitialPolicy()
                val syncedPolicy = policyRepo.updateLocalPolicyWithoutEnforcing { latest ->
                    val shouldSkip = !latest.isEffectivelySupervised ||
                        latest.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_REJECTED ||
                        latest.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                    if (shouldSkip) {
                        latest
                    } else {
                        val nextVersion = maxOf(serverVersion, latest.version)
                        val nextUpdatedAt = maxOf(
                            maxOf(serverUpdatedAt, nowTrusted),
                            AccountabilityRepository.saturatingNext(latest.updatedAt)
                        )
                        latest.copy(
                            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                            breakoutRequestedAt = serverRequestedAt,
                            breakoutUnlockAt = unlockAtMs,
                            version = nextVersion,
                            updatedAt = nextUpdatedAt
                        )
                    }
                }
                Timber.tag(TAG).i("Synced existing PENDING breakout state from server (unlockAt=%d, v%d)", unlockAtMs, syncedPolicy.version)
            }
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "ALREADY_PENDING")
            return@withContext Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.error_breakout_already_pending,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.error_breakout_already_pending)
                    }.getOrNull()
                )
            )
        }

        TrustedTimeProvider.initialize(appContext)
        if (!TrustedTimeProvider.isTrusted()) {
            TrustedTimeProvider.syncNow(appContext)
        }
        if (!TrustedTimeProvider.isTrusted()) {
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_REQUEST_FAILED", isSuccess = false, error = "TRUSTED_TIME_REQUIRED")
            return@withContext Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.error_trusted_time_required,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.error_trusted_time_required)
                    }.getOrNull()
                )
            )
        }

        val now = TrustedTimeProvider.currentTimeMillis(appContext)
        val unlockAt = now + DevicePolicyBundle.BREAKOUT_GRACE_PERIOD_MS
        // Keep remote update keys strictly within firestore.rules Case 5 allow-list
        val updates = mapOf(
            "breakoutStatus" to DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
            "breakoutRequestedAt" to now,
            "breakoutUnlockAt" to unlockAt,
            "updatedAt" to now
        )
        docRef.update(updates).await()

        runCatching {
            val serverVersion = snapshot.getLong("version") ?: 0L
            policyRepo.awaitInitialPolicy()
            val updatedLocal = policyRepo.updateLocalPolicyWithoutEnforcing { latest ->
                val shouldSkip = !latest.isEffectivelySupervised ||
                    latest.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_REJECTED ||
                    latest.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                if (shouldSkip) {
                    latest
                } else {
                    val nextVersion = maxOf(serverVersion, latest.version)
                    val nextUpdatedAt = maxOf(now, AccountabilityRepository.saturatingNext(latest.updatedAt))
                    latest.copy(
                        breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_PENDING,
                        breakoutRequestedAt = now,
                        breakoutUnlockAt = unlockAt,
                        version = nextVersion,
                        updatedAt = nextUpdatedAt
                    )
                }
            }
            Timber.tag(TAG).i("Emergency breakout requested. Unlock time set to %d (local v%d)", unlockAt, updatedLocal.version)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Timber.tag(TAG).w(err, "Emergency breakout committed remotely but local sync failed")
        }
        BlackBoxRecorder.recordPairing(
            appContext,
            "BREAKOUT_REQUEST_SUCCESS",
            isSuccess = true,
            details = "unlockAt=$unlockAt"
        )
        Result.success(unlockAt)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).e(e, "Error requesting emergency breakout")
        BlackBoxRecorder.recordPairing(
            appContext,
            "BREAKOUT_REQUEST_FAILED",
            isSuccess = false,
            error = sanitizedBreakoutErrorCode(e)
        )
        Result.failure(e)
    }
}

/**
 * Cancels an active emergency breakout request by the ward.
 */
internal suspend fun AccountabilityRepository.cancelEmergencyBreakoutInternal(): Result<Unit> = withContext(Dispatchers.IO) {
    try {
        val myUid = getOrCreateCurrentUid()
        val now = TrustedTimeProvider.currentTimeMillis(appContext)
        val docRef = firestore.collection("policies").document(myUid)
        val updates = mapOf(
            "breakoutStatus" to DevicePolicyBundle.BREAKOUT_STATUS_CANCELLED,
            "breakoutRequestedAt" to null,
            "breakoutUnlockAt" to null,
            "updatedAt" to now
        )
        docRef.update(updates).await()
        runCatching {
            val policyRepo = PolicyRepository.getInstance(appContext)
            policyRepo.awaitInitialPolicy()
            policyRepo.updateLocalPolicyWithoutEnforcing { latest ->
                val shouldSkip = !latest.isEffectivelySupervised ||
                    latest.breakoutStatus == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                if (shouldSkip) {
                    latest
                } else {
                    latest.copy(
                        breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_CANCELLED,
                        breakoutRequestedAt = null,
                        breakoutUnlockAt = null,
                        updatedAt = maxOf(now, AccountabilityRepository.saturatingNext(latest.updatedAt))
                    )
                }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Timber.tag(TAG).w(err, "Emergency breakout cancelled remotely but local sync failed")
        }
        Timber.tag(TAG).i("Emergency breakout request cancelled by ward")
        BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_CANCEL_SUCCESS", isSuccess = true)
        Result.success(Unit)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).e(e, "Error cancelling emergency breakout")
        BlackBoxRecorder.recordPairing(
            appContext,
            "BREAKOUT_CANCEL_FAILED",
            isSuccess = false,
            error = sanitizedBreakoutErrorCode(e)
        )
        Result.failure(e)
    }
}

/**
 * Rejects an emergency breakout request by the Guardian.
 */
internal suspend fun AccountabilityRepository.rejectEmergencyBreakoutInternal(wardUid: String): Result<Unit> = withContext(Dispatchers.IO) {
    val maskedWard = AiTelemetryReporter.maskIdentifier(wardUid)
    try {
        val docRef = firestore.collection("policies").document(wardUid)
        val updates = mapOf(
            "breakoutStatus" to DevicePolicyBundle.BREAKOUT_STATUS_REJECTED,
            "breakoutRequestedAt" to null,
            "breakoutUnlockAt" to null,
            "updatedAt" to TrustedTimeProvider.currentTimeMillis(appContext)
        )
        docRef.update(updates).await()
        Timber.tag(TAG).i("Guardian rejected emergency breakout for ward %s", maskedWard)
        Result.success(Unit)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).e(e, "Error rejecting emergency breakout for ward %s", maskedWard)
        Result.failure(e)
    }
}

/**
 * Executes the final emergency breakout release after 24 hours have elapsed.
 */
internal suspend fun AccountabilityRepository.executeEmergencyBreakoutInternal(): Result<Unit> = withContext(Dispatchers.IO) {
    try {
        val myUid = getOrCreateCurrentUid()
        val docRef = firestore.collection("policies").document(myUid)
        val snapshot = docRef.get(Source.SERVER).await()
        if (!snapshot.exists()) {
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_EXECUTE_FAILED", isSuccess = false, error = "NO_POLICY_DOC")
            return@withContext Result.failure(IllegalStateException("Policy document does not exist"))
        }

        val status = snapshot.getString("breakoutStatus")
        val unlockAt = snapshot.getLong("breakoutUnlockAt") ?: Long.MAX_VALUE

        if (!TrustedTimeProvider.isTrusted()) {
            TrustedTimeProvider.syncNow(appContext, force = true)
        }
        if (!TrustedTimeProvider.isTrusted()) {
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_EXECUTE_FAILED", isSuccess = false, error = "TRUSTED_TIME_REQUIRED")
            return@withContext Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.error_trusted_time_required,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.error_trusted_time_required)
                    }.getOrNull()
                )
            )
        }

        val now = TrustedTimeProvider.currentTimeMillis(appContext)
        if (status != DevicePolicyBundle.BREAKOUT_STATUS_PENDING || unlockAt == Long.MAX_VALUE || now < unlockAt) {
            BlackBoxRecorder.recordPairing(appContext, "BREAKOUT_EXECUTE_FAILED", isSuccess = false, error = "NOT_READY")
            return@withContext Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.error_breakout_not_ready,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.error_breakout_not_ready)
                    }.getOrNull()
                )
            )
        }

        val policyRepo = PolicyRepository.getInstance(appContext)
        val localPolicy = if (policyRepo.isInitialPolicyLoaded) {
            policyRepo.getCurrentPolicy()
        } else {
            policyDao.getDevicePolicyBlocking()?.toBundle() ?: policyRepo.getCurrentPolicy()
        }
        val currentVersion = snapshot.getLong("version") ?: 1L
        val nextVersion = AccountabilityRepository.saturatingNext(maxOf(currentVersion, localPolicy.version))
        val nextNow = maxOf(now, AccountabilityRepository.saturatingNext(localPolicy.updatedAt))
        val existingPolicy = snapshot.data?.let { raw ->
            runCatching { DevicePolicyBundle.fromMap(raw) }
                .onFailure { Timber.tag(TAG).w(it, "Malformed policy doc during breakout execute; using local policy") }
                .getOrNull()
        } ?: localPolicy
        val safeDefault = AccountabilityRepository.buildPostSupervisionPolicy(
            existingPolicy = existingPolicy,
            nextVersion = nextVersion,
            now = nextNow,
            breakoutStatus = DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
        )
        docRef.set(safeDefault.toMap(), SetOptions.merge()).await()
        val adopted = policyRepo.updateLocalPolicyAndEnforce(safeDefault, forceSovereignOverride = true)
        if (!adopted) {
            Timber.tag(TAG).w("Emergency breakout committed remotely (v%d) but local policy adoption returned false", nextVersion)
            BlackBoxRecorder.recordPairing(
                appContext,
                "BREAKOUT_EXECUTE_LOCAL_ADOPT_FAILED",
                isSuccess = false,
                error = "LOCAL_ADOPT_FALSE"
            )
        }
        onSupervisionRevokedLocally()
        Timber.tag(TAG).i("Successfully executed emergency breakout after 24 hours (v%d)", nextVersion)
        BlackBoxRecorder.recordPairing(
            appContext,
            "BREAKOUT_EXECUTE_SUCCESS",
            isSuccess = true,
            details = "v$nextVersion"
        )
        Result.success(Unit)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).e(e, "Error executing emergency breakout")
        BlackBoxRecorder.recordPairing(
            appContext,
            "BREAKOUT_EXECUTE_FAILED",
            isSuccess = false,
            error = sanitizedBreakoutErrorCode(e)
        )
        Result.failure(e)
    }
}

/**
 * Reads the live policy of a ward to inspect heartbeat and breakout status.
 */
internal suspend fun AccountabilityRepository.fetchWardPolicyInternal(wardUid: String): DevicePolicyBundle? = withContext(Dispatchers.IO) {
    if (wardUid.isBlank() || WardPolicyPermissionBackoffGuard.shouldSkip(wardUid)) {
        return@withContext null
    }
    val maskedWard = AiTelemetryReporter.maskIdentifier(wardUid)
    try {
        val snapshot = firestore.collection("policies").document(wardUid).get().await()
        WardPolicyPermissionBackoffGuard.clear(wardUid)
        val data = snapshot.data
        if (snapshot.exists() && data != null) {
            DevicePolicyBundle.fromMap(data)
        } else null
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        if (isPermissionDeniedError(e)) {
            val backoffMs = WardPolicyPermissionBackoffGuard.recordPermissionDenied(wardUid)
            Log.w(TAG, "Permission denied fetching ward policy for $maskedWard; backing off for ${backoffMs / 1000L}s")
        } else {
            Log.w(TAG, "Failed fetching ward policy for $maskedWard: ${e.message}")
        }
        null
    }
}
