package com.drmohammed.antiporn.waqfa.model

/**
 * كائن النطاق (Domain Model) لجلسة «وَقْفَة».
 */
data class WaqfaSession(
    val id: Long = 0L,
    val sessionId: String,
    val packageName: String,
    val appName: String,
    val intentType: WaqfaIntentType,
    val reasonOrFeeling: String?,
    val durationMinutes: Int,
    val startedAtTrustedMs: Long,
    val plannedEndAtTrustedMs: Long,
    val actualEndAtTrustedMs: Long? = null,
    val endActionApplied: String? = null,
    val isActive: Boolean = true,
    val isExtended: Boolean = false,
    val remainingActiveMs: Long = if (durationMinutes <= 0) 0L else durationMinutes * 60_000L,
    val pausedAtTrustedMs: Long? = null
) {
    val isOpenSession: Boolean get() = durationMinutes <= 0
    val isPaused: Boolean get() = pausedAtTrustedMs != null

    fun isIdleExpired(currentTimeMs: Long, idleLimitMs: Long = DEFAULT_PAUSED_IDLE_EXPIRY_MS): Boolean {
        val pausedAt = pausedAtTrustedMs ?: return false
        return (currentTimeMs - pausedAt) >= idleLimitMs
    }

    fun isExpired(currentTimeMs: Long): Boolean {
        if (isOpenSession) return false
        if (isPaused) {
            return remainingActiveMs <= 0L || isIdleExpired(currentTimeMs)
        }
        return currentTimeMs >= plannedEndAtTrustedMs
    }

    fun remainingMs(currentTimeMs: Long): Long {
        if (isOpenSession) return 0L
        if (isPaused) return maxOf(0L, remainingActiveMs)
        return maxOf(0L, plannedEndAtTrustedMs - currentTimeMs)
    }

    companion object {
        const val ACTION_EXIT_ONLY = "EXIT_ONLY"
        const val ACTION_EXIT_AND_FREEZE = "EXIT_AND_FREEZE"
        const val ACTION_NOTIFY_ONLY = "NOTIFY_ONLY"
        const val ACTION_USER_EARLY_EXIT = "USER_EARLY_EXIT"
        const val ACTION_IDLE_EXPIRED = "IDLE_EXPIRED"
        const val DEFAULT_PAUSED_IDLE_EXPIRY_MS = 30L * 60_000L
    }
}
