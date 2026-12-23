package com.drmohammed.antiporn.data.repository

import android.content.Intent
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import java.util.UUID

/**
 * Thread-safe in-memory handoff cache for passing [DevicePolicyBundle] instances across
 * Activities via a compact token (`EXTRA_POLICY_HANDOFF_TOKEN`) instead of large JSON extras,
 * preventing Android Binder `TransactionTooLargeException` when Word Shield lists grow large.
 */
object RemotePolicyHandoffCache {

    const val EXTRA_POLICY_HANDOFF_TOKEN = "extra_policy_handoff_token"
    @VisibleForTesting
    internal const val SAFE_INLINE_JSON_MAX_CHARS = 48 * 1024 // ~96 KB UTF-16 in Android Parcel
    private const val MAX_ENTRIES = 16

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, DevicePolicyBundle>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DevicePolicyBundle>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    /**
     * Stores [policy] in memory and returns a compact opaque token.
     */
    fun put(policy: DevicePolicyBundle): String {
        val token = UUID.randomUUID().toString()
        synchronized(lock) {
            cache[token] = policy
        }
        return token
    }

    /**
     * Retrieves the [DevicePolicyBundle] associated with [token], or `null` if absent/evicted.
     */
    fun get(token: String?): DevicePolicyBundle? {
        if (token.isNullOrBlank()) return null
        synchronized(lock) {
            return cache[token]
        }
    }

    /**
     * Stores [policy] in memory, attaches [EXTRA_POLICY_HANDOFF_TOKEN] to [intent], and only
     * attaches inline JSON under [jsonExtraKey] when it fits safely below the Binder limit.
     */
    fun writeToIntent(
        intent: Intent,
        policy: DevicePolicyBundle,
        jsonExtraKey: String
    ): String {
        val token = put(policy)
        intent.putExtra(EXTRA_POLICY_HANDOFF_TOKEN, token)
        val json = policy.toJson()
        if (json.length <= SAFE_INLINE_JSON_MAX_CHARS) {
            intent.putExtra(jsonExtraKey, json)
        } else {
            intent.removeExtra(jsonExtraKey)
        }
        return token
    }

    /**
     * Resolves a [DevicePolicyBundle] from [intent] by checking [EXTRA_POLICY_HANDOFF_TOKEN]
     * first, falling back to inline JSON under [jsonExtraKey] if the token is missing or evicted.
     */
    fun resolveFromIntent(
        intent: Intent?,
        jsonExtraKey: String
    ): DevicePolicyBundle? {
        if (intent == null) return null
        val token = intent.getStringExtra(EXTRA_POLICY_HANDOFF_TOKEN)
        get(token)?.let { return it }
        val rawJson = intent.getStringExtra(jsonExtraKey)
        return rawJson?.takeIf { it.isNotBlank() }?.let { DevicePolicyBundle.fromJsonOrNull(it) }
    }

    /**
     * Removes [token] from the cache if present.
     */
    fun remove(token: String?) {
        if (token.isNullOrBlank()) return
        synchronized(lock) {
            cache.remove(token)
        }
    }

    @VisibleForTesting
    internal fun clearForTesting() {
        synchronized(lock) {
            cache.clear()
        }
    }
}
