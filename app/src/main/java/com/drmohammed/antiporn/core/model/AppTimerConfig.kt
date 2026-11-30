package com.drmohammed.antiporn.core.model

import org.json.JSONObject

/**
 * Policy configuration for per-app daily usage quotas ("الوقت المتاح للتطبيق").
 * Stored inside [DevicePolicyBundle] and synced between Guardian and Ward.
 */
data class AppTimerConfig(
    val isEnabled: Boolean = true,
    val dailyLimitsMinutes: Map<String, Int> = emptyMap(),
    val guardianFloorLimitsMinutes: Map<String, Int> = emptyMap(),
    val warnAt5Minutes: Boolean = true,
    val warnAt1Minute: Boolean = true
) {
    fun isEffectivelyActive(): Boolean = isEnabled && dailyLimitsMinutes.isNotEmpty()

    fun limitMinutesFor(packageName: String): Int? =
        if (!isEnabled) null else dailyLimitsMinutes[packageName]?.takeIf { it > 0 }

    fun normalized(): AppTimerConfig = copy(
        dailyLimitsMinutes = dailyLimitsMinutes
            .filter { (pkg, mins) -> pkg.isNotBlank() && mins > 0 }
            .mapValues { (_, mins) -> mins.coerceIn(MIN_LIMIT_MINUTES, MAX_LIMIT_MINUTES) },
        guardianFloorLimitsMinutes = guardianFloorLimitsMinutes
            .filter { (pkg, mins) -> pkg.isNotBlank() && mins > 0 }
            .mapValues { (_, mins) -> mins.coerceIn(MIN_LIMIT_MINUTES, MAX_LIMIT_MINUTES) }
    )

    fun toMap(): Map<String, Any?> = AppTimerPolicyCodec.toMap(this)

    fun toJson(): JSONObject = AppTimerPolicyCodec.toJson(this)

    companion object {
        const val MIN_LIMIT_MINUTES = 1
        const val MAX_LIMIT_MINUTES = 720
        val QUICK_PRESET_MINUTES = listOf(15, 30, 45, 60)

        fun fromMap(raw: Any?): AppTimerConfig = AppTimerPolicyCodec.fromMap(raw)

        fun fromJson(json: JSONObject?): AppTimerConfig = AppTimerPolicyCodec.fromJson(json)
    }
}
