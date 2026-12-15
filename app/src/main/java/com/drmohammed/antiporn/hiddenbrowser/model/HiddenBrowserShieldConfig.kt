package com.drmohammed.antiporn.hiddenbrowser.model

import org.json.JSONObject

/**
 * Enforcement mode per application for Hidden Browser Shield:
 * - [BOTH]: Blocks both embedded WebView and Chrome Custom Tabs launched from the app.
 * - [WEBVIEW_ONLY]: Blocks only embedded WebView inside the app.
 * - [CUSTOM_TABS_ONLY]: Blocks only Chrome Custom Tabs launched by the app.
 */
enum class HiddenBrowserBlockMode {
    BOTH,
    WEBVIEW_ONLY,
    CUSTOM_TABS_ONLY;

    companion object {
        fun fromString(name: String?): HiddenBrowserBlockMode {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: BOTH
        }
    }
}

/**
 * Available reactions when an in-app browser is detected by Hidden Browser Shield.
 */
enum class HiddenBrowserReaction {
    CLOSE_ONLY,
    EXIT_AND_FREEZE,
    APPLY_FORTRESS;

    companion object {
        fun fromString(name: String?): HiddenBrowserReaction {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CLOSE_ONLY
        }
    }
}

/**
 * Hidden Browser Shield configuration embedded in [com.drmohammed.antiporn.core.model.DevicePolicyBundle].
 *
 * @param isEnabled Whether Hidden Browser Shield is enabled.
 * @param appRules Per-package blocking mode rules.
 * @param reaction Action taken when an in-app browser is detected.
 * @param freezeDurationMinutes Temporary freeze duration in minutes for [HiddenBrowserReaction.EXIT_AND_FREEZE].
 * @param targetFortressId Target fortress profile ID for [HiddenBrowserReaction.APPLY_FORTRESS] (defaults to emergency when null/blank).
 */
data class HiddenBrowserShieldConfig(
    val isEnabled: Boolean = false,
    val appRules: Map<String, HiddenBrowserBlockMode> = emptyMap(),
    val reaction: HiddenBrowserReaction = HiddenBrowserReaction.CLOSE_ONLY,
    val freezeDurationMinutes: Int = DEFAULT_FREEZE_MINUTES,
    val targetFortressId: String? = null
) {

    fun isEffectivelyActive(): Boolean = isEnabled && appRules.isNotEmpty()

    fun getTargetedPackages(): Set<String> = if (isEnabled) appRules.keys else emptySet()

    fun modeForPackage(pkg: String): HiddenBrowserBlockMode? = if (isEnabled) appRules[pkg] else null

    fun isWebViewTargeted(pkg: String?): Boolean {
        if (!isEnabled || pkg.isNullOrBlank()) return false
        val mode = appRules[pkg] ?: return false
        return mode == HiddenBrowserBlockMode.BOTH || mode == HiddenBrowserBlockMode.WEBVIEW_ONLY
    }

    fun isCustomTabsTargeted(pkg: String?): Boolean {
        if (!isEnabled || pkg.isNullOrBlank()) return false
        val mode = appRules[pkg] ?: return false
        return mode == HiddenBrowserBlockMode.BOTH || mode == HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
    }

    fun hasAnyCustomTabsTarget(): Boolean {
        if (!isEnabled) return false
        return appRules.values.any {
            it == HiddenBrowserBlockMode.BOTH || it == HiddenBrowserBlockMode.CUSTOM_TABS_ONLY
        }
    }

    fun normalized(): HiddenBrowserShieldConfig {
        val cleanedRules = LinkedHashMap<String, HiddenBrowserBlockMode>(appRules.size)
        for ((rawPkg, mode) in appRules) {
            val trimmed = rawPkg.trim()
            if (trimmed.isNotEmpty()) {
                cleanedRules[trimmed] = mode
            }
        }
        val clampedMinutes = freezeDurationMinutes.coerceIn(MIN_FREEZE_MINUTES, MAX_FREEZE_MINUTES)
        val cleanFortressId = targetFortressId?.trim()?.takeIf { it.isNotEmpty() }
        return copy(
            appRules = cleanedRules,
            freezeDurationMinutes = clampedMinutes,
            targetFortressId = cleanFortressId
        )
    }

    fun toMap(): Map<String, Any?> {
        val norm = normalized()
        val wireRules = LinkedHashMap<String, String>(norm.appRules.size)
        for ((pkg, mode) in norm.appRules) {
            wireRules[pkg] = mode.name
        }
        return mapOf(
            "isEnabled" to norm.isEnabled,
            "appRules" to wireRules,
            "reaction" to norm.reaction.name,
            "freezeDurationMinutes" to norm.freezeDurationMinutes,
            "targetFortressId" to norm.targetFortressId
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        val norm = normalized()
        put("isEnabled", norm.isEnabled)
        val rulesObj = JSONObject()
        for ((pkg, mode) in norm.appRules) {
            rulesObj.put(pkg, mode.name)
        }
        put("appRules", rulesObj)
        put("reaction", norm.reaction.name)
        put("freezeDurationMinutes", norm.freezeDurationMinutes)
        if (norm.targetFortressId != null) {
            put("targetFortressId", norm.targetFortressId)
        } else {
            put("targetFortressId", JSONObject.NULL)
        }
    }

    companion object {
        const val DEFAULT_FREEZE_MINUTES = 5
        const val MIN_FREEZE_MINUTES = 1
        const val MAX_FREEZE_MINUTES = 1440

        fun fromMap(map: Any?): HiddenBrowserShieldConfig {
            val typedMap = map as? Map<*, *> ?: return HiddenBrowserShieldConfig()
            val isEnabled = typedMap["isEnabled"] as? Boolean ?: false
            val rawRules = typedMap["appRules"] as? Map<*, *>
            val parsedRules = LinkedHashMap<String, HiddenBrowserBlockMode>()
            if (rawRules != null) {
                for ((rawKey, rawVal) in rawRules) {
                    val pkg = (rawKey as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val mode = HiddenBrowserBlockMode.fromString(rawVal as? String)
                    parsedRules[pkg] = mode
                }
            }
            val reaction = HiddenBrowserReaction.fromString(typedMap["reaction"] as? String)
            val rawMins = (typedMap["freezeDurationMinutes"] as? Number)?.toInt() ?: DEFAULT_FREEZE_MINUTES
            val targetFortressId = (typedMap["targetFortressId"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            return HiddenBrowserShieldConfig(
                isEnabled = isEnabled,
                appRules = parsedRules,
                reaction = reaction,
                freezeDurationMinutes = rawMins.coerceIn(MIN_FREEZE_MINUTES, MAX_FREEZE_MINUTES),
                targetFortressId = targetFortressId
            ).normalized()
        }

        fun fromJson(json: JSONObject?): HiddenBrowserShieldConfig {
            if (json == null) return HiddenBrowserShieldConfig()
            val isEnabled = json.optBoolean("isEnabled", false)
            val rulesObj = json.optJSONObject("appRules")
            val parsedRules = LinkedHashMap<String, HiddenBrowserBlockMode>()
            if (rulesObj != null) {
                val keys = rulesObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val pkg = key.trim().takeIf { it.isNotEmpty() } ?: continue
                    val mode = HiddenBrowserBlockMode.fromString(rulesObj.optString(key, ""))
                    parsedRules[pkg] = mode
                }
            }
            val reaction = HiddenBrowserReaction.fromString(
                if (json.has("reaction") && !json.isNull("reaction")) json.optString("reaction") else null
            )
            val rawMins = json.optInt("freezeDurationMinutes", DEFAULT_FREEZE_MINUTES)
            val targetFortressId = if (json.has("targetFortressId") && !json.isNull("targetFortressId")) {
                json.optString("targetFortressId", "").trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            return HiddenBrowserShieldConfig(
                isEnabled = isEnabled,
                appRules = parsedRules,
                reaction = reaction,
                freezeDurationMinutes = rawMins.coerceIn(MIN_FREEZE_MINUTES, MAX_FREEZE_MINUTES),
                targetFortressId = targetFortressId
            ).normalized()
        }
    }
}
