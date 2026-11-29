package com.drmohammed.antiporn.data.repository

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
