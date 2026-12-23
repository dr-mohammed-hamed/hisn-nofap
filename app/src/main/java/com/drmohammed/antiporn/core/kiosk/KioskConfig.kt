package com.drmohammed.antiporn.core.kiosk

import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Reusable, feature-agnostic configuration for Hisn's Device Owner Kiosk (LockTask) engine.
 * Any subsystem (Fortress, Curfew, Study Mode, etc.) can invoke [HisnKioskController.enterKiosk].
 */
data class KioskConfig(
    val ownerTag: String,
    val sessionId: String,
    val title: String,
    val allowedPackages: Set<String> = emptySet(),
    val allowEmergencyDialer: Boolean = true,
    val allowSystemInfo: Boolean = true,
    val allowGlobalActions: Boolean = true,
    val allowKeyguard: Boolean = true,
    val canEarlyExit: Boolean = false,
    val endElapsedMs: Long = 0L,
    val endWallMs: Long = 0L
) {
    fun toJson(): String = JSONObject().apply {
        put("ownerTag", ownerTag)
        put("sessionId", sessionId)
        put("title", title)
        put("allowedPackages", JSONArray().apply { allowedPackages.forEach { put(it) } })
        put("allowEmergencyDialer", allowEmergencyDialer)
        put("allowSystemInfo", allowSystemInfo)
        put("allowGlobalActions", allowGlobalActions)
        put("allowKeyguard", allowKeyguard)
        put("canEarlyExit", canEarlyExit)
        put("endElapsedMs", endElapsedMs)
        put("endWallMs", endWallMs)
    }.toString()

    companion object {
        private const val TAG = "AntiPorn_KioskConfig"
        const val OWNER_FORTRESS = "fortress"

        fun fromJsonOrNull(raw: String?): KioskConfig? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val json = JSONObject(raw)
                val ownerTag = json.optCleanString("ownerTag")
                val sessionId = json.optCleanString("sessionId")
                if (ownerTag.isBlank() || sessionId.isBlank()) return null
                val arr = json.optJSONArray("allowedPackages")
                val pkgs = linkedSetOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        if (arr.isNull(i)) continue
                        arr.optString(i, "")
                            .trim()
                            .takeUnless { it.isEmpty() || it == "null" }
                            ?.let { pkgs.add(it) }
                    }
                }
                KioskConfig(
                    ownerTag = ownerTag,
                    sessionId = sessionId,
                    title = json.optCleanString("title"),
                    allowedPackages = pkgs,
                    allowEmergencyDialer = json.optBoolean("allowEmergencyDialer", true),
                    allowSystemInfo = json.optBoolean("allowSystemInfo", true),
                    allowGlobalActions = json.optBoolean("allowGlobalActions", true),
                    allowKeyguard = json.optBoolean("allowKeyguard", true),
                    canEarlyExit = json.optBoolean("canEarlyExit", false),
                    endElapsedMs = json.optLong("endElapsedMs", 0L),
                    endWallMs = json.optLong("endWallMs", 0L)
                )
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed parsing persisted KioskConfig JSON")
            }.getOrNull()
        }

        private fun JSONObject.optCleanString(key: String): String =
            if (has(key) && !isNull(key)) {
                optString(key, "").trim().takeUnless { it == "null" }.orEmpty()
            } else {
                ""
            }
    }
}
