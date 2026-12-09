package com.drmohammed.antiporn.waqfa.engine

import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import java.util.Locale

internal object WaqfaSessionBudgetMath {

    fun pause(session: WaqfaSession, nowTrustedMs: Long): WaqfaSession {
        if (session.isOpenSession || session.isPaused) return session
        val remaining = session.remainingMs(nowTrustedMs)
        return session.copy(
            remainingActiveMs = remaining,
            pausedAtTrustedMs = nowTrustedMs
        )
    }

    fun resume(session: WaqfaSession, nowTrustedMs: Long): WaqfaSession {
        if (session.isOpenSession || !session.isPaused) return session
        val remaining = maxOf(0L, session.remainingActiveMs)
        return session.copy(
            plannedEndAtTrustedMs = nowTrustedMs + remaining,
            remainingActiveMs = remaining,
            pausedAtTrustedMs = null
        )
    }

    fun extend(session: WaqfaSession, extraMinutes: Int, nowTrustedMs: Long): WaqfaSession {
        require(extraMinutes > 0) { "extraMinutes must be positive, was $extraMinutes" }
        val extraMs = extraMinutes * 60_000L
        val currentRemaining = session.remainingMs(nowTrustedMs)
        val newRemaining = currentRemaining + extraMs
        val newPlannedEnd = if (session.isPaused) {
            session.plannedEndAtTrustedMs + extraMs
        } else {
            nowTrustedMs + newRemaining
        }
        val newDurationMinutes = (session.durationMinutes.toLong() + extraMinutes)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return session.copy(
            plannedEndAtTrustedMs = newPlannedEnd,
            durationMinutes = newDurationMinutes,
            remainingActiveMs = newRemaining,
            isExtended = true
        )
    }

    fun formatRemainingMmSs(remainingMs: Long): String {
        val safeMs = remainingMs.coerceAtLeast(0L)
        val totalSeconds = (safeMs / 1000L) + if (safeMs % 1000L > 0L) 1L else 0L
        val mins = totalSeconds / 60L
        val secs = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}
