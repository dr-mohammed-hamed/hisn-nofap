package com.drmohammed.antiporn.core.model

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
            "warnAt1Minute" to clean.warnAt1Minute
        )
    }

    fun toJson(config: AppTimerConfig): JSONObject {
        val clean = config.normalized()
        val limitsJson = JSONObject()
        clean.dailyLimitsMinutes.forEach { (pkg, mins) -> limitsJson.put(pkg, mins) }

        val floorJson = JSONObject()
        clean.guardianFloorLimitsMinutes.forEach { (pkg, mins) -> floorJson.put(pkg, mins) }

        return JSONObject().apply {
            put("isEnabled", clean.isEnabled)
            put("dailyLimitsMinutes", limitsJson)
            put("guardianFloorLimitsMinutes", floorJson)
            put("warnAt5Minutes", clean.warnAt5Minutes)
            put("warnAt1Minute", clean.warnAt1Minute)
        }
    }

    fun fromMap(raw: Any?): AppTimerConfig {
        val map = raw as? Map<*, *> ?: return AppTimerConfig()
        val isEnabled = (map["isEnabled"] as? Boolean) ?: true
        val warn5 = (map["warnAt5Minutes"] as? Boolean) ?: true
        val warn1 = (map["warnAt1Minute"] as? Boolean) ?: true
        val dailyLimits = parseIntMapFromAny(map["dailyLimitsMinutes"])
        val floorLimits = parseIntMapFromAny(map["guardianFloorLimitsMinutes"])
        return AppTimerConfig(
            isEnabled = isEnabled,
            dailyLimitsMinutes = dailyLimits,
            guardianFloorLimitsMinutes = floorLimits,
            warnAt5Minutes = warn5,
            warnAt1Minute = warn1
        ).normalized()
    }

    fun fromJson(json: JSONObject?): AppTimerConfig {
        if (json == null) return AppTimerConfig()
        val isEnabled = json.optBoolean("isEnabled", true)
        val warn5 = json.optBoolean("warnAt5Minutes", true)
        val warn1 = json.optBoolean("warnAt1Minute", true)
        val dailyLimits = parseIntMapFromJson(json.optJSONObject("dailyLimitsMinutes"))
        val floorLimits = parseIntMapFromJson(json.optJSONObject("guardianFloorLimitsMinutes"))
        return AppTimerConfig(
            isEnabled = isEnabled,
            dailyLimitsMinutes = dailyLimits,
            guardianFloorLimitsMinutes = floorLimits,
            warnAt5Minutes = warn5,
            warnAt1Minute = warn1
        ).normalized()
    }

    fun hasSupervisoryDiff(cloud: AppTimerConfig, current: AppTimerConfig): Boolean =
        cloud.normalized() != current.normalized()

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
