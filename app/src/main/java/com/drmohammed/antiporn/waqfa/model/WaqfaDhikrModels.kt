package com.drmohammed.antiporn.waqfa.model

import java.util.Locale
import timber.log.Timber
import kotlin.random.Random

/**
 * Pause interaction mode presented on the Waqfa gate before opening a target app.
 */
enum class WaqfaPauseMode {
    TIMED_BREATHING,
    DHIKR_COUNTER
}

/**
 * Reaction executed when the user taps unrealistically fast during [WaqfaPauseMode.DHIKR_COUNTER].
 * [strictnessRank] orders actions from least strict (0) to strictest (3) for Self-Control weakening checks.
 */
enum class WaqfaRapidTapAction(val strictnessRank: Int) {
    WARN_ONLY(0),
    IGNORE_RAPID_TAP(1),
    RESET_COUNT(2),
    RETREAT_HOME(3);

    companion object {
        fun fromNameOrDefault(
            raw: String?,
            default: WaqfaRapidTapAction = IGNORE_RAPID_TAP
        ): WaqfaRapidTapAction {
            if (raw.isNullOrBlank()) return default
            val normalized = raw.trim().uppercase(Locale.ROOT)
            return entries.firstOrNull { it.name == normalized } ?: default.also {
                Timber.tag("WaqfaRapidTapAction")
                    .w("Unknown rapid tap action '%s', defaulting to %s", raw, default.name)
            }
        }
    }
}

/**
 * Available dhikr phrase presets and dynamic selection modes for [WaqfaPauseMode.DHIKR_COUNTER].
 */
enum class WaqfaDhikrOption(
    val id: String,
    val defaultPhrase: String
) {
    SUBHANALLAH("subhanallah", "سبحان الله"),
    ALHAMDULILLAH("alhamdulillah", "الحمد لله"),
    LA_ILAHA_ILLALLAH("la_ilaha_illallah", "لا إله إلا الله"),
    ALLAHU_AKBAR("allahu_akbar", "الله أكبر"),
    SALAWAT("salawat", "اللهم صل على النبي"),
    RANDOM("random", ""),
    CUSTOM("custom", "");

    companion object {
        /** The 5 concrete built-in dhikr phrases available for direct or random selection. */
        val builtInPresets: List<WaqfaDhikrOption> = listOf(
            SUBHANALLAH,
            ALHAMDULILLAH,
            LA_ILAHA_ILLALLAH,
            ALLAHU_AKBAR,
            SALAWAT
        )

        /** Maps a persisted option identifier to [WaqfaDhikrOption], defaulting to [SUBHANALLAH]. */
        fun fromId(id: String?): WaqfaDhikrOption {
            val normalized = id?.trim()?.lowercase()
            if (normalized.isNullOrEmpty()) return SUBHANALLAH
            return entries.firstOrNull { it.id == normalized } ?: SUBHANALLAH
        }

        /**
         * Resolves the concrete dhikr phrase to display on the Waqfa gate.
         *
         * - [CUSTOM] returns the trimmed custom phrase, falling back to [SUBHANALLAH] when blank.
         * - [RANDOM] picks deterministically via [randomIndex] when supplied, or randomly otherwise.
         * - Concrete presets delegate to [resolver] so UI callers can supply localized resources.
         */
        fun resolvePhrase(
            optionId: String?,
            customPhrase: String?,
            randomIndex: Int? = null,
            resolver: (WaqfaDhikrOption) -> String = { it.defaultPhrase }
        ): String {
            return when (val option = fromId(optionId)) {
                CUSTOM -> {
                    val trimmed = WaqfaConfig.sanitizeCustomPhrase(customPhrase)
                    trimmed.ifEmpty { resolver(SUBHANALLAH) }
                }

                RANDOM -> {
                    val presets = builtInPresets
                    val index = if (randomIndex != null) {
                        ((randomIndex % presets.size) + presets.size) % presets.size
                    } else {
                        Random.nextInt(presets.size)
                    }
                    resolver(presets[index])
                }

                else -> resolver(option)
            }
        }
    }
}
