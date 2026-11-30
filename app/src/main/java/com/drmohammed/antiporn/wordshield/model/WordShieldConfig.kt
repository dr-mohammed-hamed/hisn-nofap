package com.drmohammed.antiporn.wordshield.model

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
    val targetFortressId: String? = null
) {

    /**
     * Returns true when Word Shield is enabled and has at least one non-blank blocked word.
     */
    fun isEffectivelyActive(): Boolean = isEnabled && blockedWords.any { it.isNotBlank() }

    /**
     * Returns a sanitized copy with trimmed non-blank words deduplicated case-insensitively
     * (preserving original order, with no max count limit), duration clamped to [1..1440],
     * and [targetFortressId] trimmed (or null if blank).
     */
    fun normalized(): WordShieldConfig {
        val seen = HashSet<String>(blockedWords.size)
        val cleanedWords = ArrayList<String>(blockedWords.size)
        for (raw in blockedWords) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val key = trimmed.lowercase(Locale.ROOT)
            if (seen.add(key)) {
                cleanedWords.add(trimmed)
            }
        }
        val clampedMinutes = freezeDurationMinutes.coerceIn(MIN_FREEZE_MINUTES, MAX_FREEZE_MINUTES)
        val cleanFortressId = targetFortressId?.trim()?.takeIf { it.isNotEmpty() }
        return copy(
            blockedWords = cleanedWords,
            freezeDurationMinutes = clampedMinutes,
            targetFortressId = cleanFortressId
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
     * Returns true if every word in [words] is already present in [blockedWords] (case-insensitive).
     */
    fun containsAllWordsIgnoreCase(words: Collection<String>): Boolean {
        if (words.isEmpty()) return true
        val existingKeys = blockedWords.mapTo(HashSet(blockedWords.size)) { it.lowercase(Locale.ROOT) }
        return words.all { it.trim().lowercase(Locale.ROOT) in existingKeys }
    }

    fun toMap(): Map<String, Any?> {
        val norm = normalized()
        return mapOf(
            "isEnabled" to norm.isEnabled,
            "blockedWords" to norm.blockedWords,
            "reaction" to norm.reaction.name,
            "freezeDurationMinutes" to norm.freezeDurationMinutes,
            "targetFortressId" to norm.targetFortressId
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
    }

    companion object {
        const val DEFAULT_FREEZE_MINUTES = 5
        const val MIN_FREEZE_MINUTES = 1
        const val MAX_FREEZE_MINUTES = 1440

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
            return WordShieldConfig(
                isEnabled = isEnabled,
                blockedWords = words,
                reaction = reaction,
                freezeDurationMinutes = rawMins,
                targetFortressId = targetFortressId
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
            return WordShieldConfig(
                isEnabled = isEnabled,
                blockedWords = words,
                reaction = reaction,
                freezeDurationMinutes = rawMins,
                targetFortressId = targetFortressId
            ).normalized()
        }
    }
}
