package com.drmohammed.antiporn.core.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class NewInstallFreezeMode {
    OFF,
    ALL,
    CUSTOM;

    companion object {
        fun fromString(raw: String?): NewInstallFreezeMode =
            fromStringOrNull(raw) ?: OFF

        fun fromStringOrNull(raw: String?): NewInstallFreezeMode? =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Policy configuration for selective or full auto-freezing of newly installed apps.
 * Backward-compatible with legacy `DevicePolicyBundle.lockNewInstallsUntilApproved`.
 */
data class NewInstallFreezeConfig(
    val mode: NewInstallFreezeMode = NewInstallFreezeMode.OFF,
    val frozenCategories: Set<String> = emptySet(),
    val freezeUnmanagedBrowsers: Boolean = false,
    val freezeVpnApps: Boolean = false,
    val customPackages: Set<String> = emptySet(),
    val excludedPackages: Set<String> = emptySet()
) {
    fun isActive(): Boolean = when (mode) {
        NewInstallFreezeMode.OFF -> false
        NewInstallFreezeMode.ALL -> true
        NewInstallFreezeMode.CUSTOM -> hasAnyCustomRule()
    }

    fun hasAnyCustomRule(): Boolean =
        frozenCategories.isNotEmpty() ||
            freezeUnmanagedBrowsers ||
            freezeVpnApps ||
            customPackages.isNotEmpty()

    fun normalized(): NewInstallFreezeConfig {
        val cleanCategories = frozenCategories
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
        val cleanPackages = customPackages
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
        val cleanExcluded = excludedPackages
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it !in cleanPackages }
            .toSet()
        val effectiveMode = if (
            mode == NewInstallFreezeMode.CUSTOM &&
            cleanCategories.isEmpty() &&
            !freezeUnmanagedBrowsers &&
            !freezeVpnApps &&
            cleanPackages.isEmpty()
        ) {
            NewInstallFreezeMode.OFF
        } else {
            mode
        }
        return copy(
            mode = effectiveMode,
            frozenCategories = cleanCategories,
            customPackages = cleanPackages,
            excludedPackages = cleanExcluded
        )
    }

    fun toMap(): Map<String, Any> {
        val norm = normalized()
        return mapOf(
            "mode" to norm.mode.name,
            "frozenCategories" to norm.frozenCategories.sorted(),
            "freezeUnmanagedBrowsers" to norm.freezeUnmanagedBrowsers,
            "freezeVpnApps" to norm.freezeVpnApps,
            "customPackages" to norm.customPackages.sorted(),
            "excludedPackages" to norm.excludedPackages.sorted()
        )
    }

    fun toJson(): JSONObject {
        val norm = normalized()
        return JSONObject().apply {
            put("mode", norm.mode.name)
            put("frozenCategories", JSONArray(norm.frozenCategories.sorted()))
            put("freezeUnmanagedBrowsers", norm.freezeUnmanagedBrowsers)
            put("freezeVpnApps", norm.freezeVpnApps)
            put("customPackages", JSONArray(norm.customPackages.sorted()))
            put("excludedPackages", JSONArray(norm.excludedPackages.sorted()))
        }
    }

    companion object {
        fun fromMap(raw: Any?, legacyLockNewInstalls: Boolean = false): NewInstallFreezeConfig {
            val map = raw as? Map<*, *>
            if (map == null) {
                return if (legacyLockNewInstalls) {
                    NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
                } else {
                    NewInstallFreezeConfig()
                }
            }
            val mode = NewInstallFreezeMode.fromStringOrNull(map["mode"] as? String)
                ?: if (legacyLockNewInstalls) NewInstallFreezeMode.ALL else NewInstallFreezeMode.OFF
            val categories = (map["frozenCategories"] as? Iterable<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            val unmanagedBrowsers = map["freezeUnmanagedBrowsers"] as? Boolean ?: false
            val vpnApps = map["freezeVpnApps"] as? Boolean ?: false
            val packages = (map["customPackages"] as? Iterable<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            val excluded = (map["excludedPackages"] as? Iterable<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            return NewInstallFreezeConfig(
                mode = mode,
                frozenCategories = categories,
                freezeUnmanagedBrowsers = unmanagedBrowsers,
                freezeVpnApps = vpnApps,
                customPackages = packages,
                excludedPackages = excluded
            ).normalized()
        }

        fun fromJson(json: JSONObject?, legacyLockNewInstalls: Boolean = false): NewInstallFreezeConfig {
            if (json == null) {
                return if (legacyLockNewInstalls) {
                    NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
                } else {
                    NewInstallFreezeConfig()
                }
            }
            val mode = NewInstallFreezeMode.fromStringOrNull(
                if (json.has("mode") && !json.isNull("mode")) json.optString("mode") else null
            ) ?: if (legacyLockNewInstalls) NewInstallFreezeMode.ALL else NewInstallFreezeMode.OFF
            val categories = readStringSet(json.optJSONArray("frozenCategories"))
            val unmanagedBrowsers = json.optBoolean("freezeUnmanagedBrowsers", false)
            val vpnApps = json.optBoolean("freezeVpnApps", false)
            val packages = readStringSet(json.optJSONArray("customPackages"))
            val excluded = readStringSet(json.optJSONArray("excludedPackages"))
            return NewInstallFreezeConfig(
                mode = mode,
                frozenCategories = categories,
                freezeUnmanagedBrowsers = unmanagedBrowsers,
                freezeVpnApps = vpnApps,
                customPackages = packages,
                excludedPackages = excluded
            ).normalized()
        }

        private fun readStringSet(array: JSONArray?): Set<String> {
            if (array == null) return emptySet()
            val out = LinkedHashSet<String>(array.length())
            for (i in 0 until array.length()) {
                val item = (array.opt(i) as? String)?.trim() ?: continue
                if (item.isNotEmpty()) out.add(item)
            }
            return out
        }
    }
}
