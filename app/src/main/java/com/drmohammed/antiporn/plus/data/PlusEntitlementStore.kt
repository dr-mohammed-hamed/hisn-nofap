package com.drmohammed.antiporn.plus.data

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.crypto.Ed25519SignatureVerifier
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.plus.model.PlusAccountSnapshot
import com.drmohammed.antiporn.plus.model.PlusEntitlementState
import com.drmohammed.antiporn.plus.model.PlusEntitlementTokenPayload
import com.drmohammed.antiporn.plus.model.PlusPendingRequestSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.math.ceil

/**
 * Minimal key-value storage abstraction allowing [PlusEntitlementStore] to be unit tested on JVM.
 */
interface PlusKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)

    fun commitBatch(entries: Map<String, Any?>): Boolean {
        for ((k, v) in entries) {
            when (v) {
                null -> putString(k, null)
                is String -> putString(k, v)
                is Boolean -> putBoolean(k, v)
                is Long -> putLong(k, v)
                else -> throw IllegalArgumentException("Unsupported PlusKeyValueStore value type for $k")
            }
        }
        return true
    }
}

class SharedPreferencesPlusKeyValueStore(
    private val prefs: SharedPreferences
) : PlusKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.commit()
    }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).commit()
    }
    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)
    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).commit()
    }
    override fun commitBatch(entries: Map<String, Any?>): Boolean {
        val editor = prefs.edit()
        for ((k, v) in entries) {
            when (v) {
                null -> editor.remove(k)
                is String -> editor.putString(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Long -> editor.putLong(k, v)
                else -> throw IllegalArgumentException("Unsupported PlusKeyValueStore value type for $k")
            }
        }
        return editor.commit()
    }
}

sealed interface TokenVerificationResult {
    data class Valid(
        val token: String,
        val payload: PlusEntitlementTokenPayload,
        val inGracePeriod: Boolean,
        val daysRemaining: Int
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
    private var cachedGiftVaultAvailable: Boolean =
        kvStore.getBoolean(KEY_GIFT_VAULT_AVAILABLE, false)

    @Volatile
    private var cachedLastSyncedAtMs: Long =
        kvStore.getLong(KEY_LAST_SYNCED_AT_MS, 0L)

    @Volatile
    private var cachedVerifiedState: PlusEntitlementState = evaluateCurrentState()

    fun currentSnapshot(): PlusAccountSnapshot = synchronized(storeLock) {
        val state = evaluateCurrentStateLocked()
        cachedVerifiedState = state
        PlusAccountSnapshot(
            state = state,
            latestRequest = cachedLatestRequest,
            giftVaultAvailable = cachedGiftVaultAvailable,
            lastSyncedAtMs = cachedLastSyncedAtMs,
            isRefreshing = false
        )
    }

    fun isPlusActiveNow(): Boolean = evaluateCurrentState() is PlusEntitlementState.Active

    fun getActiveTokenForApi(): String? {
        val state = evaluateCurrentState()
        return (state as? PlusEntitlementState.Active)?.token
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
            return evaluatePayloadWindow(trimmed, cached.payload, nowMs)
        }

        val payloadBytes = Ed25519SignatureVerifier.decodeBase64Url(parts[0])
            ?: return TokenVerificationResult.Invalid("invalid_payload_encoding")
        val sigBytes = Ed25519SignatureVerifier.decodeBase64Url(parts[1])
            ?: return TokenVerificationResult.Invalid("invalid_signature_encoding")

        val signedBytes = parts[0].toByteArray(Charsets.UTF_8)
        signatureVerificationCountForTest++
        val sigValid = Ed25519SignatureVerifier.verifyRawSignature(signedBytes, sigBytes, publicKey)
        if (!sigValid) {
            return TokenVerificationResult.Invalid("invalid_signature")
        }

        val payload = PlusEntitlementTokenPayload.fromJson(String(payloadBytes, Charsets.UTF_8))
            ?: return TokenVerificationResult.Invalid("invalid_payload_json")

        if (payload.version != SUPPORTED_TOKEN_VERSION) {
            return TokenVerificationResult.Invalid("unsupported_version")
        }
        if (payload.tier != REQUIRED_TIER) {
            return TokenVerificationResult.Invalid("invalid_tier")
        }
        if (payload.installId != localInstallId) {
            return TokenVerificationResult.Invalid("install_id_mismatch")
        }
        if (payload.expiresAtMs <= payload.issuedAtMs) {
            return TokenVerificationResult.Invalid("invalid_window")
        }

        synchronized(storeLock) {
            cachedVerification = CachedSignatureVerification(
                token = trimmed,
                publicKey = publicKey,
                localInstallId = localInstallId,
                payload = payload
            )
        }

        return evaluatePayloadWindow(trimmed, payload, nowMs)
    }

    private fun evaluatePayloadWindow(
        token: String,
        payload: PlusEntitlementTokenPayload,
        nowMs: Long
    ): TokenVerificationResult {
        if (payload.expiresAtMs <= payload.issuedAtMs) {
            return TokenVerificationResult.Invalid("invalid_window")
        }
        val graceDeadlineMs = if (payload.expiresAtMs > Long.MAX_VALUE - GRACE_PERIOD_MS) {
            Long.MAX_VALUE
        } else {
            payload.expiresAtMs + GRACE_PERIOD_MS
        }
        if (nowMs > graceDeadlineMs) {
            return TokenVerificationResult.Invalid("expired_past_grace")
        }

        val inGrace = nowMs > payload.expiresAtMs
        val remainingMs = (payload.expiresAtMs - nowMs).coerceAtLeast(0L)
        val daysRemaining = if (remainingMs == 0L) 0 else ceil(remainingMs.toDouble() / DAY_MS).toInt()

        return TokenVerificationResult.Valid(
            token = token,
            payload = payload,
            inGracePeriod = inGrace,
            daysRemaining = daysRemaining
        )
    }

    suspend fun saveVerifiedToken(token: String): TokenVerificationResult =
        withContext(Dispatchers.IO) {
            val result = verifyToken(token)
            if (result is TokenVerificationResult.Valid) {
                synchronized(storeLock) {
                    if (kvStore.commitBatch(mapOf(KEY_TOKEN to result.token))) {
                        cachedToken = result.token
                        cachedVerifiedState = PlusEntitlementState.Active(
                            token = result.token,
                            payload = result.payload,
                            inGracePeriod = result.inGracePeriod,
                            daysRemaining = result.daysRemaining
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
        syncedAtMs: Long = nowMsProvider()
    ) {
        withContext(Dispatchers.IO) {
            synchronized(storeLock) {
                val committed = kvStore.commitBatch(
                    mapOf(
                        KEY_LATEST_REQUEST_JSON to latestRequest?.toJson()?.toString(),
                        KEY_GIFT_VAULT_AVAILABLE to giftVaultAvailable,
                        KEY_LAST_SYNCED_AT_MS to syncedAtMs
                    )
                )
                if (committed) {
                    cachedLatestRequest = latestRequest
                    cachedGiftVaultAvailable = giftVaultAvailable
                    cachedLastSyncedAtMs = syncedAtMs
                    cachedVerifiedState = evaluateCurrentStateLocked()
                } else {
                    Timber.tag(TAG).w("Failed committing Plus sync metadata to disk")
                }
            }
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
                        daysRemaining = verified.daysRemaining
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
        private const val KEY_LAST_SYNCED_AT_MS = "last_synced_at_ms"
        private const val SUPPORTED_TOKEN_VERSION = 1
        private const val REQUIRED_TIER = "plus"
        const val DAY_MS = 86_400_000L
        const val GRACE_PERIOD_MS = 3L * DAY_MS
    }
}
