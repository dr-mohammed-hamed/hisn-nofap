package com.drmohammed.antiporn.core.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Codec and comparison helper for [AppTimerConfig], keeping [DevicePolicyBundle] concise.
 */
object AppTimerPolicyCodec {

    fun toMap(config: AppTimerConfig): Map<String, Any?> {
        val clean = config.normalized()
        return hashMapOf<String, Any?>(
            "isEnabled" to clean.isEnabled,
            "dailyLimitsMinutes" to clean.dailyLimitsMinutes.toMap(),
            "guardianFloorLimitsMinutes" to clean.guardianFloorLimitsMinutes.toMap(),
            "warnAt5Minutes" to clean.warnAt5Minutes,
            "warnAt1Minute" to clean.warnAt1Minute,
            "appGroups" to clean.appGroups.map { group ->
                hashMapOf<String, Any?>(
                    "id" to group.id,
                    "name" to group.name,
                    "packages" to group.packages.toList(),
                    "dailyLimitMinutes" to group.dailyLimitMinutes,
                    "isEnabled" to group.isEnabled
                )
            },
            "maxSessionMinutes" to clean.maxSessionMinutes.toMap(),
            "sessionCooldownMinutes" to clean.sessionCooldownMinutes,
            "excludedAnalyticsPackages" to clean.excludedAnalyticsPackages.toList(),
            "customBlockMessage" to clean.customBlockMessage
        )
    }

    fun toJson(config: AppTimerConfig): JSONObject {
        val clean = config.normalized()
        val limitsJson = JSONObject()
        clean.dailyLimitsMinutes.forEach { (pkg, mins) -> limitsJson.put(pkg, mins) }

        val floorJson = JSONObject()
        clean.guardianFloorLimitsMinutes.forEach { (pkg, mins) -> floorJson.put(pkg, mins) }

        val sessionJson = JSONObject()
        clean.maxSessionMinutes.forEach { (pkg, mins) -> sessionJson.put(pkg, mins) }

        val groupsArray = JSONArray()
        clean.appGroups.forEach { group ->
            groupsArray.put(
                JSONObject().apply {
                    put("id", group.id)
                    put("name", group.name)
                    put("packages", JSONArray(group.packages.toList()))
                    put("dailyLimitMinutes", group.dailyLimitMinutes)
                    put("isEnabled", group.isEnabled)
                }
            )
        }

        return JSONObject().apply {
            put("isEnabled", clean.isEnabled)
            put("dailyLimitsMinutes", limitsJson)
            put("guardianFloorLimitsMinutes", floorJson)
            put("warnAt5Minutes", clean.warnAt5Minutes)
            put("warnAt1Minute", clean.warnAt1Minute)
            put("appGroups", groupsArray)
            put("maxSessionMinutes", sessionJson)
            put("sessionCooldownMinutes", clean.sessionCooldownMinutes)
            put("excludedAnalyticsPackages", JSONArray(clean.excludedAnalyticsPackages.toList()))
            put("customBlockMessage", clean.customBlockMessage)
        }
    }

    fun fromMap(raw: Any?): AppTimerConfig {
        val map = raw as? Map<*, *> ?: return AppTimerConfig()
        val isEnabled = (map["isEnabled"] as? Boolean) ?: true
        val warn5 = (map["warnAt5Minutes"] as? Boolean) ?: true
        val warn1 = (map["warnAt1Minute"] as? Boolean) ?: true
        val dailyLimits = parseIntMapFromAny(map["dailyLimitsMinutes"])
        val floorLimits = parseIntMapFromAny(map["guardianFloorLimitsMinutes"])
        val groups = parseGroupsFromAny(map["appGroups"])
        val maxSessions = parseIntMapFromAny(map["maxSessionMinutes"])
        val cooldown = (map["sessionCooldownMinutes"] as? Number)?.toInt()
            ?: AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES
        val excluded = (map["excludedAnalyticsPackages"] as? Iterable<*>)
            ?.mapNotNull { it as? String }
            ?.toSet()
            ?: emptySet()
        val customMsg = (map["customBlockMessage"] as? String).orEmpty()

        return AppTimerConfig(
            isEnabled = isEnabled,
            dailyLimitsMinutes = dailyLimits,
            guardianFloorLimitsMinutes = floorLimits,
            warnAt5Minutes = warn5,
            warnAt1Minute = warn1,
            appGroups = groups,
            maxSessionMinutes = maxSessions,
            sessionCooldownMinutes = cooldown,
            excludedAnalyticsPackages = excluded,
            customBlockMessage = customMsg
        ).normalized()
    }

    fun fromJson(json: JSONObject?): AppTimerConfig {
        if (json == null) return AppTimerConfig()
        val isEnabled = json.optBoolean("isEnabled", true)
        val warn5 = json.optBoolean("warnAt5Minutes", true)
        val warn1 = json.optBoolean("warnAt1Minute", true)
        val dailyLimits = parseIntMapFromJson(json.optJSONObject("dailyLimitsMinutes"))
        val floorLimits = parseIntMapFromJson(json.optJSONObject("guardianFloorLimitsMinutes"))
        val groups = parseGroupsFromJson(json.optJSONArray("appGroups"))
        val maxSessions = parseIntMapFromJson(json.optJSONObject("maxSessionMinutes"))
        val cooldown = json.optInt("sessionCooldownMinutes", AppTimerConfig.DEFAULT_SESSION_COOLDOWN_MINUTES)
        val excluded = parseStringSetFromJson(json.optJSONArray("excludedAnalyticsPackages"))
        val customMsg = json.optNonNullString("customBlockMessage")

        return AppTimerConfig(
            isEnabled = isEnabled,
            dailyLimitsMinutes = dailyLimits,
            guardianFloorLimitsMinutes = floorLimits,
            warnAt5Minutes = warn5,
            warnAt1Minute = warn1,
            appGroups = groups,
            maxSessionMinutes = maxSessions,
            sessionCooldownMinutes = cooldown,
            excludedAnalyticsPackages = excluded,
            customBlockMessage = customMsg
        ).normalized()
    }

    fun hasSupervisoryDiff(cloud: AppTimerConfig, current: AppTimerConfig): Boolean =
        cloud.normalized() != current.normalized()

    private fun parseGroupsFromAny(raw: Any?): List<AppTimerGroup> {
        val list = raw as? Iterable<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val id = m["id"] as? String ?: return@mapNotNull null
            val name = m["name"] as? String ?: return@mapNotNull null
            val pkgs = (m["packages"] as? Iterable<*>)?.mapNotNull { it as? String }?.toSet() ?: emptySet()
            val limit = (m["dailyLimitMinutes"] as? Number)?.toInt() ?: return@mapNotNull null
            val enabled = (m["isEnabled"] as? Boolean) ?: true
            AppTimerGroup(id, name, pkgs, limit, enabled).normalized()
        }
    }

    private fun parseGroupsFromJson(arr: JSONArray?): List<AppTimerGroup> {
        if (arr == null) return emptyList()
        val result = mutableListOf<AppTimerGroup>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optNonNullString("id")
            val name = obj.optNonNullString("name")
            val pkgs = parseStringSetFromJson(obj.optJSONArray("packages"))
            val limit = obj.optInt("dailyLimitMinutes", -1)
            val enabled = obj.optBoolean("isEnabled", true)
            AppTimerGroup(id, name, pkgs, limit, enabled).normalized()?.let { result.add(it) }
        }
        return result
    }

    private fun parseStringSetFromJson(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val result = linkedSetOf<String>()
        for (i in 0 until arr.length()) {
            val s = (if (arr.isNull(i)) "" else arr.optString(i, "")).trim()
            if (s.isNotBlank()) result.add(s)
        }
        return result
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private fun parseIntMapFromAny(raw: Any?): Map<String, Int> {
        val rawMap = raw as? Map<*, *> ?: return emptyMap()
        val result = linkedMapOf<String, Int>()
        for ((k, v) in rawMap) {
            val pkg = k as? String ?: continue
            val mins = (v as? Number)?.toInt() ?: continue
            if (pkg.isNotBlank() && mins > 0) {
                result[pkg] = mins.coerceIn(AppTimerConfig.MIN_LIMIT_MINUTES, AppTimerConfig.MAX_LIMIT_MINUTES)
            }
        }
        return result
    }

    private fun parseIntMapFromJson(obj: JSONObject?): Map<String, Int> {
        if (obj == null) return emptyMap()
        val result = linkedMapOf<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val pkg = keys.next()
            val mins = obj.optInt(pkg, -1)
            if (pkg.isNotBlank() && mins > 0) {
                result[pkg] = mins.coerceIn(AppTimerConfig.MIN_LIMIT_MINUTES, AppTimerConfig.MAX_LIMIT_MINUTES)
            }
        }
        return result
    }
}
