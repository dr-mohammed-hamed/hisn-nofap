package com.drmohammed.antiporn.data.repository

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.cloud.CloudSyncManager
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import timber.log.Timber

/**
 * Syncs the supervised ward device's active Fortress and Night Curfew telemetry
 * to Firestore `/policies/{uid}` so the Guardian sees live lock status.
 */
object WardActiveModesTelemetrySyncer {

    private const val TAG = "AntiPorn_WardModesSync"
    internal const val COOLDOWN_MS = 5L * 60L * 1000L
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    internal data class ActiveModesFingerprint(
        val uid: String,
        val activeFortressId: String?,
        val activeFortressName: String?,
        val activeFortressIsEmergency: Boolean,
        val activeFortressEndsAtWall: Long,
        val isNightCurfewActive: Boolean,
        val activeLockTypes: List<String> = emptyList(),
        val lockCombinationMode: String = "and",
        val timeLockUnlockAtMs: Long = 0L,
        val emergencyRecoveryLocks: List<String> = emptyList()
    )

    @Volatile
    private var lastSyncedFingerprint: ActiveModesFingerprint? = null

    @Volatile
    private var lastSyncedElapsedMs: Long = 0L

    @VisibleForTesting
    internal fun shouldSkipSync(
        current: ActiveModesFingerprint,
        nowElapsedMs: Long,
        cooldownMs: Long = COOLDOWN_MS
    ): Boolean {
        val previous = lastSyncedFingerprint ?: return false
        val previousElapsed = lastSyncedElapsedMs
        if (previousElapsed <= 0L || nowElapsedMs < previousElapsed) return false
        return previous == current && (nowElapsedMs - previousElapsed) < cooldownMs
    }

    @VisibleForTesting
    internal fun recordSyncedForTesting(fingerprint: ActiveModesFingerprint, nowElapsedMs: Long) {
        lastSyncedFingerprint = fingerprint
        lastSyncedElapsedMs = nowElapsedMs
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        lastSyncedFingerprint = null
        lastSyncedElapsedMs = 0L
    }

    fun syncAsync(context: Context) {
        val appContext = context.applicationContext ?: context
        syncScope.launch {
            sync(appContext)
        }
    }

    suspend fun sync(context: Context): Result<Unit> = syncMutex.withLock {
        val appContext = context.applicationContext ?: context
        try {
            val accRepo = AccountabilityRepository.getInstance(appContext)
            if (!accRepo.isSupervised() || !CloudSyncManager.isCloudSyncEnabled(appContext)) {
                lastSyncedFingerprint = null
                lastSyncedElapsedMs = 0L
                return@withLock Result.success(Unit)
            }
            val uid = accRepo.getOrCreateCurrentUid()
            if (uid.isBlank()) {
                Timber.tag(TAG).d("Skipping ward active modes sync: UID is blank")
                return@withLock Result.success(Unit)
            }
            val hasAuth = try {
                FirebaseAuth.getInstance().currentUser != null
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "FirebaseAuth unavailable while checking active modes sync auth")
                false
            }
            if (!hasAuth) {
                Timber.tag(TAG).d("Skipping ward active modes sync: device not authenticated")
                return@withLock Result.success(Unit)
            }

            val snapshot = EffectiveRestrictionResolver.getActiveModesSnapshot(appContext)
            val activeFortress = snapshot.activeFortress
            val activeFortressName = activeFortress?.resolveDisplayName(appContext)
            val activeFortressIsEmergency = activeFortress?.isEmergency ?: false
            val activeFortressEndsAtWall = activeFortress?.endWallMs ?: 0L

            val lockStore = org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<SelfControlLockStore>()
            lockStore?.clearExpiredTimeLockIfElapsed()
            val activeLocks = lockStore?.getActiveLocks().orEmpty()
            val activeLockKeys = activeLocks.map { it.storageKey }.sorted()
            val comboMode = lockStore?.getCombinationMode()?.storageKey ?: "and"
            val timeLockCfg = lockStore?.getTimeLockVaultConfig()
            val timeLockUnlockAt = if (
                activeLocks.contains(SelfControlLockType.TIME_LOCK_VAULT) &&
                timeLockCfg != null &&
                timeLockCfg.isConfigured
            ) {
                timeLockCfg.unlockAtTrustedMs.coerceAtLeast(0L)
            } else {
                0L
            }
            val emergencyLocks = SelfControlLockType.entries
                .filter { it.supportsEmergencyDelay && lockStore?.isEmergencyRecoveryRequested(it) == true }
                .map { it.storageKey }
                .sorted()

            val fingerprint = ActiveModesFingerprint(
                uid = uid,
                activeFortressId = activeFortress?.fortressId,
                activeFortressName = activeFortressName,
                activeFortressIsEmergency = activeFortressIsEmergency,
                activeFortressEndsAtWall = activeFortressEndsAtWall,
                isNightCurfewActive = snapshot.isNightCurfewActive,
                activeLockTypes = activeLockKeys,
                lockCombinationMode = comboMode,
                timeLockUnlockAtMs = timeLockUnlockAt,
                emergencyRecoveryLocks = emergencyLocks
            )
            val nowElapsed = safeElapsedRealtimeMs()
            if (shouldSkipSync(fingerprint, nowElapsed)) {
                Timber.tag(TAG).d("Skipping redundant ward active modes telemetry sync (unchanged within cooldown)")
                return@withLock Result.success(Unit)
            }

            val now = TrustedTimeProvider.currentTimeMillis(appContext)

            val payload = mapOf<String, Any?>(
                "wardActiveFortressId" to activeFortress?.fortressId,
                "wardActiveFortressName" to activeFortressName,
                "wardActiveFortressIsEmergency" to activeFortressIsEmergency,
                "wardActiveFortressEndsAtWall" to activeFortressEndsAtWall,
                "wardIsCurfewActiveNow" to snapshot.isNightCurfewActive,
                "wardActiveModesUpdatedAt" to now,
                "wardActiveLockTypes" to fingerprint.activeLockTypes,
                "wardLockCombinationMode" to fingerprint.lockCombinationMode,
                "wardTimeLockUnlockAtMs" to fingerprint.timeLockUnlockAtMs,
                "wardEmergencyRecoveryLocks" to fingerprint.emergencyRecoveryLocks
            )

            try {
                FirebaseFirestore.getInstance()
                    .collection("policies")
                    .document(uid)
                    .update(payload)
                    .await()
            } catch (e: FirebaseFirestoreException) {
                if (e.code == FirebaseFirestoreException.Code.NOT_FOUND) {
                    Timber.tag(TAG).d("Skipping ward active modes telemetry sync: policy document does not exist yet")
                    return@withLock Result.success(Unit)
                }
                throw e
            }

            lastSyncedFingerprint = fingerprint
            lastSyncedElapsedMs = nowElapsed

            Timber.tag(TAG).d(
                "Ward active modes telemetry synced (fortress=%s, curfew=%b)",
                activeFortress?.fortressId,
                snapshot.isNightCurfewActive
            )
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Non-critical ward active modes telemetry sync failed")
            Result.failure(e)
        }
    }
}
