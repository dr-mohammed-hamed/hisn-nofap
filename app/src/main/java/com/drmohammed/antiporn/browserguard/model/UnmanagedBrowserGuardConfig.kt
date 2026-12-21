package com.drmohammed.antiporn.browserguard.model

import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import org.json.JSONObject

/**
 * Enforcement reaction when an unmanaged browser accesses a blocked URL
 * while Local VPN filtering is off.
 */
enum class UnmanagedBrowserReaction {
    EXIT_HOME,
    BACK_THEN_HOME,
    SUSPEND_BROWSER,
    ALLOW_UNRESTRICTED;

    companion object {
        fun fromString(raw: String?): UnmanagedBrowserReaction {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: EXIT_HOME
        }
    }
}

/**
 * Policy configuration for enforcing custom website rules inside unmanaged browsers
 * (browsers that do not enforce Chromium managed restrictions).
 */
data class UnmanagedBrowserGuardConfig(
    val isEnabled: Boolean = true,
    val defaultReaction: UnmanagedBrowserReaction = UnmanagedBrowserReaction.EXIT_HOME,
    val perBrowserReactions: Map<String, UnmanagedBrowserReaction> = emptyMap()
) {

    fun reactionFor(packageName: String): UnmanagedBrowserReaction =
        perBrowserReactions[packageName] ?: defaultReaction

    fun isEffectivelyActiveForUrlGuard(policy: DevicePolicyBundle): Boolean {
        if (!isEnabled) return false
        if (policy.isFullSystemFilteringEnabled) return false
        return policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY ||
            policy.customBlockedUrls.isNotEmpty() ||
            policy.isTelegramWebBlocked
    }

    fun needsAccessibilityFor(packageName: String): Boolean {
        val reaction = reactionFor(packageName)
        return reaction == UnmanagedBrowserReaction.EXIT_HOME ||
            reaction == UnmanagedBrowserReaction.BACK_THEN_HOME
    }

    fun normalized(): UnmanagedBrowserGuardConfig {
        val cleaned = LinkedHashMap<String, UnmanagedBrowserReaction>(perBrowserReactions.size)
        for ((rawPkg, reaction) in perBrowserReactions) {
            val trimmed = rawPkg.trim()
            if (trimmed.isNotEmpty()) {
                cleaned[trimmed] = reaction
            }
        }
        return copy(perBrowserReactions = cleaned)
    }

    fun toMap(): Map<String, Any> {
        val norm = normalized()
        val wireReactions = LinkedHashMap<String, String>(norm.perBrowserReactions.size)
        for ((pkg, reaction) in norm.perBrowserReactions) {
            wireReactions[pkg] = reaction.name
        }
        return mapOf(
            "isEnabled" to norm.isEnabled,
            "defaultReaction" to norm.defaultReaction.name,
            "perBrowserReactions" to wireReactions
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        val norm = normalized()
        put("isEnabled", norm.isEnabled)
        put("defaultReaction", norm.defaultReaction.name)
        val reactionsObj = JSONObject()
        for ((pkg, reaction) in norm.perBrowserReactions) {
            reactionsObj.put(pkg, reaction.name)
        }
        put("perBrowserReactions", reactionsObj)
    }

    companion object {
        fun fromMap(map: Any?): UnmanagedBrowserGuardConfig {
            val typedMap = map as? Map<*, *> ?: return UnmanagedBrowserGuardConfig()
            val isEnabled = typedMap["isEnabled"] as? Boolean ?: true
            val defaultReaction = UnmanagedBrowserReaction.fromString(
                typedMap["defaultReaction"] as? String
            )
            val rawReactions = typedMap["perBrowserReactions"] as? Map<*, *>
            val parsed = LinkedHashMap<String, UnmanagedBrowserReaction>()
            if (rawReactions != null) {
                for ((rawKey, rawVal) in rawReactions) {
                    val pkg = (rawKey as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    parsed[pkg] = UnmanagedBrowserReaction.fromString(rawVal as? String)
                }
            }
            return UnmanagedBrowserGuardConfig(
                isEnabled = isEnabled,
                defaultReaction = defaultReaction,
                perBrowserReactions = parsed
            ).normalized()
        }

        fun fromJson(json: JSONObject?): UnmanagedBrowserGuardConfig {
            if (json == null) return UnmanagedBrowserGuardConfig()
            val isEnabled = json.optBoolean("isEnabled", true)
            val defaultReaction = UnmanagedBrowserReaction.fromString(
                if (json.has("defaultReaction") && !json.isNull("defaultReaction")) {
                    json.optString("defaultReaction")
                } else {
                    null
                }
            )
            val reactionsObj = json.optJSONObject("perBrowserReactions")
            val parsed = LinkedHashMap<String, UnmanagedBrowserReaction>()
            if (reactionsObj != null) {
                val keys = reactionsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val pkg = key.trim().takeIf { it.isNotEmpty() } ?: continue
                    parsed[pkg] = UnmanagedBrowserReaction.fromString(reactionsObj.optString(key, ""))
                }
            }
            return UnmanagedBrowserGuardConfig(
                isEnabled = isEnabled,
                defaultReaction = defaultReaction,
                perBrowserReactions = parsed
            ).normalized()
        }
    }
}
