package com.drmohammed.antiporn.data.model

/**
 * Data Transfer Object representing an installed application on the device.
 * Used for synchronization with cloud inventory and parental control inspection.
 */
data class InstalledAppDto(
    val packageName: String,
    val appName: String,
    val isSystem: Boolean = false,
    val isSuspended: Boolean = false,
    val isCurfewWhitelisted: Boolean = false,
    val isCurfewVpnBypassed: Boolean = false,
    val isProtected: Boolean = false,
    val isAiScanTarget: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val activeFreezeOwners: List<String> = emptyList(),
    val freezeUntilEpochMs: Long? = null,
    val dailyUsedSecondsToday: Int = 0,
    val dailyUsageDayKey: String? = null,
    val isBrowser: Boolean = false,
    val isHiddenFallback: Boolean = false
) {

    /**
     * Converts this DTO to a Map suitable for Firestore serialization.
     * Optional lease and timer telemetry fields are omitted unless populated
     * to keep remote `/inventories` documents compact.
     */
    fun toMap(): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>(
            "packageName" to packageName,
            "appName" to appName,
            "isSystem" to isSystem,
            "isSuspended" to isSuspended,
            "isCurfewWhitelisted" to isCurfewWhitelisted,
            "isCurfewVpnBypassed" to isCurfewVpnBypassed,
            "isProtected" to isProtected,
            "isAiScanTarget" to isAiScanTarget,
            "updatedAt" to updatedAt
        )
        if (activeFreezeOwners.isNotEmpty()) {
            map["activeFreezeOwners"] = activeFreezeOwners
        }
        val freezeUntil = freezeUntilEpochMs
        if (freezeUntil != null && freezeUntil > 0L) {
            map["freezeUntilEpochMs"] = freezeUntil
        }
        if (dailyUsedSecondsToday > 0) {
            map["dailyUsedSecondsToday"] = dailyUsedSecondsToday
        }
        val dayKey = dailyUsageDayKey
        if (!dayKey.isNullOrBlank()) {
            map["dailyUsageDayKey"] = dayKey
        }
        if (isBrowser) {
            map["isBrowser"] = true
        }
        if (isHiddenFallback) {
            map["isHiddenFallback"] = true
        }
        return map
    }

    companion object {
        /**
         * Reconstructs an [InstalledAppDto] instance from a Firestore document map.
         */
        fun fromMap(map: Map<String, Any?>): InstalledAppDto {
            val freezeOwners = (map["activeFreezeOwners"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                ?: emptyList()
            val freezeUntil = (map["freezeUntilEpochMs"] as? Number)?.toLong()?.takeIf { it > 0L }
            val usedSec = ((map["dailyUsedSecondsToday"] as? Number)?.toInt() ?: 0).coerceAtLeast(0)
            val usageDayKey = (map["dailyUsageDayKey"] as? String)?.takeIf { it.isNotBlank() }
            return InstalledAppDto(
                packageName = map["packageName"] as? String ?: "",
                appName = map["appName"] as? String ?: "",
                isSystem = map["isSystem"] as? Boolean ?: false,
                isSuspended = map["isSuspended"] as? Boolean ?: false,
                isCurfewWhitelisted = map["isCurfewWhitelisted"] as? Boolean ?: false,
                isCurfewVpnBypassed = map["isCurfewVpnBypassed"] as? Boolean ?: false,
                isProtected = map["isProtected"] as? Boolean ?: false,
                isAiScanTarget = map["isAiScanTarget"] as? Boolean ?: false,
                updatedAt = (map["updatedAt"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                activeFreezeOwners = freezeOwners,
                freezeUntilEpochMs = freezeUntil,
                dailyUsedSecondsToday = usedSec,
                dailyUsageDayKey = usageDayKey,
                isBrowser = map["isBrowser"] as? Boolean ?: false,
                isHiddenFallback = map["isHiddenFallback"] as? Boolean ?: false
            )
        }
    }
}
