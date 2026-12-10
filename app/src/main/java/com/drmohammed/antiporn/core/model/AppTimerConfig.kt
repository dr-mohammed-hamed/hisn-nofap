package com.drmohammed.antiporn.core.model

import org.json.JSONObject

/**
 * Shared daily usage budget across a group of apps (e.g. "Social Media = 60m").
 */
data class AppTimerGroup(
    val id: String,
    val name: String,
    val packages: Set<String>,
    val dailyLimitMinutes: Int,
    val isEnabled: Boolean = true
) {
    fun normalized(): AppTimerGroup? {
        val cleanId = id.trim()
        val cleanName = name.trim()
        val cleanPkgs = packages.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        if (cleanId.isBlank() || cleanName.isBlank() || cleanPkgs.isEmpty() || dailyLimitMinutes <= 0) return null
        return copy(
            id = cleanId,
            name = cleanName,
            packages = cleanPkgs,
            dailyLimitMinutes = dailyLimitMinutes.coerceIn(AppTimerConfig.MIN_LIMIT_MINUTES, AppTimerConfig.MAX_LIMIT_MINUTES)
        )
    }
}

/**
 * Policy configuration for per-app daily usage quotas ("الوقت المتاح للتطبيق"),
 * shared app group budgets, continuous session caps, analytics exclusions, and custom block message.
 */
data class AppTimerConfig(
    val isEnabled: Boolean = true,
    val dailyLimitsMinutes: Map<String, Int> = emptyMap(),
    val guardianFloorLimitsMinutes: Map<String, Int> = emptyMap(),
    val warnAt5Minutes: Boolean = true,
    val warnAt1Minute: Boolean = true,
    val appGroups: List<AppTimerGroup> = emptyList(),
    val maxSessionMinutes: Map<String, Int> = emptyMap(),
    val sessionCooldownMinutes: Int = DEFAULT_SESSION_COOLDOWN_MINUTES,
    val excludedAnalyticsPackages: Set<String> = emptySet(),
    val customBlockMessage: String = ""
) {
    fun isEffectivelyActive(): Boolean =
        isEnabled && (
            dailyLimitsMinutes.isNotEmpty() ||
                appGroups.any { it.isEnabled && it.packages.isNotEmpty() } ||
                maxSessionMinutes.isNotEmpty()
            )

    fun limitMinutesFor(packageName: String): Int? =
        if (!isEnabled) null else dailyLimitsMinutes[packageName]?.takeIf { it > 0 }

    fun maxSessionMinutesFor(packageName: String): Int? =
        if (!isEnabled) null else maxSessionMinutes[packageName]?.takeIf { it > 0 }

    fun activeGroupsFor(packageName: String): List<AppTimerGroup> =
        if (!isEnabled) emptyList() else appGroups.filter { it.isEnabled && packageName in it.packages }

    fun trackedPackages(): Set<String> {
        if (!isEnabled) return emptySet()
        val set = linkedSetOf<String>()
        set.addAll(dailyLimitsMinutes.keys)
        set.addAll(maxSessionMinutes.keys)
        appGroups.filter { it.isEnabled }.forEach { set.addAll(it.packages) }
        return set
    }

    fun normalized(): AppTimerConfig = copy(
        dailyLimitsMinutes = dailyLimitsMinutes
            .filter { (pkg, mins) -> pkg.isNotBlank() && mins > 0 }
            .mapValues { (_, mins) -> mins.coerceIn(MIN_LIMIT_MINUTES, MAX_LIMIT_MINUTES) },
        guardianFloorLimitsMinutes = guardianFloorLimitsMinutes
            .filter { (pkg, mins) -> pkg.isNotBlank() && mins > 0 }
            .mapValues { (_, mins) -> mins.coerceIn(MIN_LIMIT_MINUTES, MAX_LIMIT_MINUTES) },
        appGroups = appGroups.mapNotNull { it.normalized() }.distinctBy { it.id },
        maxSessionMinutes = maxSessionMinutes
            .filter { (pkg, mins) -> pkg.isNotBlank() && mins > 0 }
            .mapValues { (_, mins) -> mins.coerceIn(MIN_LIMIT_MINUTES, MAX_LIMIT_MINUTES) },
        sessionCooldownMinutes = sessionCooldownMinutes.coerceIn(MIN_SESSION_COOLDOWN_MINUTES, MAX_SESSION_COOLDOWN_MINUTES),
        excludedAnalyticsPackages = excludedAnalyticsPackages.map { it.trim() }.filter { it.isNotBlank() }.toSet(),
        customBlockMessage = customBlockMessage.trim().take(MAX_CUSTOM_BLOCK_MESSAGE_LEN)
    )

    fun toMap(): Map<String, Any?> = AppTimerPolicyCodec.toMap(this)

    fun toJson(): JSONObject = AppTimerPolicyCodec.toJson(this)

    companion object {
        const val MIN_LIMIT_MINUTES = 1
        const val MAX_LIMIT_MINUTES = 720
        const val DEFAULT_SESSION_COOLDOWN_MINUTES = 10
        const val MIN_SESSION_COOLDOWN_MINUTES = 1
        const val MAX_SESSION_COOLDOWN_MINUTES = 120
        const val MAX_CUSTOM_BLOCK_MESSAGE_LEN = 160
        val QUICK_PRESET_MINUTES = listOf(15, 30, 45, 60)

        fun fromMap(raw: Any?): AppTimerConfig = AppTimerPolicyCodec.fromMap(raw)

        fun fromJson(json: JSONObject?): AppTimerConfig = AppTimerPolicyCodec.fromJson(json)
    }
}
