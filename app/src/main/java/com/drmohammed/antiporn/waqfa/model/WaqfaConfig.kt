package com.drmohammed.antiporn.waqfa.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * كائن إعدادات سياسة نظام «وَقْفَة» المدمج ضمن [com.drmohammed.antiporn.core.model.DevicePolicyBundle].
 * يدعم المزامنة السلسة أوفلاين وسحابياً عبر Firestore دون كسر التوافق العكسي.
 */
data class WaqfaConfig(
    val isEnabled: Boolean = false,
    val targetPackages: Set<String> = emptySet(),
    val quickDurationsMinutes: List<Int> = DEFAULT_DURATIONS,
    val isReasonRequired: Boolean = false,
    val timeoutReactionType: WaqfaTimeoutReactionType = WaqfaTimeoutReactionType.EXIT_AND_FREEZE,
    val cooldownMinutes: Int = DEFAULT_COOLDOWN_MINUTES,
    val allowOpenSession: Boolean = false,
    val allowCustomDuration: Boolean = true,
    val useInstantAccessibilityMode: Boolean = false,
    val isProgressiveDelayEnabled: Boolean = true,
    val pauseMode: WaqfaPauseMode = WaqfaPauseMode.DHIKR_COUNTER,
    val dhikrTargetCount: Int = DEFAULT_DHIKR_TARGET_COUNT,
    val dhikrOptionId: String = WaqfaDhikrOption.RANDOM.id,
    val dhikrCustomPhrase: String = "",
    val dhikrHapticEnabled: Boolean = true,
    val dhikrRapidTapAction: WaqfaRapidTapAction = WaqfaRapidTapAction.IGNORE_RAPID_TAP,
    val dhikrRapidTapMessage: String = "",
    val showGateStatsDuringPause: Boolean = false
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "isEnabled" to isEnabled,
        "targetPackages" to targetPackages.toList(),
        "quickDurationsMinutes" to quickDurationsMinutes,
        "isReasonRequired" to isReasonRequired,
        "timeoutReactionType" to timeoutReactionType.name,
        "cooldownMinutes" to cooldownMinutes,
        "allowOpenSession" to allowOpenSession,
        "allowCustomDuration" to allowCustomDuration,
        "useInstantAccessibilityMode" to useInstantAccessibilityMode,
        "isProgressiveDelayEnabled" to isProgressiveDelayEnabled,
        "pauseMode" to pauseMode.name,
        "dhikrTargetCount" to dhikrTargetCount,
        "dhikrOptionId" to dhikrOptionId,
        "dhikrCustomPhrase" to dhikrCustomPhrase,
        "dhikrHapticEnabled" to dhikrHapticEnabled,
        "dhikrRapidTapAction" to dhikrRapidTapAction.name,
        "dhikrRapidTapMessage" to dhikrRapidTapMessage,
        "showGateStatsDuringPause" to showGateStatsDuringPause
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("isEnabled", isEnabled)
        put("targetPackages", JSONArray(targetPackages))
        put("quickDurationsMinutes", JSONArray(quickDurationsMinutes))
        put("isReasonRequired", isReasonRequired)
        put("timeoutReactionType", timeoutReactionType.name)
        put("cooldownMinutes", cooldownMinutes)
        put("allowOpenSession", allowOpenSession)
        put("allowCustomDuration", allowCustomDuration)
        put("useInstantAccessibilityMode", useInstantAccessibilityMode)
        put("isProgressiveDelayEnabled", isProgressiveDelayEnabled)
        put("pauseMode", pauseMode.name)
        put("dhikrTargetCount", dhikrTargetCount)
        put("dhikrOptionId", dhikrOptionId)
        put("dhikrCustomPhrase", dhikrCustomPhrase)
        put("dhikrHapticEnabled", dhikrHapticEnabled)
        put("dhikrRapidTapAction", dhikrRapidTapAction.name)
        put("dhikrRapidTapMessage", dhikrRapidTapMessage)
        put("showGateStatsDuringPause", showGateStatsDuringPause)
    }

    companion object {
        val DEFAULT_DURATIONS: List<Int> = listOf(5, 10, 15)
        const val DEFAULT_COOLDOWN_MINUTES: Int = 3
        const val MAX_DURATION_MINUTES: Int = 180
        const val MIN_DHIKR_TARGET_COUNT: Int = 10
        const val MAX_DHIKR_TARGET_COUNT: Int = 100
        const val DEFAULT_DHIKR_TARGET_COUNT: Int = 10
        const val MAX_DHIKR_CUSTOM_LENGTH: Int = 60
        const val MAX_DHIKR_WARNING_LENGTH: Int = 80
        val DHIKR_PRESET_COUNTS: List<Int> = listOf(10, 20, 33, 50, 100)
        private val UNSAFE_PHRASE_CHARS_REGEX = Regex("[\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]")
        private val MULTI_WHITESPACE_REGEX = Regex("\\s+")

        /**
         * Strips control/newline/bidi-override characters, collapses whitespace, and trims
         * to [MAX_DHIKR_CUSTOM_LENGTH] without bisecting a UTF-16 surrogate pair.
         */
        fun sanitizeCustomPhrase(raw: String?): String = sanitizeText(raw, MAX_DHIKR_CUSTOM_LENGTH)

        /**
         * Strips control/newline/bidi-override characters, collapses whitespace, and trims
         * to [MAX_DHIKR_WARNING_LENGTH] without bisecting a UTF-16 surrogate pair.
         */
        fun sanitizeWarningMessage(raw: String?): String = sanitizeText(raw, MAX_DHIKR_WARNING_LENGTH)

        /**
         * Truncates [raw] to [maxLength] UTF-16 code units without bisecting a surrogate pair.
         */
        fun truncatePreservingSurrogatePairs(raw: String, maxLength: Int): String {
            if (raw.length <= maxLength) return raw
            if (maxLength <= 0) return ""
            val end = if (Character.isHighSurrogate(raw[maxLength - 1])) {
                maxLength - 1
            } else {
                maxLength
            }
            return raw.substring(0, end)
        }

        private fun sanitizeText(raw: String?, maxLength: Int): String {
            if (raw.isNullOrEmpty()) return ""
            val cleaned = raw
                .replace(UNSAFE_PHRASE_CHARS_REGEX, " ")
                .replace(MULTI_WHITESPACE_REGEX, " ")
                .trim()
            return truncatePreservingSurrogatePairs(cleaned, maxLength).trimEnd()
        }

        private fun parseDhikrOptionId(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return WaqfaDhikrOption.RANDOM.id
            return WaqfaDhikrOption.fromId(trimmed).id
        }

        fun fromMap(map: Any?): WaqfaConfig {
            val typedMap = map as? Map<*, *> ?: return WaqfaConfig()
            val pkgs = (typedMap["targetPackages"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?.filter { it.isNotBlank() }
                ?.toSet() ?: emptySet()

            val durations = (typedMap["quickDurationsMinutes"] as? List<*>)
                ?.mapNotNull { (it as? Number)?.toInt() }
                ?.filter { it in 1..MAX_DURATION_MINUTES }
                ?.distinct()
                ?.sorted()
                ?: DEFAULT_DURATIONS

            val reactionStr = (typedMap["timeoutReactionType"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: WaqfaTimeoutReactionType.EXIT_AND_FREEZE.name
            val reaction = runCatching { WaqfaTimeoutReactionType.valueOf(reactionStr) }
                .getOrDefault(WaqfaTimeoutReactionType.EXIT_AND_FREEZE)

            val cooldown = ((typedMap["cooldownMinutes"] as? Number)?.toInt() ?: DEFAULT_COOLDOWN_MINUTES)
                .coerceIn(1, MAX_DURATION_MINUTES)

            val pauseModeStr = (typedMap["pauseMode"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: WaqfaPauseMode.DHIKR_COUNTER.name
            val pauseMode = runCatching { WaqfaPauseMode.valueOf(pauseModeStr) }
                .getOrDefault(WaqfaPauseMode.DHIKR_COUNTER)

            val dhikrTargetCount = ((typedMap["dhikrTargetCount"] as? Number)?.toInt() ?: DEFAULT_DHIKR_TARGET_COUNT)
                .coerceIn(MIN_DHIKR_TARGET_COUNT, MAX_DHIKR_TARGET_COUNT)

            val dhikrOptionId = parseDhikrOptionId(typedMap["dhikrOptionId"] as? String)
            val dhikrCustomPhrase = sanitizeCustomPhrase(typedMap["dhikrCustomPhrase"] as? String)
            val dhikrHapticEnabled = typedMap["dhikrHapticEnabled"] as? Boolean ?: true
            val dhikrRapidTapAction = WaqfaRapidTapAction.fromNameOrDefault(typedMap["dhikrRapidTapAction"] as? String)
            val dhikrRapidTapMessage = sanitizeWarningMessage(typedMap["dhikrRapidTapMessage"] as? String)
            val showGateStatsDuringPause = typedMap["showGateStatsDuringPause"] as? Boolean ?: false

            return WaqfaConfig(
                isEnabled = typedMap["isEnabled"] as? Boolean ?: false,
                targetPackages = pkgs,
                quickDurationsMinutes = if (durations.isEmpty()) DEFAULT_DURATIONS else durations,
                isReasonRequired = typedMap["isReasonRequired"] as? Boolean ?: false,
                timeoutReactionType = reaction,
                cooldownMinutes = cooldown,
                allowOpenSession = typedMap["allowOpenSession"] as? Boolean ?: false,
                allowCustomDuration = typedMap["allowCustomDuration"] as? Boolean ?: true,
                useInstantAccessibilityMode = typedMap["useInstantAccessibilityMode"] as? Boolean ?: false,
                isProgressiveDelayEnabled = typedMap["isProgressiveDelayEnabled"] as? Boolean ?: true,
                pauseMode = pauseMode,
                dhikrTargetCount = dhikrTargetCount,
                dhikrOptionId = dhikrOptionId,
                dhikrCustomPhrase = dhikrCustomPhrase,
                dhikrHapticEnabled = dhikrHapticEnabled,
                dhikrRapidTapAction = dhikrRapidTapAction,
                dhikrRapidTapMessage = dhikrRapidTapMessage,
                showGateStatsDuringPause = showGateStatsDuringPause
            )
        }

        fun fromJson(json: JSONObject?): WaqfaConfig {
            if (json == null) return WaqfaConfig()
            val pkgs = mutableSetOf<String>()
            json.optJSONArray("targetPackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i)
                    if (!pkg.isNullOrBlank()) pkgs.add(pkg)
                }
            }

            val durations = mutableListOf<Int>()
            json.optJSONArray("quickDurationsMinutes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val d = arr.optInt(i)
                    if (d in 1..MAX_DURATION_MINUTES) durations.add(d)
                }
            }
            val normalizedDurations = durations.distinct().sorted()

            val reactionStr = if (json.isNull("timeoutReactionType")) {
                WaqfaTimeoutReactionType.EXIT_AND_FREEZE.name
            } else {
                json.optString("timeoutReactionType", WaqfaTimeoutReactionType.EXIT_AND_FREEZE.name)
                    .takeIf { it.isNotBlank() }
                    ?: WaqfaTimeoutReactionType.EXIT_AND_FREEZE.name
            }
            val reaction = runCatching { WaqfaTimeoutReactionType.valueOf(reactionStr) }
                .getOrDefault(WaqfaTimeoutReactionType.EXIT_AND_FREEZE)

            val cooldown = json.optInt("cooldownMinutes", DEFAULT_COOLDOWN_MINUTES).coerceIn(1, MAX_DURATION_MINUTES)

            val pauseModeStr = if (json.isNull("pauseMode")) {
                WaqfaPauseMode.DHIKR_COUNTER.name
            } else {
                json.optString("pauseMode", WaqfaPauseMode.DHIKR_COUNTER.name)
                    .takeIf { it.isNotBlank() }
                    ?: WaqfaPauseMode.DHIKR_COUNTER.name
            }
            val pauseMode = runCatching { WaqfaPauseMode.valueOf(pauseModeStr) }
                .getOrDefault(WaqfaPauseMode.DHIKR_COUNTER)

            val dhikrTargetCount = json.optInt("dhikrTargetCount", DEFAULT_DHIKR_TARGET_COUNT)
                .coerceIn(MIN_DHIKR_TARGET_COUNT, MAX_DHIKR_TARGET_COUNT)

            val rawOptionId = if (json.isNull("dhikrOptionId")) null else json.optString("dhikrOptionId", "")
            val dhikrOptionId = parseDhikrOptionId(rawOptionId)

            val rawCustom = if (json.isNull("dhikrCustomPhrase")) "" else json.optString("dhikrCustomPhrase", "")
            val dhikrCustomPhrase = sanitizeCustomPhrase(rawCustom)

            val dhikrHapticEnabled = if (json.isNull("dhikrHapticEnabled")) true else json.optBoolean("dhikrHapticEnabled", true)
            val rawRapidAction = if (json.isNull("dhikrRapidTapAction")) null else json.optString("dhikrRapidTapAction", "")
            val dhikrRapidTapAction = WaqfaRapidTapAction.fromNameOrDefault(rawRapidAction)
            val rawWarningMsg = if (json.isNull("dhikrRapidTapMessage")) "" else json.optString("dhikrRapidTapMessage", "")
            val dhikrRapidTapMessage = sanitizeWarningMessage(rawWarningMsg)
            val showGateStatsDuringPause = if (json.isNull("showGateStatsDuringPause")) false else json.optBoolean("showGateStatsDuringPause", false)

            return WaqfaConfig(
                isEnabled = json.optBoolean("isEnabled", false),
                targetPackages = pkgs,
                quickDurationsMinutes = if (normalizedDurations.isEmpty()) DEFAULT_DURATIONS else normalizedDurations,
                isReasonRequired = json.optBoolean("isReasonRequired", false),
                timeoutReactionType = reaction,
                cooldownMinutes = cooldown,
                allowOpenSession = json.optBoolean("allowOpenSession", false),
                allowCustomDuration = json.optBoolean("allowCustomDuration", true),
                useInstantAccessibilityMode = json.optBoolean("useInstantAccessibilityMode", false),
                isProgressiveDelayEnabled = json.optBoolean("isProgressiveDelayEnabled", true),
                pauseMode = pauseMode,
                dhikrTargetCount = dhikrTargetCount,
                dhikrOptionId = dhikrOptionId,
                dhikrCustomPhrase = dhikrCustomPhrase,
                dhikrHapticEnabled = dhikrHapticEnabled,
                dhikrRapidTapAction = dhikrRapidTapAction,
                dhikrRapidTapMessage = dhikrRapidTapMessage,
                showGateStatsDuringPause = showGateStatsDuringPause
            )
        }
    }
}
