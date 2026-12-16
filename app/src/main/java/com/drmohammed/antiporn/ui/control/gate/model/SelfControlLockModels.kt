package com.drmohammed.antiporn.ui.control.gate.model

import java.util.Calendar

enum class SelfControlLockType(
    val storageKey: String,
    val isInteractive: Boolean,
    val supportsEmergencyDelay: Boolean
) {
    TIME_LOCK_VAULT("time_lock_vault", isInteractive = false, supportsEmergencyDelay = false),
    WILLPOWER_WINDOW("willpower_window", isInteractive = false, supportsEmergencyDelay = false),
    CHARGER("charger", isInteractive = false, supportsEmergencyDelay = false),
    MOTIVATIONAL_PARAGRAPH("motivational_paragraph", isInteractive = true, supportsEmergencyDelay = false),
    RANDOM_SECRET_CODE("random_secret_code", isInteractive = true, supportsEmergencyDelay = true),
    NFC_TAG("nfc_tag", isInteractive = true, supportsEmergencyDelay = true),
    QR_CODE("qr_code", isInteractive = true, supportsEmergencyDelay = true);

    companion object {
        fun fromKey(raw: String?): SelfControlLockType? =
            entries.firstOrNull { it.storageKey == raw }
    }
}

enum class LockCombinationMode(val storageKey: String) {
    ALL_REQUIRED("and"),
    ANY_ONE("or");

    companion object {
        fun fromKey(raw: String?): LockCombinationMode =
            entries.firstOrNull { it.storageKey == raw } ?: ALL_REQUIRED
    }
}

sealed interface UnlockSessionPolicy {
    /** Default active policy: every protected action requires a fresh unlock. */
    data object SingleAction : UnlockSessionPolicy

    /** Architecture-ready for future timed unlock sessions without refactoring call sites. */
    data class TimedWindow(val durationMs: Long) : UnlockSessionPolicy
}

data class WillpowerWindowConfig(
    val allowedDays: Set<Int> = ALL_DAYS,
    val startMinuteOfDay: Int = 8 * 60,
    val endMinuteOfDay: Int = 9 * 60
) {
    companion object {
        val ALL_DAYS: Set<Int> = setOf(
            Calendar.SUNDAY,
            Calendar.MONDAY,
            Calendar.TUESDAY,
            Calendar.WEDNESDAY,
            Calendar.THURSDAY,
            Calendar.FRIDAY,
            Calendar.SATURDAY
        )
    }
}

data class TimeLockVaultConfig(
    val unlockAtTrustedMs: Long = 0L,
    val startedAtElapsedMs: Long = 0L,
    val durationMs: Long = 0L,
    val isOfflineMonotonic: Boolean = false,
    val accumulatedElapsedMs: Long = 0L
) {
    val isConfigured: Boolean
        get() = durationMs > 0L && (unlockAtTrustedMs > 0L || startedAtElapsedMs > 0L || accumulatedElapsedMs > 0L)
}

object EmergencyDelayBounds {
    const val MIN_HOURS = 12
    const val MAX_HOURS = 720 // 30 days (1 month)
    const val DEFAULT_HOURS = 24
    val PRESET_HOURS: List<Int> = listOf(12, 24, 48, 72, 168, 336, 720)
}
