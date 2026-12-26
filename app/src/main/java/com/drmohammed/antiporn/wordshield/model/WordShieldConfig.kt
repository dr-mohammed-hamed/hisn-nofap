package com.drmohammed.antiporn.wordshield.model

import com.drmohammed.antiporn.wordshield.engine.WordTextNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Available reactions when a blocked word is detected by Word Shield.
 */
enum class WordShieldReaction {
    ERASE_ONLY,
    EXIT_ONLY,
    EXIT_AND_FREEZE,
    APPLY_FORTRESS;

    companion object {
        fun fromString(name: String?): WordShieldReaction {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: EXIT_AND_FREEZE
        }
    }
}

enum class WordShieldScopeMode {
    SMART_AUTO, // جميع المتصفحات المثبتة تلقائياً + تطبيقات البحث والتواصل الافتراضية + أي تطبيقات مضافة
    ALL_APPS;   // جميع تطبيقات الهاتف (ما عدا حصن والبنوك)

    companion object {
        fun fromString(name: String?): WordShieldScopeMode {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SMART_AUTO
        }
    }
}

/**
 * Word Shield configuration embedded in [com.drmohammed.antiporn.core.model.DevicePolicyBundle].
 *
 * @param isEnabled Whether Word Shield is enabled.
 * @param blockedWords Ordered list of blocked words/phrases (unbounded count).
 * @param reaction Action taken when a blocked word is detected.
 * @param freezeDurationMinutes Temporary freeze duration in minutes for [WordShieldReaction.EXIT_AND_FREEZE].
 * @param targetFortressId Target fortress profile ID for [WordShieldReaction.APPLY_FORTRESS] (defaults to emergency when null/blank).
 */
data class WordShieldConfig(
    val isEnabled: Boolean = false,
    val blockedWords: List<String> = emptyList(),
    val reaction: WordShieldReaction = WordShieldReaction.EXIT_AND_FREEZE,
    val freezeDurationMinutes: Int = DEFAULT_FREEZE_MINUTES,
    val targetFortressId: String? = null,
    val scopeMode: WordShieldScopeMode = WordShieldScopeMode.SMART_AUTO,
    val targetPackages: List<String> = emptyList(),
    val excludedPackages: List<String> = emptyList()
) {

    /**
     * Returns true when Word Shield is enabled and has at least one valid blocked word.
     */
    fun isEffectivelyActive(): Boolean = isEnabled && blockedWords.any { isValidWord(it) }

    /**
     * Returns a sanitized copy with trimmed valid words deduplicated via [canonicalWordKey]
     * (preserving original order, with no max count limit), duration clamped to [1..1440],
     * and [targetFortressId] trimmed (or null if blank).
     */
    fun normalized(): WordShieldConfig {
        val seen = HashSet<String>(blockedWords.size)
        val cleanedWords = ArrayList<String>(blockedWords.size)
        for (raw in blockedWords) {
            val trimmed = raw.trim()
            val key = canonicalWordKey(trimmed)
            if (key.length < MIN_NORMALIZED_WORD_LENGTH) continue
            if (seen.add(key)) {
                cleanedWords.add(trimmed)
            }
        }
        val clampedMinutes = freezeDurationMinutes.coerceIn(MIN_FREEZE_MINUTES, MAX_FREEZE_MINUTES)
        val cleanFortressId = targetFortressId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTargetPackages = targetPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val targetSet = cleanTargetPackages.toSet()
        val cleanExcludedPackages = excludedPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() && (scopeMode == WordShieldScopeMode.ALL_APPS || it !in targetSet) }
            .distinct()
        return copy(
            blockedWords = cleanedWords,
            freezeDurationMinutes = clampedMinutes,
            targetFortressId = cleanFortressId,
            targetPackages = cleanTargetPackages,
            excludedPackages = cleanExcludedPackages
        )
    }

    /**
     * Parses quick-add delimiter-separated input and appends any new words before normalizing.
     */
    fun withQuickAddedWords(raw: String): WordShieldConfig {
        val parsed = parseQuickAddWords(raw)
        if (parsed.isEmpty()) return this
        return copy(blockedWords = blockedWords + parsed).normalized()
    }

    /**
     * Returns true if every valid word in [words] is already present in [blockedWords] (canonicalized).
     */
    fun containsAllWordsIgnoreCase(words: Collection<String>): Boolean {
        val validInputs = words
            .map(::canonicalWordKey)
            .filter { it.length >= MIN_NORMALIZED_WORD_LENGTH }
        if (validInputs.isEmpty()) return true
        val existingKeys = blockedWords
            .map(::canonicalWordKey)
            .filterTo(HashSet(blockedWords.size)) { it.length >= MIN_NORMALIZED_WORD_LENGTH }
        return validInputs.all { it in existingKeys }
    }

    fun toMap(): Map<String, Any?> {
        val norm = normalized()
        return mapOf(
            "isEnabled" to norm.isEnabled,
            "blockedWords" to norm.blockedWords,
            "reaction" to norm.reaction.name,
            "freezeDurationMinutes" to norm.freezeDurationMinutes,
            "targetFortressId" to norm.targetFortressId,
            "scopeMode" to norm.scopeMode.name,
            "targetPackages" to norm.targetPackages,
            "excludedPackages" to norm.excludedPackages
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        val norm = normalized()
        put("isEnabled", norm.isEnabled)
        put("blockedWords", JSONArray(norm.blockedWords))
        put("reaction", norm.reaction.name)
        put("freezeDurationMinutes", norm.freezeDurationMinutes)
        if (norm.targetFortressId != null) {
            put("targetFortressId", norm.targetFortressId)
        } else {
            put("targetFortressId", JSONObject.NULL)
        }
        put("scopeMode", norm.scopeMode.name)
        put("targetPackages", JSONArray(norm.targetPackages))
        put("excludedPackages", JSONArray(norm.excludedPackages))
    }

    companion object {
        const val DEFAULT_FREEZE_MINUTES = 5
        const val MIN_FREEZE_MINUTES = 1
        const val MAX_FREEZE_MINUTES = 1440
        const val MIN_NORMALIZED_WORD_LENGTH = 2

        /**
         * Returns the canonical normalized key for deduplication and diff comparisons.
         */
        fun canonicalWordKey(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return WordTextNormalizer.normalizePattern(trimmed).second
        }

        /**
         * Returns true when [raw] has at least [MIN_NORMALIZED_WORD_LENGTH] normalized characters.
         */
        fun isValidWord(raw: String): Boolean =
            canonicalWordKey(raw).length >= MIN_NORMALIZED_WORD_LENGTH

        /**
         * Splits quick-add input on newlines, carriage returns, English commas, and Arabic commas.
         */
        fun parseQuickAddWords(raw: String): List<String> =
            raw.split('\n', '\r', ',', '،')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        fun fromMap(map: Any?): WordShieldConfig {
            val typedMap = map as? Map<*, *> ?: return WordShieldConfig()
            val isEnabled = typedMap["isEnabled"] as? Boolean ?: false
            val words = (typedMap["blockedWords"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?: emptyList()
            val reaction = WordShieldReaction.fromString(typedMap["reaction"] as? String)
            val rawMins = (typedMap["freezeDurationMinutes"] as? Number)?.toInt() ?: DEFAULT_FREEZE_MINUTES
            val targetFortressId = typedMap["targetFortressId"] as? String
            val scopeMode = WordShieldScopeMode.fromString(typedMap["scopeMode"] as? String)
            val targetPackages = (typedMap["targetPackages"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?: emptyList()
            val excludedPackages = (typedMap["excludedPackages"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?: emptyList()
            return WordShieldConfig(
                isEnabled = isEnabled,
                blockedWords = words,
                reaction = reaction,
                freezeDurationMinutes = rawMins,
                targetFortressId = targetFortressId,
                scopeMode = scopeMode,
                targetPackages = targetPackages,
                excludedPackages = excludedPackages
            ).normalized()
        }

        fun fromJson(json: JSONObject?): WordShieldConfig {
            if (json == null) return WordShieldConfig()
            val isEnabled = json.optBoolean("isEnabled", false)
            val words = ArrayList<String>()
            json.optJSONArray("blockedWords")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val word = arr.optString(i)
                    if (!word.isNullOrBlank()) {
                        words.add(word)
                    }
                }
            }
            val reaction = WordShieldReaction.fromString(
                json.optString("reaction", WordShieldReaction.EXIT_AND_FREEZE.name)
            )
            val rawMins = json.optInt("freezeDurationMinutes", DEFAULT_FREEZE_MINUTES)
            val targetFortressId = if (json.has("targetFortressId") && !json.isNull("targetFortressId")) {
                json.optString("targetFortressId").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val scopeMode = WordShieldScopeMode.fromString(
                json.optString("scopeMode", WordShieldScopeMode.SMART_AUTO.name)
            )
            val targetPackages = ArrayList<String>()
            json.optJSONArray("targetPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (!pkg.isNullOrBlank()) {
                        targetPackages.add(pkg)
                    }
                }
            }
            val excludedPackages = ArrayList<String>()
            json.optJSONArray("excludedPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (!pkg.isNullOrBlank()) {
                        excludedPackages.add(pkg)
                    }
                }
            }
            return WordShieldConfig(
                isEnabled = isEnabled,
                blockedWords = words,
                reaction = reaction,
                freezeDurationMinutes = rawMins,
                targetFortressId = targetFortressId,
                scopeMode = scopeMode,
                targetPackages = targetPackages,
                excludedPackages = excludedPackages
            ).normalized()
        }
    }
}
