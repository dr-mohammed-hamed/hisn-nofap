package com.drmohammed.antiporn.assistant.domain

enum class AssistantMode(val wireName: String) {
    CHAT("chat"),
    URGE("urge"),
    LOOPHOLE_AUDIT("loophole_audit"),
    DO_SETUP("do_setup"),
    RECOVERY_COACH("recovery_coach");

    companion object {
        fun fromWireName(raw: String?): AssistantMode =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: CHAT
    }
}

enum class AssistantVerbosity(val wireName: String) {
    CONCISE("concise"),
    BALANCED("balanced"),
    DETAILED("detailed");

    companion object {
        fun fromWireName(raw: String?): AssistantVerbosity =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: BALANCED
    }
}

enum class AssistantTone(val wireName: String) {
    SUPPORTIVE("supportive"),
    DIRECT("direct"),
    STRUCTURED("structured");

    companion object {
        fun fromWireName(raw: String?): AssistantTone =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: SUPPORTIVE
    }
}

data class AssistantResponsePreferences(
    val verbosity: AssistantVerbosity = AssistantVerbosity.BALANCED,
    val tone: AssistantTone = AssistantTone.SUPPORTIVE
)
