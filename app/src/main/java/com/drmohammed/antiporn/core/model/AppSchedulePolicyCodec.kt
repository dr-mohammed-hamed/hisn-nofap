package com.drmohammed.antiporn.core.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Codec and comparison helper for [AppScheduleConfig], keeping [DevicePolicyBundle] concise.
 */
object AppSchedulePolicyCodec {

    private const val KEY_IS_ENABLED = "isEnabled"
    private const val KEY_APP_SCHEDULES = "appSchedules"
    private const val KEY_GUARDIAN_LOCKED = "guardianLockedSchedules"
    private const val KEY_START_MIN = "startMinuteOfDay"
    private const val KEY_END_MIN = "endMinuteOfDay"
    private const val KEY_DAYS_MASK = "daysOfWeekMask"

    fun toMap(config: AppScheduleConfig): Map<String, Any?> {
        val clean = config.normalized()
        return hashMapOf<String, Any?>(
            KEY_IS_ENABLED to clean.isEnabled,
            KEY_APP_SCHEDULES to encodeScheduleMap(clean.appSchedules),
            KEY_GUARDIAN_LOCKED to encodeScheduleMap(clean.guardianLockedSchedules)
        )
    }

    fun toJson(config: AppScheduleConfig): JSONObject {
        val clean = config.normalized()
        return JSONObject().apply {
            put(KEY_IS_ENABLED, clean.isEnabled)
            put(KEY_APP_SCHEDULES, encodeScheduleJson(clean.appSchedules))
            put(KEY_GUARDIAN_LOCKED, encodeScheduleJson(clean.guardianLockedSchedules))
        }
    }

    fun fromMap(raw: Any?): AppScheduleConfig {
        val map = raw as? Map<*, *> ?: return AppScheduleConfig()
        val isEnabled = (map[KEY_IS_ENABLED] as? Boolean) ?: true
        val schedules = parseScheduleMapFromAny(map[KEY_APP_SCHEDULES])
        val locked = parseScheduleMapFromAny(map[KEY_GUARDIAN_LOCKED])
        return AppScheduleConfig(
            isEnabled = isEnabled,
            appSchedules = schedules,
            guardianLockedSchedules = locked
        ).normalized()
    }

    fun fromJson(json: JSONObject?): AppScheduleConfig {
        if (json == null) return AppScheduleConfig()
        val isEnabled = json.optBoolean(KEY_IS_ENABLED, true)
        val schedules = parseScheduleMapFromJson(json.optJSONObject(KEY_APP_SCHEDULES))
        val locked = parseScheduleMapFromJson(json.optJSONObject(KEY_GUARDIAN_LOCKED))
        return AppScheduleConfig(
            isEnabled = isEnabled,
            appSchedules = schedules,
            guardianLockedSchedules = locked
        ).normalized()
    }

    fun hasSupervisoryDiff(cloud: AppScheduleConfig, current: AppScheduleConfig): Boolean =
        cloud.normalized() != current.normalized()

    private fun encodeScheduleMap(
        source: Map<String, List<AppScheduleWindow>>
    ): Map<String, List<Map<String, Any?>>> =
        source.mapValues { (_, windows) ->
            windows.map { w ->
                hashMapOf<String, Any?>(
                    KEY_START_MIN to w.startMinuteOfDay,
                    KEY_END_MIN to w.endMinuteOfDay,
                    KEY_DAYS_MASK to w.daysOfWeekMask,
                    KEY_IS_ENABLED to w.isEnabled
                )
            }
        }

    private fun encodeScheduleJson(source: Map<String, List<AppScheduleWindow>>): JSONObject {
        val root = JSONObject()
        source.forEach { (pkg, windows) ->
            val arr = JSONArray()
            windows.forEach { w ->
                arr.put(
                    JSONObject().apply {
                        put(KEY_START_MIN, w.startMinuteOfDay)
                        put(KEY_END_MIN, w.endMinuteOfDay)
                        put(KEY_DAYS_MASK, w.daysOfWeekMask)
                        put(KEY_IS_ENABLED, w.isEnabled)
                    }
                )
            }
            root.put(pkg, arr)
        }
        return root
    }

    private fun parseScheduleMapFromAny(raw: Any?): Map<String, List<AppScheduleWindow>> {
        val rawMap = raw as? Map<*, *> ?: return emptyMap()
        val result = linkedMapOf<String, List<AppScheduleWindow>>()
        for ((k, v) in rawMap) {
            val pkg = (k as? String)?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val list = (v as? List<*>) ?: continue
            val windows = list.mapNotNull { item ->
                val m = item as? Map<*, *> ?: return@mapNotNull null
                val start = (m[KEY_START_MIN] as? Number)?.toInt() ?: return@mapNotNull null
                val end = (m[KEY_END_MIN] as? Number)?.toInt() ?: return@mapNotNull null
                val mask = (m[KEY_DAYS_MASK] as? Number)?.toInt() ?: AppScheduleWindow.ALL_DAYS_MASK
                val enabled = (m[KEY_IS_ENABLED] as? Boolean) ?: true
                AppScheduleWindow(start, end, mask, enabled).normalized()
            }
            if (windows.isNotEmpty()) {
                result[pkg] = windows
            }
        }
        return result
    }

    private fun parseScheduleMapFromJson(obj: JSONObject?): Map<String, List<AppScheduleWindow>> {
        if (obj == null) return emptyMap()
        val result = linkedMapOf<String, List<AppScheduleWindow>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            val pkg = rawKey.trim()
            if (pkg.isBlank()) continue
            val arr = obj.optJSONArray(rawKey) ?: continue
            val windows = buildList {
                for (i in 0 until arr.length()) {
                    val wObj = arr.optJSONObject(i) ?: continue
                    if (!wObj.has(KEY_START_MIN) || !wObj.has(KEY_END_MIN)) continue
                    val start = wObj.optInt(KEY_START_MIN, -1)
                    val end = wObj.optInt(KEY_END_MIN, -1)
                    val mask = wObj.optInt(KEY_DAYS_MASK, AppScheduleWindow.ALL_DAYS_MASK)
                    val enabled = wObj.optBoolean(KEY_IS_ENABLED, true)
                    AppScheduleWindow(start, end, mask, enabled).normalized()?.let { add(it) }
                }
            }
            if (windows.isNotEmpty()) {
                result[pkg] = windows
            }
        }
        return result
    }
}
