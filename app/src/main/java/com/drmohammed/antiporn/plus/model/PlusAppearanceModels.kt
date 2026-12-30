package com.drmohammed.antiporn.plus.model

enum class PlusThemeId(val wireName: String) {
    DEFAULT_EMERALD("DEFAULT_EMERALD"),
    MIDNIGHT_AMOLED("MIDNIGHT_AMOLED"),
    DEEP_SAPPHIRE("DEEP_SAPPHIRE"),
    WARM_PARCHMENT("WARM_PARCHMENT"),
    MINIMAL_SLATE("MINIMAL_SLATE");

    companion object {
        fun fromWire(value: String?): PlusThemeId =
            entries.firstOrNull { it.wireName == value } ?: DEFAULT_EMERALD
    }
}

enum class PlusFontId(val wireName: String) {
    TAJAWAL("TAJAWAL"),
    CAIRO("CAIRO"),
    IBM_PLEX_ARABIC("IBM_PLEX_ARABIC"),
    AMIRI("AMIRI");

    companion object {
        fun fromWire(value: String?): PlusFontId =
            entries.firstOrNull { it.wireName == value } ?: TAJAWAL
    }
}

enum class PlusIconId(val wireName: String) {
    DEFAULT("DEFAULT"),
    PLUS_GOLD("PLUS_GOLD"),
    PLUS_MIDNIGHT("PLUS_MIDNIGHT"),
    PLUS_EMERALD("PLUS_EMERALD"),
    STEALTH_NOTES("STEALTH_NOTES"),
    STEALTH_CALCULATOR("STEALTH_CALCULATOR"),
    STEALTH_UTILITY("STEALTH_UTILITY"),
    STEALTH_WEATHER("STEALTH_WEATHER");

    companion object {
        fun fromWire(value: String?): PlusIconId =
            entries.firstOrNull { it.wireName == value } ?: DEFAULT
    }
}

enum class PlusHeroStyleId(val wireName: String) {
    CLASSIC("CLASSIC"),
    GEOMETRIC("GEOMETRIC"),
    MINIMAL("MINIMAL");

    companion object {
        fun fromWire(value: String?): PlusHeroStyleId =
            entries.firstOrNull { it.wireName == value } ?: CLASSIC
    }
}

enum class PlusWaqfaStyleId(val wireName: String) {
    CLASSIC("CLASSIC"),
    DAWN_CALM("DAWN_CALM"),
    NIGHT_SERENITY("NIGHT_SERENITY"),
    WARM_PAPER("WARM_PAPER"),
    PURE_MINIMAL("PURE_MINIMAL");

    companion object {
        fun fromWire(value: String?): PlusWaqfaStyleId =
            entries.firstOrNull { it.wireName == value } ?: CLASSIC
    }
}

enum class PlusBackdropStyleId(val wireName: String) {
    SOFT_BLUR("SOFT_BLUR"),
    SHARP("SHARP"),
    OFF("OFF");

    companion object {
        fun fromWire(value: String?): PlusBackdropStyleId =
            entries.firstOrNull { it.wireName == value } ?: SOFT_BLUR
    }
}

enum class PlusAppLockTimeout(val wireName: String, val timeoutMs: Long) {
    IMMEDIATE("IMMEDIATE", 0L),
    SECONDS_30("SECONDS_30", 30_000L),
    MINUTE_1("MINUTE_1", 60_000L);

    companion object {
        fun fromWire(value: String?): PlusAppLockTimeout =
            entries.firstOrNull { it.wireName == value } ?: SECONDS_30
    }
}

/**
 * User-configurable appearance preferences unlocked by Hisn Plus.
 * Both [showHomeRibbon] and [showAccountabilityStar] default to true when Plus is active.
 */
data class PlusAppearancePrefs(
    val themeId: PlusThemeId = PlusThemeId.DEFAULT_EMERALD,
    val fontId: PlusFontId = PlusFontId.TAJAWAL,
    val iconId: PlusIconId = PlusIconId.DEFAULT,
    val heroStyleId: PlusHeroStyleId = PlusHeroStyleId.CLASSIC,
    val heroCustomPledge: String? = null,
    val showHomeRibbon: Boolean = true,
    val showAccountabilityStar: Boolean = true,
    val customDoOrgName: String? = null,
    val customDoLockScreenInfo: String? = null,
    val hideDoLockScreenInfo: Boolean = false,
    val waqfaStyleId: PlusWaqfaStyleId = PlusWaqfaStyleId.CLASSIC,
    val backdropStyleId: PlusBackdropStyleId = PlusBackdropStyleId.SOFT_BLUR,
    val appBiometricLockEnabled: Boolean = false,
    val appBiometricLockTimeout: PlusAppLockTimeout = PlusAppLockTimeout.SECONDS_30
)
