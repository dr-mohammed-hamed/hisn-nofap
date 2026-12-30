package com.drmohammed.antiporn.plus.data

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload
import com.drmohammed.antiporn.plus.model.PlusMeterBaseline
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import com.drmohammed.antiporn.plus.model.PlusPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

sealed interface TokenVerificationResult {
    data class Valid(
        val token: String,
        val payload: PlusEntitlementTokenPayload,
        val inGracePeriod: Boolean,
        val daysRemaining: Int,
        val hoursRemaining: Int = daysRemaining * 24
    ) : TokenVerificationResult

    data class Invalid(val reason: String) : TokenVerificationResult
}

/**
 * Stores and verifies Ed25519-signed Hisn Plus entitlement tokens using [TrustedTimeProvider].
 * Maintains a fast volatile in-memory snapshot for synchronous read-only checks.
 */
class PlusEntitlementStore internal constructor(
    private val kvStore: PlusKeyValueStore,
    private val localInstallIdProvider: () -> String,
    private val nowMsProvider: () -> Long,
    private val publicKeyB64Provider: () -> String
) {
    constructor(
        context: Context,
        installIdProvider: PlusInstallIdProvider
    ) : this(
        kvStore = SharedPreferencesPlusKeyValueStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        localInstallIdProvider = { installIdProvider.getOrCreateInstallId() },
        nowMsProvider = { TrustedTimeProvider.currentTimeMillis(context.applicationContext) },
        publicKeyB64Provider = { BuildConfig.PLUS_PUBLIC_KEY_B64.trim() }
    )

    private data class CachedSignatureVerification(
        val token: String,
        val publicKey: String,
        val localInstallId: String,
        val payload: PlusEntitlementTokenPayload
    )

    private val storeLock = Any()
    private val welcomeWriteMutex = Mutex()

    @VisibleForTesting
    @Volatile
    internal var overridePublicKeyForTest: String? = null

    @VisibleForTesting
    @Volatile
    internal var signatureVerificationCountForTest: Int = 0

    @Volatile
    private var cachedLocalInstallId: String? = null

    private fun getCachedLocalInstallId(): String {
        val existing = cachedLocalInstallId
        if (!existing.isNullOrBlank()) return existing
        val resolved = localInstallIdProvider()
        if (resolved.isNotBlank()) {
            cachedLocalInstallId = resolved
        }
        return resolved
    }

    @Volatile
    private var cachedVerification: CachedSignatureVerification? = null

    @Volatile
    private var cachedToken: String? = kvStore.getString(KEY_TOKEN)

    @Volatile
    private var cachedLatestRequest: PlusPendingRequestSummary? =
        PlusPendingRequestSummary.fromJson(kvStore.getString(KEY_LATEST_REQUEST_JSON))

    @Volatile
    private var cachedGiftVaultAvailable: Boolean = kvStore.getBoolean(KEY_GIFT_VAULT_AVAILABLE, false)
    @Volatile
    private var cachedTrialEligible: Boolean = kvStore.getBoolean(KEY_TRIAL_ELIGIBLE, false)
    @Volatile
    private var cachedLastSeenTrialLicenseId: String? = kvStore.getString(KEY_LAST_SEEN_TRIAL_LICENSE_ID)
    @Volatile
    private var cachedTrialExpiredDismissed: Boolean = kvStore.getBoolean(KEY_TRIAL_EXPIRED_PROMPT_DISMISSED, false)
    @Volatile
    private var cachedLastSyncedAtMs: Long = kvStore.getLong(KEY_LAST_SYNCED_AT_MS, 0L)
    @Volatile
    private var cachedLastWelcomedKey: String? = kvStore.getString(KEY_LAST_WELCOMED_ACTIVATION)

    @Volatile
    private var cachedMeterBaseline: PlusMeterBaseline = PlusMeterBaseline(
        supportersCountAtSubmit = kvStore.getLong(KEY_METER_SUPPORTERS_AT_SUBMIT, -1L)
            .coerceIn(-1L, Int.MAX_VALUE.toLong()).toInt(),
        configUpdatedAtSubmitMs = kvStore.getLong(KEY_METER_UPDATED_AT_SUBMIT, -1L),
        submittedAtMs = kvStore.getLong(KEY_PENDING_SUBMITTED_AT_MS, 0L)
    )

    @Volatile
    private var cachedVerifiedState: PlusEntitlementState = evaluateCurrentState()

    fun currentSnapshot(): PlusAccountSnapshot = synchronized(storeLock) {
        val state = evaluateCurrentStateLocked()
        cachedVerifiedState = state
        val trialJustExpired = state !is PlusEntitlementState.Active &&
            !cachedLastSeenTrialLicenseId.isNullOrBlank() &&
            !cachedTrialExpiredDismissed
        PlusAccountSnapshot(
            state = state,
            latestRequest = cachedLatestRequest,
            giftVaultAvailable = cachedGiftVaultAvailable,
            lastSyncedAtMs = cachedLastSyncedAtMs,
            isRefreshing = false,
            trialEligible = cachedTrialEligible && state !is PlusEntitlementState.Active,
            trialJustExpired = trialJustExpired
        )
    }

    fun isPlusActiveNow(): Boolean = evaluateCurrentState() is PlusEntitlementState.Active

    fun getActiveTokenForApi(): String? {
        val state = evaluateCurrentState()
        return (state as? PlusEntitlementState.Active)?.token
    }

    fun getUnwelcomedActiveEntitlement(): PlusEntitlementState.Active? = synchronized(storeLock) {
        val active = evaluateCurrentStateLocked() as? PlusEntitlementState.Active ?: return@synchronized null
        if (active.inGracePeriod || active.isTrial || active.isProvisionalPending) return@synchronized null
        val key = activationWelcomeKey(active.payload.licenseId, active.payload.epoch)
        if (cachedLastWelcomedKey == key) null else active
    }

    suspend fun markActivationWelcomed(licenseId: String, epoch: Int): Boolean {
        val key = activationWelcomeKey(licenseId, epoch)
        return withContext(Dispatchers.IO) {
            welcomeWriteMutex.withLock {
                if (synchronized(storeLock) { cachedLastWelcomedKey == key }) {
                    return@withLock true
                }
                val committed = kvStore.commitBatch(mapOf(KEY_LAST_WELCOMED_ACTIVATION to key))
                if (committed) {
                    synchronized(storeLock) { cachedLastWelcomedKey = key }
                } else {
                    Timber.tag(TAG).w("Failed committing welcomed Plus activation key")
                }
                committed
            }
        }
    }

    fun verifyToken(token: String, nowMs: Long = nowMsProvider()): TokenVerificationResult {
        val trimmed = token.trim()
        val parts = trimmed.split('.')
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return TokenVerificationResult.Invalid("malformed_token")
        }

        val publicKey = (overridePublicKeyForTest ?: publicKeyB64Provider()).trim()
        if (publicKey.isEmpty()) {
            return TokenVerificationResult.Invalid("missing_public_key")
        }

        val localInstallId = getCachedLocalInstallId()
        if (localInstallId.isBlank()) {
            return TokenVerificationResult.Invalid("install_id_mismatch")
        }

        val cached = synchronized(storeLock) { cachedVerification }
        if (cached != null &&
            cached.token == trimmed &&
            cached.publicKey == publicKey &&
            cached.localInstallId == localInstallId
        ) {
            return PlusTokenWindowEvaluator.evaluatePayloadWindow(trimmed, cached.payload, nowMs)
        }

        val payload = PlusTokenWindowEvaluator.verifySignatureAndParsePayload(
            token = trimmed,
            publicKey = publicKey,
            localInstallId = localInstallId,
            onVerifyAttempt = { signatureVerificationCountForTest++ }
        ).getOrElse { err ->
            return TokenVerificationResult.Invalid(err.message ?: "invalid_token")
        }

        synchronized(storeLock) {
            cachedVerification = CachedSignatureVerification(
                token = trimmed,
                publicKey = publicKey,
                localInstallId = localInstallId,
                payload = payload
            )
        }

        return PlusTokenWindowEvaluator.evaluatePayloadWindow(trimmed, payload, nowMs)
    }

    suspend fun saveVerifiedToken(token: String): TokenVerificationResult =
        withContext(Dispatchers.IO) {
            val result = verifyToken(token)
            if (result is TokenVerificationResult.Valid) {
                synchronized(storeLock) {
                    val isTrial = result.payload.planId == PlusPlan.TRIAL_48H_ID
                    val isProvisional = result.payload.planId == PlusPlan.PENDING_12H_ID
                    val batch = mutableMapOf<String, Any?>(
                        KEY_TOKEN to result.token,
                        KEY_TRIAL_ELIGIBLE to false
                    )
                    if (isTrial) {
                        batch[KEY_LAST_SEEN_TRIAL_LICENSE_ID] = result.payload.licenseId
                        batch[KEY_TRIAL_EXPIRED_PROMPT_DISMISSED] = false
                    } else if (!isProvisional) {
                        batch[KEY_LAST_SEEN_TRIAL_LICENSE_ID] = null
                        batch[KEY_TRIAL_EXPIRED_PROMPT_DISMISSED] = true
                    }
                    if (kvStore.commitBatch(batch)) {
                        cachedToken = result.token
                        cachedTrialEligible = false
                        if (isTrial) {
                            cachedLastSeenTrialLicenseId = result.payload.licenseId
                            cachedTrialExpiredDismissed = false
                        } else if (!isProvisional) {
                            cachedLastSeenTrialLicenseId = null
                            cachedTrialExpiredDismissed = true
                        }
                        cachedVerifiedState = PlusEntitlementState.Active(
                            token = result.token,
                            payload = result.payload,
                            inGracePeriod = result.inGracePeriod,
                            daysRemaining = result.daysRemaining,
                            hoursRemaining = result.hoursRemaining
                        )
                    } else {
                        Timber.tag(TAG).w("Failed committing verified Plus token to disk")
                        return@withContext TokenVerificationResult.Invalid("storage_write_failed")
                    }
                }
            } else if (result is TokenVerificationResult.Invalid) {
                Timber.tag(TAG).w("Rejected Plus entitlement token: %s", result.reason)
            }
            result
        }

    suspend fun clearToken() {
        withContext(Dispatchers.IO) {
            synchronized(storeLock) {
                if (kvStore.commitBatch(mapOf(KEY_TOKEN to null))) {
                    cachedToken = null
                    cachedVerification = null
                    cachedVerifiedState = evaluateCurrentStateLocked()
                } else {
                    Timber.tag(TAG).w("Failed clearing Plus token from disk")
                }
            }
        }
    }

    suspend fun updateSyncMetadata(
        latestRequest: PlusPendingRequestSummary?,
        giftVaultAvailable: Boolean,
        syncedAtMs: Long = nowMsProvider(),
        trialEligible: Boolean = cachedTrialEligible
    ) {
        withContext(Dispatchers.IO) {
            synchronized(storeLock) {
                val committed = kvStore.commitBatch(
                    mapOf(
                        KEY_LATEST_REQUEST_JSON to latestRequest?.toJson()?.toString(),
                        KEY_GIFT_VAULT_AVAILABLE to giftVaultAvailable,
                        KEY_TRIAL_ELIGIBLE to trialEligible,
                        KEY_LAST_SYNCED_AT_MS to syncedAtMs
                    )
                )
                if (committed) {
                    cachedLatestRequest = latestRequest
                    cachedGiftVaultAvailable = giftVaultAvailable
                    cachedTrialEligible = trialEligible
                    cachedLastSyncedAtMs = syncedAtMs
                    cachedVerifiedState = evaluateCurrentStateLocked()
                } else {
                    Timber.tag(TAG).w("Failed committing Plus sync metadata to disk")
                }
            }
        }
    }

    suspend fun dismissTrialExpiredPrompt(): Boolean = withContext(Dispatchers.IO) {
        synchronized(storeLock) {
            val committed = kvStore.commitBatch(mapOf(KEY_TRIAL_EXPIRED_PROMPT_DISMISSED to true))
            if (committed) {
                cachedTrialExpiredDismissed = true
            } else {
                Timber.tag(TAG).w("Failed committing dismissed trial-expired prompt flag")
            }
            committed
        }
    }

    suspend fun savePendingRequest(summary: PlusPendingRequestSummary) {
        withContext(Dispatchers.IO) {
            synchronized(storeLock) {
                if (kvStore.commitBatch(mapOf(KEY_LATEST_REQUEST_JSON to summary.toJson().toString()))) {
                    cachedLatestRequest = summary
                    cachedVerifiedState = evaluateCurrentStateLocked()
                } else {
                    Timber.tag(TAG).w("Failed committing pending Plus request to disk")
                }
            }
        }
    }

    fun getMeterBaseline(): PlusMeterBaseline = synchronized(storeLock) { cachedMeterBaseline }

    suspend fun saveMeterBaseline(supportersCount: Int, configUpdatedAtMs: Long, submittedAtMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            synchronized(storeLock) {
                val batch = mapOf(
                    KEY_METER_SUPPORTERS_AT_SUBMIT to supportersCount.toLong(),
                    KEY_METER_UPDATED_AT_SUBMIT to configUpdatedAtMs,
                    KEY_PENDING_SUBMITTED_AT_MS to submittedAtMs
                )
                val committed = kvStore.commitBatch(batch)
                if (committed) {
                    cachedMeterBaseline = PlusMeterBaseline(supportersCount, configUpdatedAtMs, submittedAtMs)
                } else {
                    Timber.tag(TAG).w("Failed committing Plus meter baseline to disk")
                }
                committed
            }
        }

    suspend fun clearMeterBaseline(): Boolean = saveMeterBaseline(-1, -1L, 0L)

    private fun evaluateCurrentState(): PlusEntitlementState = synchronized(storeLock) {
        evaluateCurrentStateLocked()
    }

    private fun evaluateCurrentStateLocked(): PlusEntitlementState {
        val token = cachedToken
        if (!token.isNullOrBlank()) {
            when (val verified = verifyToken(token)) {
                is TokenVerificationResult.Valid -> {
                    return PlusEntitlementState.Active(
                        token = verified.token,
                        payload = verified.payload,
                        inGracePeriod = verified.inGracePeriod,
                        daysRemaining = verified.daysRemaining,
                        hoursRemaining = verified.hoursRemaining
                    )
                }
                is TokenVerificationResult.Invalid -> {
                    // Falls through to PendingReview or Free
                }
            }
        }
        val latest = cachedLatestRequest
        if (latest != null && latest.status.equals("PENDING", ignoreCase = true)) {
            return PlusEntitlementState.PendingReview(
                requestId = latest.requestId,
                planId = latest.planId,
                giftMode = latest.giftMode
            )
        }
        return PlusEntitlementState.Free
    }

    companion object {
        private const val TAG = "Hisn_PlusEntitlement"
        const val PREFS_NAME = "hisn_plus_entitlement_prefs"
        private const val KEY_TOKEN = "signed_token"
        private const val KEY_LATEST_REQUEST_JSON = "latest_request_json"
        private const val KEY_GIFT_VAULT_AVAILABLE = "gift_vault_available"
        private const val KEY_TRIAL_ELIGIBLE = "trial_eligible"
        private const val KEY_LAST_SEEN_TRIAL_LICENSE_ID = "last_seen_trial_license_id"
        private const val KEY_TRIAL_EXPIRED_PROMPT_DISMISSED = "trial_expired_prompt_dismissed"
        private const val KEY_LAST_SYNCED_AT_MS = "last_synced_at_ms"
        private const val KEY_LAST_WELCOMED_ACTIVATION = "last_welcomed_activation_key"
        private const val KEY_METER_SUPPORTERS_AT_SUBMIT = "meter_supporters_at_submit"
        private const val KEY_METER_UPDATED_AT_SUBMIT = "meter_updated_at_submit"
        private const val KEY_PENDING_SUBMITTED_AT_MS = "pending_submitted_at_ms"

        fun activationWelcomeKey(licenseId: String, epoch: Int): String = "$licenseId:$epoch"
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 86_400_000L
        const val GRACE_PERIOD_MS = 3L * DAY_MS
    }
}
