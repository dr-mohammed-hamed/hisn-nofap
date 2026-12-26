package com.drmohammed.antiporn.plus.data

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.core.crypto.Ed25519SignatureVerifier
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.plus.model.PlusConfig
import com.drmohammed.antiporn.plus.model.PlusConfigSnapshot
import com.drmohammed.antiporn.plus.model.PlusConfigSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Stale-While-Revalidate repository for signed `plus_config.json` (6-hour TTL).
 * Verifies the `X-Plus-Signature` header via [Ed25519SignatureVerifier] before accepting
 * or caching any remote payload, falling back cleanly to cache or bundled Egypt defaults.
 */
class PlusConfigRepository internal constructor(
    private val kvStore: PlusKeyValueStore,
    private val fetchSignedConfig: suspend () -> Result<Pair<ByteArray, String?>>,
    private val nowMsProvider: () -> Long,
    private val publicKeyB64Provider: () -> String
) {
    constructor(
        context: Context,
        apiClient: PlusApiClient
    ) : this(
        kvStore = SharedPreferencesPlusKeyValueStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        fetchSignedConfig = { apiClient.fetchSignedConfig() },
        nowMsProvider = { TrustedTimeProvider.currentTimeMillis(context.applicationContext) },
        publicKeyB64Provider = { BuildConfig.PLUS_PUBLIC_KEY_B64.trim() }
    )

    @VisibleForTesting
    @Volatile
    internal var overridePublicKeyForTest: String? = null

    private val refreshMutex = Mutex()

    private val _snapshot = MutableStateFlow(loadInitialSnapshot())
    val snapshot: StateFlow<PlusConfigSnapshot> = _snapshot.asStateFlow()

    fun currentConfig(): PlusConfig = _snapshot.value.config

    suspend fun prefetchIfStale(): Boolean = refresh(force = false)

    suspend fun refresh(force: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val now = nowMsProvider()
            val current = _snapshot.value
            val isFresh = current.source != PlusConfigSource.FALLBACK &&
                current.lastFetchedAtMs > 0L &&
                (now - current.lastFetchedAtMs) in 0 until CACHE_TTL_MS
            if (!force && isFresh) {
                return@withLock true
            }

            _snapshot.value = current.copy(isRefreshing = true)
            try {
                val result = fetchSignedConfig()
                val pair = result.getOrNull() ?: return@withLock false

                val (rawBytes, signatureB64) = pair
                val publicKey = (overridePublicKeyForTest ?: publicKeyB64Provider()).trim()
                if (publicKey.isEmpty()) {
                    Timber.tag(TAG).w("Rejected Plus config payload: missing Ed25519 public key")
                    return@withLock false
                }
                val verified = !signatureB64.isNullOrBlank() &&
                    Ed25519SignatureVerifier.verify(rawBytes, signatureB64, publicKey)
                if (!verified) {
                    Timber.tag(TAG).w("Rejected Plus config payload: Ed25519 signature verification failed")
                    return@withLock false
                }

                val jsonText = String(rawBytes, Charsets.UTF_8)
                val parsed = PlusConfig.fromJson(jsonText)
                if (parsed == null) {
                    Timber.tag(TAG).w("Rejected Plus config payload: invalid JSON")
                    return@withLock false
                }

                val committed = kvStore.commitBatch(
                    mapOf(
                        KEY_CACHED_CONFIG_JSON to jsonText,
                        KEY_LAST_FETCHED_AT_MS to now
                    )
                )
                if (!committed) {
                    Timber.tag(TAG).w("Failed committing Plus config payload to disk")
                    return@withLock false
                }
                _snapshot.value = PlusConfigSnapshot(
                    config = parsed,
                    source = PlusConfigSource.REMOTE,
                    isRefreshing = false,
                    lastFetchedAtMs = now
                )
                true
            } finally {
                if (_snapshot.value.isRefreshing) {
                    _snapshot.value = _snapshot.value.copy(isRefreshing = false)
                }
            }
        }
    }

    private fun loadInitialSnapshot(): PlusConfigSnapshot {
        val cachedJson = kvStore.getString(KEY_CACHED_CONFIG_JSON)
        val lastFetchedAt = kvStore.getLong(KEY_LAST_FETCHED_AT_MS, 0L)
        if (!cachedJson.isNullOrBlank()) {
            val parsed = PlusConfig.fromJson(cachedJson)
            if (parsed != null) {
                return PlusConfigSnapshot(
                    config = parsed,
                    source = PlusConfigSource.CACHE,
                    isRefreshing = false,
                    lastFetchedAtMs = lastFetchedAt
                )
            }
        }
        return PlusConfigSnapshot(
            config = PlusConfig.defaultFallbackConfig(),
            source = PlusConfigSource.FALLBACK,
            isRefreshing = false,
            lastFetchedAtMs = 0L
        )
    }

    companion object {
        private const val TAG = "Hisn_PlusConfigRepo"
        const val PREFS_NAME = "hisn_plus_config_prefs"
        private const val KEY_CACHED_CONFIG_JSON = "cached_config_json"
        private const val KEY_LAST_FETCHED_AT_MS = "last_fetched_at_ms"
        const val CACHE_TTL_MS = 6L * 3_600_000L // 6 hours
    }
}
