package com.drmohammed.antiporn.data.repository

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import java.security.MessageDigest

internal fun safeElapsedRealtimeMs(): Long = try {
    SystemClock.elapsedRealtime()
} catch (_: Throwable) {
    System.currentTimeMillis()
}

/**
 * Pure deduplication and throttling helpers extracted from [PolicyCloudSyncBridge]
 * to keep file size well below the project ceiling and enable isolated unit testing.
 */
internal object PolicyPayloadHashGuard {
    internal const val AUTO_RESYNC_COOLDOWN_MS = 60_000L

    @VisibleForTesting
    internal fun shouldSkipPolicyUpload(
        uid: String,
        version: Long,
        payloadHash: String,
        lastUid: String?,
        lastVersion: Long,
        lastHash: String?
    ): Boolean {
        if (lastUid == null || lastHash == null) return false
        return lastUid == uid && version == lastVersion && payloadHash == lastHash
    }

    @VisibleForTesting
    internal fun shouldThrottleAutoResync(
        resyncKey: String,
        lastKey: String?,
        lastElapsedMs: Long,
        nowElapsedMs: Long,
        cooldownMs: Long = AUTO_RESYNC_COOLDOWN_MS
    ): Boolean {
        if (lastKey == null || lastKey != resyncKey) return false
        if (lastElapsedMs <= 0L || nowElapsedMs < lastElapsedMs) return false
        return (nowElapsedMs - lastElapsedMs) < cooldownMs
    }

    @VisibleForTesting
    internal fun computePolicyPayloadHash(uid: String, payload: Map<String, Any?>): String {
        val sb = StringBuilder(512)
        sb.append(uid).append('|')
        appendCanonicalValue(sb, payload)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun appendCanonicalValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Map<*, *> -> {
                sb.append('{')
                value.entries
                    .sortedBy { it.key?.toString() ?: "" }
                    .forEach { (k, v) ->
                        val keyStr = k?.toString() ?: ""
                        if (keyStr != "lastHeartbeat") {
                            sb.append(keyStr).append('=')
                            appendCanonicalValue(sb, v)
                            sb.append(';')
                        }
                    }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                value.forEach { elem ->
                    appendCanonicalValue(sb, elem)
                    sb.append(',')
                }
                sb.append(']')
            }
            else -> sb.append(value.toString())
        }
    }
}
