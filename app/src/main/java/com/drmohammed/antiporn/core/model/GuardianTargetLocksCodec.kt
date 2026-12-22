package com.drmohammed.antiporn.core.model

import com.drmohammed.antiporn.ui.control.gate.model.GuardianApprovalBounds
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.GuardianUnlockRequest
import org.json.JSONObject

/**
 * Normalization and serialization codec for [DevicePolicyBundle.guardianLockedTargets].
 */
object GuardianTargetLocksCodec {

    fun normalize(raw: Map<String, String>?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        val orderedEntries = raw.entries.sortedWith(
            compareBy<Map.Entry<String, String>>(
                { if (it.key.trim().startsWith(PAGE_LOCK_PREFIX)) 0 else 1 },
                { it.key.trim() }
            )
        )
        for ((key, value) in orderedEntries) {
            val cleanKey = key.trim()
            if (cleanKey.isEmpty() || cleanKey.length > GuardianUnlockRequest.MAX_TARGET_ID_LENGTH) continue
            if (cleanKey !in result && result.size >= GuardianApprovalBounds.MAX_LOCKED_TARGETS) break
            val mode = GuardianTargetLockMode.fromWireValue(value) ?: continue
            result[cleanKey] = mode.wireValue
        }
        return result
    }

    private const val PAGE_LOCK_PREFIX = "page:"

    fun toMap(targets: Map<String, String>): Map<String, String> = normalize(targets)

    fun toJsonObject(targets: Map<String, String>): JSONObject {
        val obj = JSONObject()
        for ((key, value) in normalize(targets)) {
            obj.put(key, value)
        }
        return obj
    }

    fun fromMap(raw: Any?): Map<String, String> {
        val map = raw as? Map<*, *> ?: return emptyMap()
        val extracted = mutableMapOf<String, String>()
        for ((k, v) in map) {
            val key = k as? String ?: continue
            val value = v as? String ?: continue
            extracted[key] = value
        }
        return normalize(extracted)
    }

    fun fromJson(json: JSONObject?): Map<String, String> {
        if (json == null) return emptyMap()
        val extracted = mutableMapOf<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (json.isNull(key)) continue
            val value = json.optString(key, "")
            extracted[key] = value
        }
        return normalize(extracted)
    }
}
