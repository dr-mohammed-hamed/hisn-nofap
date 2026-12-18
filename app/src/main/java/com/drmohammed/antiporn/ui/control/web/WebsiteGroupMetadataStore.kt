package com.drmohammed.antiporn.ui.control.web

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Lightweight local metadata store mapping user-defined website group names to their member domains.
 * Enforcement remains strictly on [com.drmohammed.antiporn.core.model.DevicePolicyBundle.customBlockedUrls]
 * and [com.drmohammed.antiporn.core.model.DevicePolicyBundle.customAllowedUrls].
 */
data class CustomWebsiteGroup(
    val id: String,
    val name: String,
    val domains: Set<String>,
    val isAllowed: Boolean
)

class WebsiteGroupMetadataStore(
    context: Context
) {
    private val mutex = Mutex()
    private val appContext = context.applicationContext
    private val prefsProvider: () -> SharedPreferences = {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    suspend fun loadGroups(): List<CustomWebsiteGroup> = mutex.withLock {
        withContext(Dispatchers.IO) { loadGroupsSync() }
    }

    suspend fun saveGroups(groups: List<CustomWebsiteGroup>) = mutex.withLock {
        withContext(Dispatchers.IO) { saveGroupsSync(groups) }
    }

    internal fun loadGroupsSync(): List<CustomWebsiteGroup> {
        val raw = prefsProvider().getString(KEY_GROUPS_JSON, null) ?: return emptyList()
        return parseGroupsJson(raw)
    }

    internal fun saveGroupsSync(groups: List<CustomWebsiteGroup>) {
        val sanitized = groups.filter { it.name.isNotBlank() && it.domains.isNotEmpty() }
        val json = serializeGroupsJson(sanitized)
        if (!prefsProvider().edit().putString(KEY_GROUPS_JSON, json).commit()) {
            Timber.e("Failed to commit custom website groups to SharedPreferences")
        }
    }

    companion object {
        private const val PREFS_NAME = "hisn_website_group_metadata"
        private const val KEY_GROUPS_JSON = "custom_website_groups_v1"

        internal fun serializeGroupsJson(groups: List<CustomWebsiteGroup>): String {
            val arr = JSONArray()
            for (group in groups) {
                val obj = JSONObject()
                obj.put("id", group.id)
                obj.put("name", group.name.trim())
                obj.put("isAllowed", group.isAllowed)
                val domArr = JSONArray()
                group.domains.sorted().forEach { domArr.put(it) }
                obj.put("domains", domArr)
                arr.put(obj)
            }
            return arr.toString()
        }

        internal fun parseGroupsJson(raw: String): List<CustomWebsiteGroup> {
            return try {
                val arr = JSONArray(raw)
                val seenIds = hashSetOf<String>()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = if (obj.isNull("id")) "" else obj.optString("id").trim()
                        val name = if (obj.isNull("name")) "" else obj.optString("name").trim()
                        val isAllowed = obj.optBoolean("isAllowed", false)
                        val domArr = obj.optJSONArray("domains") ?: continue
                        val domains = linkedSetOf<String>()
                        for (j in 0 until domArr.length()) {
                            if (domArr.isNull(j)) continue
                            val d = domArr.optString(j).trim()
                            if (d.isNotBlank()) domains.add(d)
                        }
                        if (id.isNotBlank() && name.isNotBlank() && domains.isNotEmpty() && seenIds.add(id)) {
                            add(CustomWebsiteGroup(id = id, name = name, domains = domains, isAllowed = isAllowed))
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed parsing custom website groups JSON")
                emptyList()
            }
        }

        /**
         * Prunes domains no longer present in [blockedUrls]/[allowedUrls] and drops empty groups.
         */
        fun pruneAgainstActiveDomains(
            groups: List<CustomWebsiteGroup>,
            blockedUrls: Set<String>,
            allowedUrls: Set<String>
        ): List<CustomWebsiteGroup> {
            return groups.mapNotNull { group ->
                val targetSet = if (group.isAllowed) allowedUrls else blockedUrls
                val remaining = group.domains.filter { targetSet.contains(it) }.toSet()
                if (remaining.isEmpty()) null else group.copy(domains = remaining)
            }
        }
    }
}
