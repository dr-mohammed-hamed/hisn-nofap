package com.drmohammed.antiporn.data.repository

import android.content.Context
import android.os.Build
import android.util.Log
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.cloud.auth.FirebaseAuthCoordinator
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.dao.DevicePolicyDao
import com.drmohammed.antiporn.data.local.db.dao.PartnerDao
import com.drmohammed.antiporn.data.local.db.entity.DevicePolicyEntity
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import timber.log.Timber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Repository responsible for Anonymous Authentication, Pairing Code generation,
 * and managing Guardian / Ward relationships both locally in SQLite and in Cloud Firestore.
 * Implements strict single-guardian enforcement and automated revocation recovery.
 */
open class AccountabilityRepository(
    context: Context,
    internal val partnerDao: PartnerDao = HisnRoomDatabase.getInstance(context).partnerDao(),
    internal val policyDao: DevicePolicyDao = HisnRoomDatabase.getInstance(context).devicePolicyDao()
) {

    internal val appContext = context.applicationContext
    internal val auth by lazy { FirebaseAuth.getInstance() }
    internal val firestore by lazy { FirebaseFirestore.getInstance() }

    val partnersFlow: Flow<List<PartnerEntity>> = partnerDao.getAllPartnersFlow()
    val guardiansFlow: Flow<List<PartnerEntity>> = partnerDao.getPartnersByRoleFlow(PartnerEntity.ROLE_GUARDIAN)
    val wardsFlow: Flow<List<PartnerEntity>> = partnerDao.getPartnersByRoleFlow(PartnerEntity.ROLE_WARD)

    internal val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    internal val syncPartnersMutex = Mutex()
    internal val capabilitiesSyncMutex = Mutex()
    internal val revocationMutex = Mutex()
    private val uidPersistLock = Any()
    private val _uidChangedFlow = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)
    open val uidChangedFlow: SharedFlow<Pair<String, String>> = _uidChangedFlow.asSharedFlow()
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val identityMigrator by lazy {
        AccountabilityIdentityMigrator(
            appContext = appContext,
            firestoreProvider = { firestore },
            partnerDao = partnerDao,
            policyDao = policyDao
        )
    }

    internal fun safeLog(priority: Int, message: String, throwable: Throwable? = null) {
        try {
            when (priority) {
                Log.DEBUG -> Log.d(TAG, message, throwable)
                Log.INFO -> Log.i(TAG, message, throwable)
                Log.WARN -> Log.w(TAG, message, throwable)
                else -> Log.e(TAG, message, throwable)
            }
        } catch (_: Throwable) {
            // JVM unit test fallback when android.util.Log is not mocked
        }
    }

    internal fun currentAuthUserOrNull() = try {
        auth.currentUser
    } catch (_: Throwable) {
        null
    }

    init {
        if (com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback == null) {
            com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator.onCapabilitiesChangedCallback = { ctx, recordTamper ->
                getInstance(ctx).syncWardCapabilitiesAsync(recordTamper)
            }
        }
    }

    suspend fun getOrCreateCurrentUid(): String = withContext(Dispatchers.IO) {
        val user = currentAuthUserOrNull()
        if (user != null) {
            persistUid(user.uid)
            com.drmohammed.antiporn.cloud.fcm.AntiPornFirebaseMessagingService.syncPersistedToken(appContext, user.uid)
            return@withContext user.uid
        }
        try {
            val uid = FirebaseAuthCoordinator.ensureSignedInUid(auth)
            if (!uid.isNullOrBlank()) {
                persistUid(uid)
                com.drmohammed.antiporn.cloud.fcm.AntiPornFirebaseMessagingService.syncPersistedToken(appContext, uid)
                return@withContext uid
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            safeLog(Log.WARN, "Anonymous auth unavailable, using persistent device UUID fallback: ${e.message}")
        }
        getCachedUid()
    }

    fun getCachedUid(): String {
        val authUid = currentAuthUserOrNull()?.uid
        if (!authUid.isNullOrBlank()) {
            persistUid(authUid)
            return authUid
        }
        var persistedUid = prefs.getString(KEY_PERSISTED_UID, null)
        if (persistedUid.isNullOrBlank()) {
            persistedUid = "dev_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20)
            persistUid(persistedUid)
        }
        return persistedUid
    }

    fun persistUid(uid: String) {
        var persistedNewUid = false
        var transitionedFrom: String? = null
        var stalePairingCode: String? = null
        var migrationSecret: String? = null

        synchronized(uidPersistLock) {
            val oldUid = prefs.getString(KEY_PERSISTED_UID, null)
            if (uid.isNotBlank() && oldUid != uid) {
                val editor = prefs.edit().putString(KEY_PERSISTED_UID, uid)
                if (!oldUid.isNullOrBlank()) {
                    stalePairingCode = prefs.getString(KEY_MY_PAIRING_CODE, null)
                    editor.remove(KEY_MY_PAIRING_CODE)
                    migrationSecret = consumePendingMigrationSecret(oldUid)
                    transitionedFrom = oldUid
                }
                editor.apply()
                persistedNewUid = true
            }
        }

        if (!persistedNewUid) return

        val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
        safeLog(Log.INFO, "Persisted synchronized UID: $maskedUid")

        val oldUid = transitionedFrom ?: return
        val maskedOldUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(oldUid)
        safeLog(Log.INFO, "UID transitioned from $maskedOldUid to $maskedUid. Invalidating old cached pairing code.")

        val capturedStaleCode = stalePairingCode
        val capturedMigrationSecret = migrationSecret
        if (!capturedStaleCode.isNullOrBlank() && capturedStaleCode != CODE_LOCKED) {
            com.drmohammed.antiporn.cloud.CloudSyncManager.clearStalePairingSessionIfMismatched(
                appContext,
                capturedStaleCode,
                uid
            )
        }
        _uidChangedFlow.tryEmit(oldUid to uid)

        repositoryScope.launch(Dispatchers.IO) {
            try {
                migrateUserIdentity(oldUid, uid, capturedMigrationSecret)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                safeLog(Log.WARN, "Identity migration after UID transition failed: ${e.message}")
            }

            if (!capturedStaleCode.isNullOrBlank() && capturedStaleCode != CODE_LOCKED) {
                try {
                    val activeSession = com.drmohammed.antiporn.cloud.CloudSyncManager.getActivePairingSession(appContext)
                    if (activeSession != null && activeSession.code == capturedStaleCode && activeSession.ownerUid != uid) {
                        com.drmohammed.antiporn.cloud.CloudSyncManager.cancelTemporaryPairingSession(
                            context = appContext,
                            code = capturedStaleCode,
                            expectedOwnerUid = activeSession.ownerUid,
                            evaluateAutoRollback = false
                        )
                    }
                    val deleted = withTimeoutOrNull(5_000L) {
                        firestore.collection("pairings").document(capturedStaleCode).delete().await()
                        true
                    }
                    if (deleted != true) {
                        safeLog(Log.WARN, "Timed out deleting stale pairing code after UID transition")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    safeLog(Log.WARN, "Best-effort cleanup of stale pairing code failed: ${e.message}")
                }
            }

            try {
                if (com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
                    PolicyRepository.getInstance(appContext).startFirestoreSync()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                safeLog(Log.WARN, "Could not re-attach policy Firestore listener after UID transition: ${e.message}")
            }
        }
    }

    /**
     * Generates and uploads a short-lived write-only migration secret while authenticated as [oldUid]
     * so the destination account can securely publish a forwarding alias in `/uid_mappings/{oldUid}`.
     */
    suspend fun prepareMigrationTokenForCurrentUser(oldUid: String) = withContext(Dispatchers.IO) {
        if (oldUid.isBlank() || oldUid.startsWith("dev_")) return@withContext
        if (currentAuthUserOrNull()?.uid != oldUid) return@withContext
        try {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val secret = bytes.joinToString("") { "%02x".format(it) }
            val expiresAt = TrustedTimeProvider.currentTimeMillis(appContext) + 5 * 60 * 1000L
            firestore.collection("uid_migration_tokens").document(oldUid)
                .set(
                    mapOf(
                        "secret" to secret,
                        "expiresAt" to expiresAt,
                        "ttlExpireAt" to com.google.firebase.Timestamp(java.util.Date(expiresAt))
                    )
                )
                .await()
            prefs.edit()
                .putString(KEY_PENDING_MIGRATION_OLD_UID, oldUid)
                .putString(KEY_PENDING_MIGRATION_SECRET, secret)
                .commit()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Failed preparing migration token for UID ${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(oldUid)}: ${e.message}")
        }
    }

    private fun consumePendingMigrationSecret(oldUid: String): String? {
        val storedOldUid = prefs.getString(KEY_PENDING_MIGRATION_OLD_UID, null)
        val secret = prefs.getString(KEY_PENDING_MIGRATION_SECRET, null)
        prefs.edit()
            .remove(KEY_PENDING_MIGRATION_OLD_UID)
            .remove(KEY_PENDING_MIGRATION_SECRET)
            .apply()
        return if (storedOldUid == oldUid && !secret.isNullOrBlank()) secret else null
    }

    /**
     * Migrates user identity in Firestore from [oldUid] to [newUid].
     */
    suspend fun migrateUserIdentity(oldUid: String, newUid: String, migrationSecret: String? = null) =
        identityMigrator.migrateUserIdentity(oldUid, newUid, migrationSecret)

    /**
     * Resolves the active UID for a partner, healing stale references caused by identity migrations.
     */
    suspend fun resolveActivePartnerUid(partnerUid: String, pairingCode: String? = null): String =
        identityMigrator.resolveActivePartnerUid(partnerUid, pairingCode)

    /**
     * Synchronously checks whether this device is currently under active guardian supervision.
     */
    fun isSupervised(): Boolean {
        val policy = policyDao.getDevicePolicyBlocking()?.toBundle()
        return policy?.isEffectivelySupervised == true
    }

    /**
     * Gets or generates the device's persistent 6-character pairing code.
     * If the device is currently supervised, returns LOCKED and hides code from cloud discovery.
     * Automatically resolves collisions and self-heals permissions if the code belongs to another UID.
     */
    open suspend fun getOrCreateMyPairingCode(): String = withContext(Dispatchers.IO) {
        val currentPolicy = policyDao.getDevicePolicyBlocking()?.toBundle() ?: DevicePolicyBundle.defaultPolicy()
        if (currentPolicy.isEffectivelySupervised) {
            return@withContext CODE_LOCKED
        }

        val uid = getOrCreateCurrentUid()
        if (currentAuthUserOrNull() == null) {
            safeLog(Log.WARN, "Device currently unauthenticated; cannot publish pairing code to cloud")
            throw IllegalStateException(appContext.getString(R.string.error_pairing_code_publish_failed))
        }

        var code = prefs.getString(KEY_MY_PAIRING_CODE, null)
        var registered = false
        var attempts = 0
        var lastError: Exception? = null
        val deviceName = getMyDisplayName()

        while (!registered && attempts < 3) {
            attempts++
            if (code.isNullOrBlank()) {
                code = generateRandomCode()
            }
            val currentCode = code

            try {
                var currentLocalPolicy = policyDao.getDevicePolicyBlocking()?.toBundle() ?: DevicePolicyBundle.defaultPolicy()
                if (!currentLocalPolicy.isSupervised &&
                    currentLocalPolicy.guardianUid.isNullOrBlank() &&
                    !currentLocalPolicy.hasAllSelfControlPermissionsEnabled()
                ) {
                    currentLocalPolicy = currentLocalPolicy.withAllSelfControlPermissionsEnabled()
                    PolicyRepository.getInstance(appContext).updateLocalPolicyWithoutEnforcingAndFlush(currentLocalPolicy)
                }
                val publishedExpiresAt: Long? = withTimeout(15_000L) {
                    if (attempts == 1) {
                        try {
                            val seeded = withTimeoutOrNull(6_000L) {
                                firestore.collection("policies").document(uid)
                                    .set(currentLocalPolicy.toMap(), SetOptions.merge()).await()
                                true
                            }
                            if (seeded == true) {
                                Timber.tag(TAG).d(
                                    "Ensured base policy document in Firestore for UID %s",
                                    com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
                                )
                            } else {
                                Timber.tag(TAG).w("Timed out seeding base policy document in Firestore; continuing pairing")
                            }
                        } catch (policyEx: Exception) {
                            if (policyEx is CancellationException) throw policyEx
                            Timber.tag(TAG).w(policyEx, "Non-critical: base policy document seed skipped: %s", policyEx.message)
                        }
                    }
                    val existingDoc = firestore.collection("pairings").document(currentCode).get().await()

                    if (existingDoc.exists()) {
                        val existingOwner = existingDoc.getString("ownerUid")
                        if (!existingOwner.isNullOrBlank() && existingOwner != uid) {
                            val maskedCode = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(currentCode)
                            val maskedExisting = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(existingOwner)
                            val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
                            Log.w(TAG, "Pairing code $maskedCode already owned by $maskedExisting (not current $maskedUid). Rotating...")
                            return@withTimeout null
                        }
                    }

                    val now = TrustedTimeProvider.currentTimeMillis(appContext)
                    val expiresAt = now + 15 * 60 * 1000L
                    val pairingDoc = mapOf(
                        "pairingCode" to currentCode,
                        "ownerUid" to uid,
                        "ownerName" to deviceName,
                        "status" to "PENDING",
                        "used" to false,
                        "policyVersion" to currentLocalPolicy.version,
                        "createdAt" to now,
                        "expiresAt" to expiresAt,
                        "ttlExpireAt" to com.google.firebase.Timestamp(java.util.Date(expiresAt))
                    )

                    firestore.collection("pairings").document(currentCode).set(pairingDoc).await()
                    expiresAt
                }

                if (publishedExpiresAt == null) {
                    prefs.edit().remove(KEY_MY_PAIRING_CODE).apply()
                    code = null
                    continue
                }

                prefs.edit().putString(KEY_MY_PAIRING_CODE, currentCode).apply()
                com.drmohammed.antiporn.cloud.CloudSyncManager.startTemporaryPairingSession(
                    context = appContext,
                    code = currentCode,
                    expiresAt = publishedExpiresAt,
                    ownerUid = uid
                )
                registered = true
                val maskedCode = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(currentCode)
                val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
                val maskedName = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(deviceName)
                Timber.tag(TAG).i("Successfully registered pairing code %s for UID %s (name: %s, policyVersion: %d)", maskedCode, maskedUid, maskedName, currentLocalPolicy.version)
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "CODE_REGISTERED",
                    isSuccess = true,
                    details = "code=$maskedCode, uid=$maskedUid, version=${currentLocalPolicy.version}"
                )

                AppInventoryManager.getInstance(appContext).syncInventoryToCloudAsync()
            } catch (e: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                lastError = e
                Log.e(TAG, "Timed out publishing pairing code to Firestore", e)
                break
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
                if (e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                    Log.w(TAG, "Permission denied for pairing code ${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(currentCode)} (stale or conflicting ownership). Rotating...")
                    prefs.edit().remove(KEY_MY_PAIRING_CODE).apply()
                    code = null
                } else {
                    Log.e(TAG, "Error publishing pairing code to Firestore", e)
                    break
                }
            }
        }

        if (!registered || code.isNullOrBlank()) {
            throw IllegalStateException(
                appContext.getString(R.string.error_pairing_code_publish_failed),
                lastError
            )
        }
        code
    }

    /**
     * Pairs with a partner by looking up their 6-digit pairing code in Firestore.
     * Enforces strict single-guardian lock: prevents linking if target or local device is already supervised.
     * @param code The 6-digit pairing code entered by the user.
     * @param role The role to assign: "GUARDIAN" (they protect me) or "WARD" (I protect them).
     */
    suspend fun pairWithCode(code: String, role: String): Result<PartnerEntity> = withContext(Dispatchers.IO) {
        try {
            val localized = appContext.withAppLocale()
            val cleanCode = code.trim().uppercase()
            val myUid = getOrCreateCurrentUid()

            val snapshot = firestore.collection("pairings").document(cleanCode).get().await()
            if (!snapshot.exists()) {
                return@withContext Result.failure(IllegalArgumentException(localized.getString(R.string.error_pairing_code_not_found)))
            }

            val status = snapshot.getString("status") ?: ""
            val used = snapshot.getBoolean("used") ?: false
            val expiresAt = snapshot.getLong("expiresAt") ?: 0L
            val now = TrustedTimeProvider.currentTimeMillis(appContext)
            val pairedGuardian = snapshot.getString("pairedGuardianUid")
            val isAlreadyClaimedByMe = (status == "LOCKED" || used) && pairedGuardian == myUid

            if ((status == "LOCKED" || used) && !isAlreadyClaimedByMe) {
                return@withContext Result.failure(IllegalStateException(localized.getString(R.string.error_pairing_code_already_used)))
            }
            if (expiresAt > 0L && now > expiresAt) {
                return@withContext Result.failure(IllegalStateException(localized.getString(R.string.error_pairing_code_expired)))
            }

            val targetUid = snapshot.getString("ownerUid")?.takeIf { it.isNotBlank() } ?: return@withContext Result.failure(
                IllegalStateException(localized.getString(R.string.error_pairing_code_incomplete))
            )
            val defaultNameRes = if (role == PartnerEntity.ROLE_WARD) {
                R.string.ward_default_name
            } else {
                R.string.partner_default_name
            }
            val targetName = snapshot.getString("ownerName")?.takeIf { it.isNotBlank() }
                ?: localized.getString(defaultNameRes)

            if (targetUid == myUid) {
                return@withContext Result.failure(IllegalArgumentException(localized.getString(R.string.error_cannot_pair_self)))
            }

            val myDeviceName = getMyDisplayName()

            if (role == PartnerEntity.ROLE_WARD) {
                // I am protecting targetUid (targetUid is my WARD, I am their GUARDIAN)
                // 1. Lock pairing code first to verify validity and claim code atomically (idempotent for claiming guardian)
                if (!isAlreadyClaimedByMe) {
                    try {
                        firestore.collection("pairings").document(cleanCode).update(
                            mapOf("status" to "LOCKED", "used" to true, "pairedGuardianUid" to myUid)
                        ).await()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Timber.tag(TAG).e(e, "Failed locking pairing code in Firestore: %s", e.message)
                        return@withContext Result.failure(IllegalStateException(localized.getString(R.string.error_pairing_code_already_used)))
                    }
                }

                // 2. Perform atomic guardianship merge into ward's policy document
                // This updates ONLY the guardianship metadata fields without overwriting
                // pre-existing custom blocked/allowed websites or filter modes created by the ward.
                val pairingPolicyVersion = snapshot.getLong("policyVersion") ?: 1L
                val targetVersion = maxOf(1L, pairingPolicyVersion) + 1L
                val guardianshipUpdates = mapOf<String, Any>(
                    "guardianUid" to myUid,
                    "guardianName" to myDeviceName,
                    "isSupervised" to true,
                    "isSelfControlAllowed" to true,
                    "selfControlCurfewAllowed" to true,
                    "selfControlWebAllowed" to true,
                    "selfControlAppsAllowed" to true,
                    "selfControlWaqfaAllowed" to true,
                    "selfControlPageShieldAllowed" to true,
                    "selfControlWordShieldAllowed" to true,
                    "selfControlHiddenBrowserAllowed" to true,
                    "selfControlNewAppsAllowed" to true,
                    "selfControlFortressesAllowed" to true,
                    "selfControlFortressUnlockAllowed" to true,
                    "selfControlOtherSettingsAllowed" to true,
                    "selfControlLockSettingsAllowed" to true,
                    "pairingCode" to cleanCode,
                    "version" to targetVersion,
                    "updatedAt" to TrustedTimeProvider.currentTimeMillis(appContext)
                )
                try {
                    firestore.collection("policies").document(targetUid)
                        .set(guardianshipUpdates, SetOptions.merge())
                        .await()
                    Timber.tag(TAG).i("Successfully performed atomic guardianship merge for ward UID: %s", com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetUid))
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.tag(TAG).e(e, "Failed merging guardianship into ward policy: %s", e.message)
                    val userFacingError = if (e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                        IllegalStateException(localized.getString(R.string.error_ward_already_has_guardian), e)
                    } else {
                        toUserFacingPairingException(e, localized)
                    }
                    return@withContext Result.failure(userFacingError)
                }
            } else if (role == PartnerEntity.ROLE_GUARDIAN) {
                // Target is protecting ME (Target is my GUARDIAN, I am their WARD)
                val myPolicyDoc = try {
                    firestore.collection("policies").document(myUid).get().await()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "My policy doc not readable or doesn't exist yet: ${e.message}")
                    null
                }
                val existingGuardian = myPolicyDoc?.getString("guardianUid")
                val isAlreadySupervised = myPolicyDoc?.getBoolean("isSupervised") ?: (!existingGuardian.isNullOrBlank())

                if (isAlreadySupervised && !existingGuardian.isNullOrBlank() && existingGuardian != targetUid) {
                    return@withContext Result.failure(IllegalStateException(localized.getString(R.string.error_already_supervised)))
                }

                val currentVersion = myPolicyDoc?.getLong("version") ?: 1L
                val basePolicy = myPolicyDoc?.data?.let { DevicePolicyBundle.fromMap(it) }
                    ?: policyDao.getDevicePolicyBlocking()?.toBundle()
                    ?: DevicePolicyBundle.defaultPolicy()

                val isSameExistingGuardian = isAlreadySupervised && existingGuardian == targetUid
                val normalizedBase = if (isSameExistingGuardian) basePolicy else basePolicy.withAllSelfControlPermissionsEnabled()
                val updatedMyPolicy = normalizedBase
                    .copy(
                        guardianUid = targetUid,
                        guardianName = targetName,
                        isSupervised = true,
                        version = currentVersion + 1,
                        updatedAt = TrustedTimeProvider.currentTimeMillis(appContext)
                    )
                firestore.collection("policies").document(myUid).set(updatedMyPolicy.toMap(), SetOptions.merge()).await()
                policyDao.saveDevicePolicyBlocking(DevicePolicyEntity.fromBundle(updatedMyPolicy))
                PolicyRepository.getInstance(appContext).updateLocalPolicyAndEnforce(updatedMyPolicy)
                try {
                    firestore.collection("pairings").document(cleanCode).update(
                        mapOf("status" to "LOCKED", "used" to true, "pairedGuardianUid" to targetUid)
                    ).await()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Pairing code lock warning for guardian role: ${e.message}")
                }
            }

            val partner = PartnerEntity(
                id = targetUid,
                pairingCode = cleanCode,
                displayName = targetName,
                role = role,
                status = PartnerEntity.STATUS_ACTIVE,
                createdAt = TrustedTimeProvider.currentTimeMillis(appContext),
                lastSyncAt = TrustedTimeProvider.currentTimeMillis(appContext)
            )

            // Save relation in Firestore
            val relationData = mapOf(
                "partnerUid" to targetUid,
                "partnerName" to targetName,
                "role" to role,
                "pairingCode" to cleanCode,
                "pairedAt" to TrustedTimeProvider.currentTimeMillis(appContext)
            )
            firestore.collection("users").document(myUid)
                .collection("partners").document(partnerCloudDocId(targetUid, role))
                .set(relationData)
                .await()

            // Save locally in SQLite and clear any historical teardown markers/tombstones for this ward
            partnerDao.savePartnerBlocking(partner)
            if (role == PartnerEntity.ROLE_WARD) {
                clearPendingGuardianTeardownMarker(targetUid)
                removeTombstonedTeardownWards(listOf(targetUid))
                clearWardPolicyBackoff(targetUid)
            }

            // Confirm cloud sync permanently enabled upon successful pairing
            com.drmohammed.antiporn.cloud.CloudSyncManager.confirmPairingSuccess(appContext)

            val maskedTargetUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetUid)
            val maskedTargetName = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetName)
            Log.i(TAG, "Successfully paired with $maskedTargetName ($maskedTargetUid) as $role under strict single guardian lock")
            com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                appContext,
                "PAIR_SUCCESS",
                isSuccess = true,
                details = "targetUid=$maskedTargetUid, role=$role"
            )
            Result.success(partner)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Timber.tag(TAG).e(e, "Error during pairing (masked=%s)", com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(code))
            com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                appContext,
                "PAIR_FAILED",
                isSuccess = false,
                details = "role=$role",
                error = e.message
            )
            Result.failure(toUserFacingPairingException(e, appContext.withAppLocale()))
        }
    }

    private fun toUserFacingPairingException(e: Exception, localized: Context): Exception {
        val isConnectivityFailure = e is java.io.IOException ||
            e is com.google.firebase.FirebaseNetworkException ||
            e is TimeoutCancellationException ||
            (e is FirebaseFirestoreException && (
                e.code == FirebaseFirestoreException.Code.UNAVAILABLE ||
                    e.code == FirebaseFirestoreException.Code.DEADLINE_EXCEEDED
                ))
        return if (isConnectivityFailure) {
            IllegalStateException(localized.getString(R.string.error_pairing_network_unavailable), e)
        } else {
            IllegalStateException(localized.getString(R.string.error_unknown), e)
        }
    }

    /**
     * Revokes supervision over a ward device with server-verified outcome semantics.
     *
     * Requires active connectivity, refreshes Firebase Auth token best-effort, and reads/writes
     * `/policies/{targetUid}` explicitly against [Source.SERVER] with a strict timeout.
     * Never treats [FirebaseFirestoreException.Code.PERMISSION_DENIED] as silently detached or
     * deletes the guardian's partner record without explicit user confirmation.
     */
    open suspend fun revokeSupervisionWithOutcome(wardUid: String): SupervisionRevocationOutcome =
        withContext(Dispatchers.IO) {
            val maskedWardUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(wardUid)
            if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
                Timber.tag(TAG).w("Aborting supervision revoke for %s: device is offline", maskedWardUid)
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "SUPERVISION_REVOKE_FAILED",
                    isSuccess = false,
                    details = "wardUid=$maskedWardUid",
                    error = "OFFLINE"
                )
                return@withContext SupervisionRevocationOutcome.Failed(
                    AccountabilityUserMessageException(
                        messageRes = R.string.error_revoke_offline,
                        resolvedMessage = runCatching {
                            appContext.withAppLocale().getString(R.string.error_revoke_offline)
                        }.getOrNull()
                    )
                )
            }

            try {
                try {
                    withTimeout(10_000L) {
                        currentAuthUserOrNull()?.getIdToken(true)?.await()
                    }
                } catch (e: TimeoutCancellationException) {
                    coroutineContext.ensureActive()
                    Timber.tag(TAG).w(e, "Auth token refresh timed out prior to revoking ward %s", maskedWardUid)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Non-fatal auth token refresh failure prior to revoking ward %s", maskedWardUid)
                }

                val myUid = getOrCreateCurrentUid()

                // Resolve active UID in case ward migrated (e.g. from initial anonymous setup to Google)
                val partner = partnerDao.getPartnerByIdAndRoleBlocking(wardUid, PartnerEntity.ROLE_WARD)
                val resolvedActiveUid = try {
                    withTimeout(5_000L) {
                        resolveActivePartnerUid(wardUid, partner?.pairingCode)
                    }
                } catch (e: TimeoutCancellationException) {
                    coroutineContext.ensureActive()
                    Timber.tag(TAG).w(e, "Alias resolution timed out prior to revoking ward %s", maskedWardUid)
                    ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Alias resolution warning prior to revoking ward %s", maskedWardUid)
                    ""
                }
                val targetUids = linkedSetOf(wardUid)
                if (resolvedActiveUid.isNotBlank()) {
                    targetUids.add(resolvedActiveUid)
                }

                val revokedTargets = mutableSetOf<String>()
                var sawPermissionDenied = false
                var firstRemoteFailure: Exception? = null

                for (targetUid in targetUids) {
                    val maskedTarget = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetUid)
                    try {
                        withTimeout(15_000L) {
                            val docRef = firestore.collection("policies").document(targetUid)
                            val policyDoc = docRef.get(Source.SERVER).await()
                            if (!policyDoc.exists()) {
                                Timber.tag(TAG).i(
                                    "Policy doc absent on server for ward UID %s; treating as cleanly detached",
                                    maskedTarget
                                )
                            } else {
                                val currentVersion = policyDoc.getLong("version") ?: 1L
                                val existingPolicy = policyDoc.data?.let { raw ->
                                    runCatching { DevicePolicyBundle.fromMap(raw) }
                                        .onFailure {
                                            Timber.tag(TAG).w(
                                                it,
                                                "Malformed policy doc for %s during revoke; using defaults",
                                                maskedTarget
                                            )
                                        }
                                        .getOrNull()
                                }
                                val safeDefaultPolicy = buildPostSupervisionPolicy(
                                    existingPolicy = existingPolicy,
                                    nextVersion = saturatingNext(currentVersion),
                                    now = TrustedTimeProvider.currentTimeMillis(appContext)
                                )
                                docRef.set(safeDefaultPolicy.toMap(), SetOptions.merge()).await()
                                Timber.tag(TAG).i(
                                    "Revoked cloud policy on server for ward UID %s (v%d)",
                                    maskedTarget,
                                    safeDefaultPolicy.version
                                )
                            }
                        }
                        revokedTargets.add(targetUid)
                    } catch (e: TimeoutCancellationException) {
                        coroutineContext.ensureActive()
                        Timber.tag(TAG).e(e, "Policy doc revocation timed out for UID %s", maskedTarget)
                        if (firstRemoteFailure == null) firstRemoteFailure = e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val firestoreCode = (e as? FirebaseFirestoreException)?.code
                        when (firestoreCode) {
                            FirebaseFirestoreException.Code.NOT_FOUND -> {
                                revokedTargets.add(targetUid)
                                Timber.tag(TAG).w(
                                    "Policy doc NOT_FOUND on server for UID %s; treating as cleanly detached",
                                    maskedTarget
                                )
                            }
                            FirebaseFirestoreException.Code.PERMISSION_DENIED -> {
                                sawPermissionDenied = true
                                Timber.tag(TAG).w(
                                    e,
                                    "Policy doc revocation returned PERMISSION_DENIED for UID %s; keeping partner record pending confirmation",
                                    maskedTarget
                                )
                                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                                    appContext,
                                    "SUPERVISION_REVOKE_PERMISSION_DENIED",
                                    isSuccess = false,
                                    details = "target=$maskedTarget",
                                    error = "PERMISSION_DENIED"
                                )
                            }
                            else -> {
                                Timber.tag(TAG).e(e, "Policy doc revocation failed for UID %s", maskedTarget)
                                if (firstRemoteFailure == null) firstRemoteFailure = e
                            }
                        }
                    }
                }

                val isRevocationVerified = AccountabilityErrorResolver.isAuthoritativeRevocationVerified(
                    originalWardUid = wardUid,
                    resolvedActiveUid = resolvedActiveUid,
                    targetUids = targetUids,
                    revokedTargets = revokedTargets,
                    hasTransientFailure = firstRemoteFailure != null
                )
                if (isRevocationVerified) {
                    for (targetUid in targetUids) {
                        val maskedTarget = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetUid)
                        try {
                            withTimeout(10_000L) {
                                deleteCloudPartnerDocSafely(myUid, targetUid, PartnerEntity.ROLE_WARD)
                            }
                        } catch (e: TimeoutCancellationException) {
                            coroutineContext.ensureActive()
                            Timber.tag(TAG).w(e, "Cloud partner relation delete timed out for UID %s", maskedTarget)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Cloud partner relation delete warning for UID %s", maskedTarget)
                        }
                        partnerDao.deletePartnerByIdAndRoleBlocking(targetUid, PartnerEntity.ROLE_WARD)
                        clearPendingGuardianTeardownMarker(targetUid)
                    }

                    val maskedTargets = targetUids.joinToString(",") {
                        com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(it)
                    }
                    Timber.tag(TAG).i("Successfully revoked supervision on server for ward targets: %s", maskedTargets)
                    com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                        appContext,
                        "SUPERVISION_REVOKED_BY_GUARDIAN",
                        isSuccess = true,
                        details = "targets=$maskedTargets"
                    )
                    com.drmohammed.antiporn.cloud.CloudSyncManager.checkAndAutoRollbackIfUnsupervised(appContext)
                    return@withContext SupervisionRevocationOutcome.RevokedOnServer
                }

                if (firstRemoteFailure != null) {
                    val failureCode = (firstRemoteFailure as? FirebaseFirestoreException)?.code?.name
                        ?: firstRemoteFailure::class.java.simpleName
                    com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                        appContext,
                        "SUPERVISION_REVOKE_FAILED",
                        isSuccess = false,
                        details = "wardUid=$maskedWardUid",
                        error = failureCode
                    )
                    return@withContext SupervisionRevocationOutcome.Failed(firstRemoteFailure)
                }

                if (sawPermissionDenied) {
                    val activeTargetUid = resolvedActiveUid.ifBlank { wardUid }
                    return@withContext SupervisionRevocationOutcome.UnverifiedPermissionDenied(activeTargetUid)
                }

                SupervisionRevocationOutcome.Failed(IllegalStateException("Revoke failed"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error revoking supervision for ward %s", maskedWardUid)
                val errorCode = (e as? FirebaseFirestoreException)?.code?.name
                    ?: e::class.java.simpleName.ifBlank { "UNKNOWN" }
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "SUPERVISION_REVOKE_FAILED",
                    isSuccess = false,
                    details = "wardUid=$maskedWardUid",
                    error = errorCode
                )
                SupervisionRevocationOutcome.Failed(e)
            }
        }

    /**
     * Revokes supervision over a ward device, delegating to [revokeSupervisionWithOutcome].
     * Returns [Result.success] strictly when server revocation is verified.
     */
    suspend fun revokeSupervision(wardUid: String): Result<Unit> {
        return when (val outcome = revokeSupervisionWithOutcome(wardUid)) {
            is SupervisionRevocationOutcome.RevokedOnServer -> Result.success(Unit)
            is SupervisionRevocationOutcome.UnverifiedPermissionDenied -> Result.failure(
                AccountabilityUserMessageException(
                    messageRes = R.string.dialog_revoke_unverified_title,
                    resolvedMessage = runCatching {
                        appContext.withAppLocale().getString(R.string.dialog_revoke_unverified_title)
                    }.getOrNull()
                )
            )
            is SupervisionRevocationOutcome.Failed -> Result.failure(outcome.cause)
        }
    }

    /**
     * Removes a ward from the Guardian's own cloud and local partner lists ONLY, without
     * modifying or claiming server revocation of the ward's remote policy document.
     * Invoked strictly after explicit Guardian confirmation following an unverified revoke.
     */
    open suspend fun removeWardFromGuardianListOnly(wardUid: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val maskedWardUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(wardUid)
            if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
                Timber.tag(TAG).w("Aborting list-only removal for %s: device is offline", maskedWardUid)
                return@withContext Result.failure(
                    AccountabilityUserMessageException(
                        messageRes = R.string.error_revoke_offline,
                        resolvedMessage = runCatching {
                            appContext.withAppLocale().getString(R.string.error_revoke_offline)
                        }.getOrNull()
                    )
                )
            }
            try {
                val myUid = try {
                    getOrCreateCurrentUid()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Falling back to cached UID during list-only removal for %s", maskedWardUid)
                    getCachedUid()
                }
                if (myUid.isNullOrBlank()) {
                    return@withContext Result.failure(
                        AccountabilityUserMessageException(
                            messageRes = R.string.error_unknown,
                            resolvedMessage = runCatching {
                                appContext.withAppLocale().getString(R.string.error_unknown)
                            }.getOrNull()
                        )
                    )
                }
                val partner = partnerDao.getPartnerByIdAndRoleBlocking(wardUid, PartnerEntity.ROLE_WARD)
                val resolvedActiveUid = try {
                    withTimeout(5_000L) {
                        resolveActivePartnerUid(wardUid, partner?.pairingCode)
                    }
                } catch (e: TimeoutCancellationException) {
                    coroutineContext.ensureActive()
                    ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Alias resolution skipped during list-only removal for %s", maskedWardUid)
                    ""
                }

                val targetUids = linkedSetOf(wardUid)
                if (resolvedActiveUid.isNotBlank()) {
                    targetUids.add(resolvedActiveUid)
                }

                var firstCloudFailure: Exception? = null
                val deletedTargets = mutableListOf<String>()
                for (targetUid in targetUids) {
                    val maskedTarget = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(targetUid)
                    val cloudDeleteSucceeded = try {
                        withTimeout(10_000L) {
                            deleteCloudPartnerDocSafely(myUid, targetUid, PartnerEntity.ROLE_WARD)
                        }
                        true
                    } catch (e: TimeoutCancellationException) {
                        coroutineContext.ensureActive()
                        Timber.tag(TAG).w(e, "Cloud partner delete timed out during list-only removal for %s", maskedTarget)
                        if (firstCloudFailure == null) firstCloudFailure = e
                        false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val isNotFound = (e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.NOT_FOUND
                        if (isNotFound) {
                            true
                        } else {
                            Timber.tag(TAG).w(e, "Cloud partner delete failed during list-only removal for %s", maskedTarget)
                            if (firstCloudFailure == null) firstCloudFailure = e
                            false
                        }
                    }
                    if (cloudDeleteSucceeded) {
                        partnerDao.deletePartnerByIdAndRoleBlocking(targetUid, PartnerEntity.ROLE_WARD)
                        clearPendingGuardianTeardownMarker(targetUid)
                        deletedTargets.add(targetUid)
                    }
                }

                if (firstCloudFailure != null) {
                    val maskedTargets = targetUids.joinToString(",") {
                        com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(it)
                    }
                    com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                        appContext,
                        "WARD_REMOVE_LOCAL_LIST_ONLY_FAILED",
                        isSuccess = false,
                        details = "targets=$maskedTargets",
                        error = (firstCloudFailure as? FirebaseFirestoreException)?.code?.name
                            ?: firstCloudFailure::class.java.simpleName
                    )
                    return@withContext Result.failure(firstCloudFailure)
                }

                val maskedTargets = deletedTargets.joinToString(",") {
                    com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(it)
                }
                Timber.tag(TAG).i("Removed ward from guardian list only: %s", maskedTargets)
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "WARD_REMOVED_LOCAL_LIST_ONLY",
                    isSuccess = true,
                    details = "targets=$maskedTargets"
                )
                com.drmohammed.antiporn.cloud.CloudSyncManager.checkAndAutoRollbackIfUnsupervised(appContext)
                Result.success(Unit)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error removing ward %s from guardian list only", maskedWardUid)
                Result.failure(e)
            }
        }

    /**
     * Handles local restoration when a ward device receives a policy update
     * indicating that supervision has been revoked by the Guardian.
     * Deletes local guardian records, burns the old pairing code,
     * generates a fresh random pairing code, and registers it in Firestore.
     */
    suspend fun onSupervisionRevokedLocally() = withContext(Dispatchers.IO) {
        revocationMutex.withLock {
            try {
                // Rule A5: Always release Guardian Approval locks, grants, and sync bridge on supervision end
                val koin = org.koin.core.context.GlobalContext.getOrNull()
                runCatching { koin?.getOrNull<UnlockRequestSyncBridge>()?.stop() }
                    .onFailure { safeLog(Log.WARN, "Failed stopping UnlockRequestSyncBridge: ${it.message}") }
                runCatching {
                    koin?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                        ?.releaseAllGuardianApprovalLocks()
                }.onFailure { safeLog(Log.WARN, "Failed releasing guardian approval locks: ${it.message}") }
                runCatching {
                    koin?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalGrantStore>()
                        ?.clearAll()
                }.onFailure { safeLog(Log.WARN, "Failed clearing guardian approval grants: ${it.message}") }

                // 1. Delete all guardian records locally first so offline/unauthenticated revocation never fails
                val guardians = partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_GUARDIAN)
                val currentCode = prefs.getString(KEY_MY_PAIRING_CODE, null)
                val isCloudEnabled = com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)
                val hasPendingTeardownAck = com.drmohammed.antiporn.cloud.CloudSyncManager.hasPendingCloudTeardownAck(appContext)
                if (guardians.isEmpty() && (
                        (!currentCode.isNullOrBlank() && currentCode != CODE_LOCKED) ||
                            (currentCode == null && !isCloudEnabled && !hasPendingTeardownAck)
                        )
                ) {
                    safeLog(Log.DEBUG, "Local supervision already revoked, skipping redundant cycle")
                    return@withContext
                }

                for (guardian in guardians) {
                    partnerDao.deletePartnerByIdAndRoleBlocking(guardian.id, PartnerEntity.ROLE_GUARDIAN)
                }

                val oldCode = prefs.getString(KEY_MY_PAIRING_CODE, null)
                prefs.edit().remove(KEY_MY_PAIRING_CODE).apply()

                val resolvedUid = runCatching { getOrCreateCurrentUid() }.getOrNull()
                val hasAuthUser = currentAuthUserOrNull() != null
                if (!resolvedUid.isNullOrBlank() && (!resolvedUid.startsWith("dev_") || hasAuthUser)) {
                    for (guardian in guardians) {
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                deleteCloudPartnerDocSafely(resolvedUid, guardian.id, PartnerEntity.ROLE_GUARDIAN)
                            }
                            safeLog(
                                Log.DEBUG,
                                "Pruned revoked guardian ${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(guardian.id)} from cloud /users/${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(resolvedUid)}/partners"
                            )
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            safeLog(Log.WARN, "Failed pruning revoked guardian from cloud: ${e.message}")
                        }
                    }
                    if (!oldCode.isNullOrBlank() && oldCode != CODE_LOCKED) {
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                firestore.collection("pairings").document(oldCode).delete().await()
                            }
                            safeLog(Log.DEBUG, "Deleted old pairing code ${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(oldCode)} from Firestore")
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            safeLog(Log.WARN, "Old pairing code delete non-critical: ${e.message}")
                        }
                    }
                }

                // 2. Zero-Cloud by Default: Flush Room so rollback sees the latest unsupervised policy, then roll back synchronously
                runCatching { PolicyRepository.getInstance(appContext).flushPendingPersistence() }
                    .onFailure { safeLog(Log.WARN, "Failed flushing Room before zero-cloud rollback: ${it.message}") }
                com.drmohammed.antiporn.cloud.CloudSyncManager.checkAndAutoRollbackIfUnsupervisedSuspend(appContext)

                val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(resolvedUid ?: getCachedUid())
                safeLog(Log.INFO, "Successfully processed local revocation: cleared pairing code and rolled back to offline mode for UID $maskedUid")
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "SUPERVISION_REVOKED_ZERO_CLOUD_ROLLBACK",
                    isSuccess = true,
                    details = "uid=$maskedUid, rolledBackToOffline=true"
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                safeLog(Log.ERROR, "Error executing local supervision revocation cleanup", e)
                com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                    appContext,
                    "CODE_REGENERATION_FAILED",
                    isSuccess = false,
                    details = "uid=${com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(getCachedUid())}",
                    error = e.message
                )
            }
        }
    }

    /**
     * Checks cloud policy against local database state on app startup or resume.
     * If the local device is marked supervised, but cloud policy indicates that supervision
     * has been revoked (isSupervised = false or guardianUid is null), automatically self-heals
     * by triggering local revocation cleanup, releasing system restrictions, and generating a new pairing code.
     */
    suspend fun checkAndSelfHealSupervisionStatus(): Boolean = withContext(Dispatchers.IO) {
        try {
            val localPolicy = policyDao.getDevicePolicyBlocking()?.toBundle()
            val isLocallySupervised = localPolicy?.isEffectivelySupervised == true ||
                partnerDao.getPartnersByRoleBlocking(PartnerEntity.ROLE_GUARDIAN).isNotEmpty()

            if (!isLocallySupervised) {
                return@withContext false
            }

            val uid = getOrCreateCurrentUid()
            if (uid.startsWith("dev_") && currentAuthUserOrNull() == null) {
                return@withContext false
            }

            val cloudSnapshot = firestore.collection("policies").document(uid).get(Source.SERVER).await()
            val cloudData = cloudSnapshot.data
            if (cloudSnapshot.exists() && cloudData != null) {
                val cloudPolicy = runCatching { DevicePolicyBundle.fromMap(cloudData) }
                    .onFailure { Timber.tag(TAG).w(it, "[SelfHealing] Malformed cloud policy payload; skipping self-heal") }
                    .getOrNull() ?: return@withContext false
                val hasExplicitSupervisionFields = cloudData.containsKey("isSupervised") || cloudData.containsKey("guardianUid")
                val isCloudSupervised = cloudPolicy.isEffectivelySupervised

                if (hasExplicitSupervisionFields && !isCloudSupervised) {
                    val policyRepo = PolicyRepository.getInstance(appContext)
                    val baseLocal = if (policyRepo.isInitialPolicyLoaded) {
                        policyRepo.getCurrentPolicy()
                    } else {
                        localPolicy ?: policyRepo.getCurrentPolicy()
                    }
                    Timber.tag(TAG).i(
                        "[SelfHealing] Desync detected! Device locally marked supervised, but cloud policy is unsupervised (cloudV=%d, localV=%d). Self-healing now...",
                        cloudPolicy.version,
                        baseLocal.version
                    )
                    val now = maxOf(
                        TrustedTimeProvider.currentTimeMillis(appContext),
                        saturatingNext(baseLocal.updatedAt)
                    )
                    val nextVersion = saturatingNext(maxOf(cloudPolicy.version, baseLocal.version))
                    val healedPolicy = buildLocalPreservingUnsupervisedPolicy(
                        localPolicy = baseLocal,
                        nextVersion = nextVersion,
                        now = now,
                        breakoutStatus = cloudPolicy.breakoutStatus?.takeIf {
                            it == DevicePolicyBundle.BREAKOUT_STATUS_COMPLETED
                        }
                    )
                    val adopted = policyRepo.updateLocalPolicyAndEnforce(healedPolicy, forceSovereignOverride = true)
                    if (!adopted) {
                        Timber.tag(TAG).w(
                            "[SelfHealing] Failed to adopt unsupervised healed policy (v%d); aborting revocation cleanup",
                            healedPolicy.version
                        )
                        return@withContext false
                    }
                    com.drmohammed.antiporn.telemetry.BlackBoxRecorder.recordPairing(
                        appContext,
                        "SUPERVISION_HEALED",
                        isSuccess = true,
                        details = "Desync resolved: local was marked supervised, cloud policy is unsupervised (v${healedPolicy.version})"
                    )
                    onSupervisionRevokedLocally()
                    return@withContext true
                } else if (isCloudSupervised) {
                    val executedTeardown = PolicyRepository.getInstance(appContext)
                        .checkAndExecutePendingGuardianTeardown(cloudPolicy)
                    if (executedTeardown) {
                        return@withContext true
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "[SelfHealing] Non-critical check skipped: ${e.message}")
        }
        false
    }

    /**
     * Retrieves all saved partners from local SQLite database.
     */
    suspend fun getAllPartners(): List<PartnerEntity> = withContext(Dispatchers.IO) {
        partnerDao.getAllPartnersBlocking()
    }

    suspend fun updateHeartbeat(): Result<Unit> = updateHeartbeatInternal()

    suspend fun syncWardCapabilities(recordTamper: Boolean = false): Result<Unit> =
        syncWardCapabilitiesInternal(recordTamper)

    fun syncWardCapabilitiesAsync(recordTamper: Boolean = false) {
        repositoryScope.launch {
            syncWardCapabilitiesInternal(recordTamper)
        }
    }

    suspend fun requestEmergencyBreakout(): Result<Long> = requestEmergencyBreakoutInternal()

    suspend fun cancelEmergencyBreakout(): Result<Unit> = cancelEmergencyBreakoutInternal()

    suspend fun rejectEmergencyBreakout(wardUid: String): Result<Unit> = rejectEmergencyBreakoutInternal(wardUid)

    suspend fun executeEmergencyBreakout(): Result<Unit> = executeEmergencyBreakoutInternal()

    open suspend fun fetchWardPolicy(wardUid: String): DevicePolicyBundle? = fetchWardPolicyInternal(wardUid)

    suspend fun syncPartnersFromCloud(): Result<List<PartnerEntity>> = syncPartnersFromCloudInternal()

    open suspend fun getGuardians(): List<PartnerEntity> = getGuardiansInternal()

    open suspend fun getWards(): List<PartnerEntity> = getWardsInternal()

    suspend fun deletePartner(
        partnerId: String,
        role: String = PartnerEntity.ROLE_WARD
    ): Result<Unit> = deletePartnerInternal(partnerId, role)

    open fun getMyDisplayName(): String = getMyDisplayNameInternal()

    suspend fun setMyDisplayName(newName: String): Result<Unit> = setMyDisplayNameInternal(newName)

    suspend fun renamePartner(
        partnerId: String,
        newName: String,
        role: String = PartnerEntity.ROLE_WARD
    ): Result<Unit> = renamePartnerInternal(partnerId, newName, role)

    open suspend fun cancelMyPairingCode(): Result<Unit> = withContext(Dispatchers.IO) {
        val code = prefs.getString(KEY_MY_PAIRING_CODE, null)
        prefs.edit().remove(KEY_MY_PAIRING_CODE).apply()
        if (!code.isNullOrBlank()) {
            val maskedCode = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(code)
            try {
                firestore.collection("pairings").document(code).delete().await()
                Log.i(TAG, "Deleted pairing code $maskedCode from Firestore on cancel")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Failed deleting pairing code $maskedCode from Firestore: ${e.message}")
            }
            com.drmohammed.antiporn.cloud.CloudSyncManager.cancelTemporaryPairingSession(appContext, code)
        } else {
            com.drmohammed.antiporn.cloud.CloudSyncManager.cancelTemporaryPairingSession(appContext, "")
        }
        Result.success(Unit)
    }

    private fun generateRandomCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
        val sb = StringBuilder(6)
        for (i in 0 until 6) {
            sb.append(chars[random.nextInt(chars.length)])
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "AntiPorn_AccRepo"
        private const val PREFS_NAME = "antiporn_accountability_prefs"
        internal const val KEY_MY_PAIRING_CODE = "key_my_pairing_code"
        internal const val KEY_MY_DISPLAY_NAME = "key_my_display_name"
        private const val KEY_PERSISTED_UID = "key_persisted_uid"
        private const val KEY_PENDING_MIGRATION_OLD_UID = "key_pending_migration_old_uid"
        private const val KEY_PENDING_MIGRATION_SECRET = "key_pending_migration_secret"
        const val CODE_LOCKED = "LOCKED"

        @Volatile
        private var instance: AccountabilityRepository? = null

        fun getInstance(context: Context): AccountabilityRepository {
            return instance ?: synchronized(this) {
                instance ?: try {
                    org.koin.core.context.GlobalContext.getOrNull()?.get<AccountabilityRepository>()
                } catch (t: Throwable) {
                    null
                } ?: AccountabilityRepository(context.applicationContext).also {
                    instance = it
                }
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun buildPostSupervisionPolicy(
            existingPolicy: DevicePolicyBundle?,
            nextVersion: Long,
            now: Long,
            breakoutStatus: String? = null
        ): DevicePolicyBundle {
            val base = DevicePolicyBundle.defaultPolicy()
            val preservedWhitelist = existingPolicy?.customCurfewWhitelistPackages ?: base.customCurfewWhitelistPackages
            val preservedVpnBypass = existingPolicy?.curfewVpnBypassPackages ?: base.curfewVpnBypassPackages
            val preservedFortresses = existingPolicy?.fortressesConfig?.normalized() ?: base.fortressesConfig
            return base.copy(
                customCurfewWhitelistPackages = preservedWhitelist,
                curfewVpnBypassPackages = preservedVpnBypass,
                fortressesConfig = preservedFortresses,
                guardianUid = null,
                guardianName = null,
                isSupervised = false,
                breakoutStatus = breakoutStatus,
                breakoutRequestedAt = null,
                breakoutUnlockAt = null,
                version = nextVersion,
                updatedAt = now
            )
        }

        internal fun saturatingNext(value: Long): Long =
            if (value == Long.MAX_VALUE) Long.MAX_VALUE else value + 1L

        @androidx.annotation.VisibleForTesting
        internal fun buildLocalPreservingUnsupervisedPolicy(
            localPolicy: DevicePolicyBundle,
            nextVersion: Long,
            now: Long,
            breakoutStatus: String? = null
        ): DevicePolicyBundle = localPolicy.copy(
            guardianUid = null,
            guardianName = null,
            isSupervised = false,
            breakoutStatus = breakoutStatus,
            breakoutRequestedAt = null,
            breakoutUnlockAt = null,
            deactivationStatus = null,
            deactivationRequestedAt = null,
            deactivationUnlockAt = null,
            deactivationHasQr = false,
            guardianPolicySnapshot = null,
            guardianLockedTargets = emptyMap(),
            remoteSelfControlResetRequestedAt = null,
            remoteSelfControlResetTarget = null,
            remoteModeUnlockTarget = null,
            remoteModeUnlockRequestedAt = null,
            remoteTeardownRequestedAt = null,
            fortressesConfig = localPolicy.fortressesConfig.normalized(),
            appTimerConfig = localPolicy.appTimerConfig.copy(guardianFloorLimitsMinutes = emptyMap()),
            appScheduleConfig = localPolicy.appScheduleConfig.copy(guardianLockedSchedules = emptyMap()),
            version = nextVersion,
            updatedAt = now
        )

        @androidx.annotation.VisibleForTesting
        fun setInstance(repo: AccountabilityRepository?) {
            instance = repo
        }
    }
}
