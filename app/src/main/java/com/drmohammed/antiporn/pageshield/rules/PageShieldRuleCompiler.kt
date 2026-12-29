package com.drmohammed.antiporn.pageshield.rules

import com.drmohammed.antiporn.pageshield.registry.ActivityClassStrategy
import com.drmohammed.antiporn.pageshield.registry.CompositePageStrategy
import com.drmohammed.antiporn.pageshield.registry.PageDetectorStrategy
import com.drmohammed.antiporn.pageshield.registry.SemanticsAndTreeStrategy
import com.drmohammed.antiporn.pageshield.registry.StrategyOperator
import com.drmohammed.antiporn.pageshield.registry.ViewIdResourceStrategy
import com.drmohammed.antiporn.pageshield.registry.ViewIdSuffixStrategy
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Parses signed remote JSON envelopes and compiles declarative Page Shield rule trees
 * into runtime [PageDetectorStrategy] instances using Android's built-in `org.json`.
 */
object PageShieldRuleCompiler {

    private const val TAG = "PageShieldRuleCompiler"
    private const val MAX_TREE_DEPTH = 6

    fun parseEnvelope(rawJson: String): SignedRulesEnvelope? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val schemaVersion = obj.optInt("schemaVersion", -1)
            val rulesVersion = obj.optInt("rulesVersion", -1)
            val generatedAtUtc = obj.optString("generatedAtUtc", "").trim()
            val payloadB64 = obj.optString("payloadB64", "").trim()
            val signatureB64 = obj.optString("signatureB64", "").trim()
            if (schemaVersion != SUPPORTED_SCHEMA_VERSION ||
                rulesVersion <= 0 ||
                payloadB64.isEmpty() ||
                signatureB64.isEmpty()
            ) {
                return null
            }
            SignedRulesEnvelope(
                schemaVersion = schemaVersion,
                rulesVersion = rulesVersion,
                generatedAtUtc = generatedAtUtc,
                payloadB64 = payloadB64,
                signatureB64 = signatureB64
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed parsing signed Page Shield rules envelope")
            null
        }
    }

    fun compilePayload(payloadJson: String, sourceTier: RuleSourceTier): CompiledRuleSet? {
        if (payloadJson.isBlank()) return null
        return try {
            val root = JSONObject(payloadJson)
            val schemaVersion = root.optInt("schemaVersion", -1)
            val rulesVersion = root.optInt("rulesVersion", -1)
            val minAppVersionCode = root.optInt("minAppVersionCode", 0)
            if (schemaVersion != SUPPORTED_SCHEMA_VERSION || rulesVersion <= 0 || minAppVersionCode < 0) {
                return null
            }
            val pagesObj = root.optJSONObject("pages") ?: return null
            val strategies = LinkedHashMap<String, PageDetectorStrategy>()
            val keys = pagesObj.keys()
            while (keys.hasNext()) {
                val pageId = keys.next()
                val nodeObj = pagesObj.optJSONObject(pageId) ?: continue
                val compiled = compileNode(nodeObj, depth = 0)
                if (compiled != null) {
                    strategies[pageId] = compiled
                } else {
                    Timber.tag(TAG).w("Skipped invalid rule node for pageId=%s", pageId)
                }
            }
            if (strategies.isEmpty()) return null
            CompiledRuleSet(
                schemaVersion = schemaVersion,
                rulesVersion = rulesVersion,
                minAppVersionCode = minAppVersionCode,
                strategiesByPageId = strategies,
                sourceTier = sourceTier
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed compiling Page Shield rules payload")
            null
        }
    }

    private fun compileNode(obj: JSONObject, depth: Int): PageDetectorStrategy? {
        if (depth > MAX_TREE_DEPTH) {
            Timber.tag(TAG).w("Rule node exceeded max tree depth (%d)", MAX_TREE_DEPTH)
            return null
        }
        return when (obj.optString("type", "").trim().lowercase()) {
            "activity" -> {
                val names = obj.optJSONArray("targetClassNames").toStringSet()
                if (names.isEmpty()) null else ActivityClassStrategy(names)
            }
            "view_id" -> {
                val ids = obj.optJSONArray("ids").toStringList()
                if (ids.isEmpty()) null else ViewIdResourceStrategy(
                    viewIdResourceNames = ids,
                    minHeightRatio = obj.optDouble("minHeightRatio", 0.60).toFloat(),
                    minWidthRatio = obj.optDouble("minWidthRatio", 0.80).toFloat(),
                    requireVisibleToUser = obj.optBoolean("requireVisibleToUser", true)
                )
            }
            "view_id_suffix" -> {
                val suffixes = obj.optJSONArray("suffixes").toStringSet()
                if (suffixes.isEmpty()) null else ViewIdSuffixStrategy(
                    viewIdSuffixes = suffixes,
                    minHeightRatio = obj.optDouble("minHeightRatio", 0.0).toFloat(),
                    minWidthRatio = obj.optDouble("minWidthRatio", 0.0).toFloat(),
                    requireVisibleToUser = obj.optBoolean("requireVisibleToUser", true),
                    maxDepth = obj.optInt("maxDepth", 10).coerceIn(1, 20),
                    maxNodes = obj.optInt("maxNodes", 160).coerceIn(1, 300)
                )
            }
            "semantics" -> {
                val keywords = obj.optJSONArray("keywords").toStringSet()
                val descs = obj.optJSONArray("contentDescriptions").toStringSet()
                val exact = obj.optJSONArray("exactMatchKeywords").toStringSet()
                if (keywords.isEmpty() && descs.isEmpty() && exact.isEmpty()) null
                else SemanticsAndTreeStrategy(
                    targetKeywords = keywords,
                    targetContentDescriptions = descs,
                    excludedKeywords = obj.optJSONArray("excludedKeywords").toStringSet(),
                    requireSelected = obj.optBoolean("requireSelected", false),
                    maxDepth = obj.optInt("maxDepth", 8).coerceIn(1, 20),
                    maxNodes = obj.optInt("maxNodes", 150).coerceIn(1, 300),
                    exactMatchKeywords = exact
                )
            }
            "composite" -> compileComposite(obj, depth)
            else -> null
        }
    }

    private fun compileComposite(obj: JSONObject, depth: Int): PageDetectorStrategy? {
        val opName = obj.optString("operator", "ANY").trim().uppercase()
        val operator = try {
            StrategyOperator.valueOf(opName)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val childrenArr = obj.optJSONArray("children") ?: return null
        val compiledChildren = mutableListOf<PageDetectorStrategy>()
        for (i in 0 until childrenArr.length()) {
            val childObj = childrenArr.optJSONObject(i) ?: return null
            val childStrategy = compileNode(childObj, depth + 1) ?: return null
            compiledChildren.add(childStrategy)
        }
        if (compiledChildren.isEmpty()) return null
        if (compiledChildren.size == 1) return compiledChildren[0]
        var acc = compiledChildren[0]
        for (i in 1 until compiledChildren.size) {
            acc = CompositePageStrategy(acc, compiledChildren[i], operator)
        }
        return acc
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val item = optString(i, "").trim()
            if (item.isNotEmpty()) out.add(item)
        }
        return out
    }

    private fun JSONArray?.toStringSet(): Set<String> = toStringList().toSet()
}
