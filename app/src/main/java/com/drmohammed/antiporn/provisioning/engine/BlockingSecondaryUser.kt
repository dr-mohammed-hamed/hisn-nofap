package com.drmohammed.antiporn.provisioning.engine

import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

enum class BlockingUserCategory {
    SECURE_FOLDER,
    DUAL_APP_CLONE,
    PRIVATE_SPACE,
    WORK_PROFILE,
    GUEST_USER,
    SECONDARY_USER
}

data class BlockingSecondaryUser(
    val userId: Int,
    val rawName: String,
    val flagsHex: String,
    val category: BlockingUserCategory,
    val installedAppNames: List<String>,
    val installedPackageNames: List<String>,
    val isAppsInspectionBlocked: Boolean,
    val totalInstalledAppsCount: Int = installedAppNames.size,
    val serialNo: String? = null
) {
    fun toSnapshot(): UserRemovalTargetSnapshot = UserRemovalTargetSnapshot(
        userId = userId,
        rawName = rawName,
        flagsHex = flagsHex,
        serialNo = serialNo
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("userId", userId)
        put("rawName", rawName)
        put("flagsHex", flagsHex)
        put("category", category.name)
        put("installedAppNames", JSONArray(installedAppNames))
        put("installedPackageNames", JSONArray(installedPackageNames))
        put("isAppsInspectionBlocked", isAppsInspectionBlocked)
        put("totalInstalledAppsCount", maxOf(totalInstalledAppsCount, installedAppNames.size))
        if (!serialNo.isNullOrBlank()) put("serialNo", serialNo)
    }

    /**
     * Compact JSON representation safe for Binder IPC, Broadcast extras, Intent extras,
     * and SavedState bundles: caps app names to [MAX_IPC_APP_NAMES], preserves the true
     * total count for "+N more" display, and omits raw package names.
     */
    fun toIpcSummaryJson(): JSONObject = JSONObject().apply {
        val total = maxOf(totalInstalledAppsCount, installedAppNames.size)
        put("userId", userId)
        put("rawName", rawName)
        put("flagsHex", flagsHex)
        put("category", category.name)
        put("installedAppNames", JSONArray(installedAppNames.take(MAX_IPC_APP_NAMES)))
        put("isAppsInspectionBlocked", isAppsInspectionBlocked)
        put("totalInstalledAppsCount", total)
        if (!serialNo.isNullOrBlank()) put("serialNo", serialNo)
    }

    companion object {
        private const val TAG = "AntiPorn_BlkUserModel"
        const val MAX_IPC_APP_NAMES = 6

        private fun optPreservedString(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            return obj.optString(key, "")
        }

        private fun optNonNullString(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            return obj.optString(key, "").takeUnless { it == "null" } ?: ""
        }

        private fun optStringList(obj: JSONObject, key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    if (arr.isNull(i)) continue
                    val value = arr.optString(i, "")
                    if (value.isNotBlank() && value != "null") {
                        add(value)
                    }
                }
            }
        }

        fun fromJson(obj: JSONObject): BlockingSecondaryUser? {
            val userId = obj.optInt("userId", -1)
            if (userId <= 0) return null
            val categoryName = optNonNullString(obj, "category")
            val category = runCatching { BlockingUserCategory.valueOf(categoryName) }.getOrNull() ?: return null
            val appNames = optStringList(obj, "installedAppNames")
            val totalCount = maxOf(obj.optInt("totalInstalledAppsCount", appNames.size), appNames.size)
            return BlockingSecondaryUser(
                userId = userId,
                rawName = optPreservedString(obj, "rawName"),
                flagsHex = optNonNullString(obj, "flagsHex"),
                category = category,
                installedAppNames = appNames,
                installedPackageNames = optStringList(obj, "installedPackageNames"),
                isAppsInspectionBlocked = obj.optBoolean("isAppsInspectionBlocked", false),
                totalInstalledAppsCount = totalCount,
                serialNo = optNonNullString(obj, "serialNo").takeIf { it.isNotBlank() }
            )
        }

        fun listToJson(users: List<BlockingSecondaryUser>): String {
            val arr = JSONArray()
            users.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listToIpcSummaryJson(users: List<BlockingSecondaryUser>): String {
            val arr = JSONArray()
            users.forEach { arr.put(it.toIpcSummaryJson()) }
            return arr.toString()
        }

        fun listFromJson(jsonStr: String?): List<BlockingSecondaryUser> {
            if (jsonStr.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(jsonStr)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        fromJson(obj)?.let { add(it) }
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed deserializing BlockingSecondaryUser list JSON")
                emptyList()
            }
        }
    }
}

data class UserRemovalTargetSnapshot(
    val userId: Int,
    val rawName: String,
    val flagsHex: String,
    val serialNo: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("userId", userId)
        put("rawName", rawName)
        put("flagsHex", flagsHex)
        if (!serialNo.isNullOrBlank()) put("serialNo", serialNo)
    }

    companion object {
        private const val TAG = "AntiPorn_BlkUserSnap"

        fun fromJson(obj: JSONObject): UserRemovalTargetSnapshot? {
            val userId = obj.optInt("userId", -1)
            if (userId <= 0) return null
            val rawName = if (obj.has("rawName") && !obj.isNull("rawName")) {
                obj.optString("rawName", "")
            } else ""
            val flagsHex = if (obj.has("flagsHex") && !obj.isNull("flagsHex")) {
                obj.optString("flagsHex", "").takeUnless { it == "null" } ?: ""
            } else ""
            val serialNo = if (obj.has("serialNo") && !obj.isNull("serialNo")) {
                obj.optString("serialNo", "").takeUnless { it.isBlank() || it == "null" }
            } else null
            return UserRemovalTargetSnapshot(userId, rawName, flagsHex, serialNo)
        }

        fun mapToJson(snapshots: Collection<UserRemovalTargetSnapshot>): String {
            val arr = JSONArray()
            snapshots.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun mapFromJson(jsonStr: String?): Map<Int, UserRemovalTargetSnapshot> {
            if (jsonStr.isNullOrBlank()) return emptyMap()
            return try {
                val arr = JSONArray(jsonStr)
                buildMap {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val snap = fromJson(obj) ?: continue
                        put(snap.userId, snap)
                    }
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed deserializing UserRemovalTargetSnapshot list JSON")
                emptyMap()
            }
        }
    }
}

enum class UserRemovalItemStatus {
    REMOVED,
    FAILED,
    INDETERMINATE,
    NOT_STARTED
}

data class ParsedAdbUser(
    val userId: Int,
    val rawName: String,
    val flagsHex: String
)

data class SecondaryUserRemovalOutcome(
    val removedIds: List<Int>,
    val failedIds: List<Int>,
    val remainingUsers: List<BlockingSecondaryUser>,
    val failureMessages: Map<Int, String>,
    val itemStatuses: Map<Int, UserRemovalItemStatus> = buildMap {
        removedIds.forEach { put(it, UserRemovalItemStatus.REMOVED) }
        failedIds.forEach { put(it, UserRemovalItemStatus.FAILED) }
    },
    val remainingInspectionFailed: Boolean = false
)
