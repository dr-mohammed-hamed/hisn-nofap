package com.drmohammed.antiporn.core.policy

import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale

enum class FreezeCatalogSourceTier {
    REMOTE_CACHED,
    BUNDLED_ASSET,
    KOTLIN_FALLBACK
}

data class FreezeCatalogEnvelope(
    val schemaVersion: Int,
    val catalogVersion: Int,
    val payloadB64: String,
    val signatureB64: String
)

data class CompiledFreezeCatalog(
    val catalogVersion: Int,
    val minAppVersionCode: Int,
    val sourceTier: FreezeCatalogSourceTier,
    val entries: List<CatalogAppEntry>,
    val packagesByCategory: Map<String, Set<String>>
)

object FreezeCatalogParser {

    private const val TAG = "FreezeCatalogParser"
    const val SUPPORTED_SCHEMA_VERSION = 1
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    fun parseEnvelope(rawJson: String): FreezeCatalogEnvelope? {
        return try {
            val obj = JSONObject(rawJson)
            val schemaVersion = readPositiveInt(obj, "schemaVersion") ?: return null
            val catalogVersion = readPositiveInt(obj, "catalogVersion") ?: return null
            val payloadB64 = readNonEmptyString(obj, "payloadB64") ?: return null
            val signatureB64 = readNonEmptyString(obj, "signatureB64") ?: return null
            if (schemaVersion != SUPPORTED_SCHEMA_VERSION) return null
            FreezeCatalogEnvelope(
                schemaVersion = schemaVersion,
                catalogVersion = catalogVersion,
                payloadB64 = payloadB64,
                signatureB64 = signatureB64
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed parsing Freeze Catalog envelope JSON")
            null
        }
    }

    fun parsePayload(rawJson: String, sourceTier: FreezeCatalogSourceTier): CompiledFreezeCatalog? {
        return try {
            val obj = JSONObject(rawJson)
            val schemaVersion = readPositiveInt(obj, "schemaVersion") ?: return null
            val catalogVersion = readPositiveInt(obj, "catalogVersion") ?: return null
            val minAppVersionCode = if (!obj.has("minAppVersionCode") || obj.isNull("minAppVersionCode")) {
                1
            } else {
                readPositiveInt(obj, "minAppVersionCode") ?: return null
            }
            if (schemaVersion != SUPPORTED_SCHEMA_VERSION) return null
            val appsArray = obj.optJSONArray("apps") ?: return null
            val entries = mutableListOf<CatalogAppEntry>()
            val byCategory = LinkedHashMap<String, LinkedHashSet<String>>()
            val seenPackages = HashSet<String>()

            for (i in 0 until appsArray.length()) {
                val item = appsArray.optJSONObject(i) ?: continue
                val pkg = readNonEmptyString(item, "packageName")?.lowercase(Locale.ROOT) ?: continue
                if (!PACKAGE_NAME_REGEX.matches(pkg)) continue
                val displayName = readNonEmptyString(item, "displayName") ?: continue
                val categoryId = readNonEmptyString(item, "categoryId")?.lowercase(Locale.ROOT)
                val nameAr = readNonEmptyString(item, "nameAr")
                val reasonShort = readNonEmptyString(item, "reasonShort")
                val reasonShortEn = readNonEmptyString(item, "reasonShortEn")
                val aliases = readStringList(item.optJSONArray("aliases"))

                if (seenPackages.add(pkg)) {
                    entries += CatalogAppEntry(
                        packageName = pkg,
                        displayName = displayName,
                        categoryId = categoryId,
                        nameAr = nameAr,
                        aliases = aliases,
                        reasonShort = reasonShort,
                        reasonShortEn = reasonShortEn
                    )
                }
                if (categoryId != null) {
                    byCategory.getOrPut(categoryId) { LinkedHashSet() }.add(pkg)
                }
            }

            if (entries.isEmpty()) return null
            CompiledFreezeCatalog(
                catalogVersion = catalogVersion,
                minAppVersionCode = minAppVersionCode,
                sourceTier = sourceTier,
                entries = entries,
                packagesByCategory = byCategory.mapValues { it.value.toSet() }
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed parsing Freeze Catalog payload JSON")
            null
        }
    }

    private fun readPositiveInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key) ?: return null
        val value = when (raw) {
            is Int -> raw
            is Long -> if (raw in 1L..Int.MAX_VALUE.toLong()) raw.toInt() else return null
            is Short -> raw.toInt()
            is Byte -> raw.toInt()
            else -> return null
        }
        return if (value >= 1) value else null
    }

    private fun readNonEmptyString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return (obj.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun readStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = (array.opt(i) as? String)?.trim() ?: continue
            if (value.isNotEmpty()) out += value
        }
        return out
    }
}
