package com.drmohammed.antiporn.accessibility.guard

/**
 * Pure, thread-safe state tracker for Recents Lock Guard anchor lifetime and
 * short-lived non-Hisn card touch suppression.
 *
 * Invariants:
 *  - A positively identified Hisn card touch or visible Recents Hisn anchor arms [lastHisnAnchorElapsedMs]
 *    and immediately clears any non-Hisn card suppression.
 *  - A positively identified non-Hisn app card touch (e.g. long-pressing HisnGram in a 2-column grid)
 *    suppresses stale anchor carryover for [otherCardSuppressWindowMs] without wiping the underlying
 *    Recents anchor, so immediately touching Hisn afterwards still blocks.
 */
internal class RecentsLockGuardAnchorTracker(
    private val anchorTtlMs: Long = DEFAULT_HISN_ANCHOR_TTL_MS,
    private val otherCardSuppressWindowMs: Long = DEFAULT_OTHER_CARD_SUPPRESS_WINDOW_MS
) {
    private val lock = Any()
    private var lastHisnAnchorElapsedMs: Long = 0L
    private var lastOtherCardTouchedElapsedMs: Long = 0L

    fun recordHisnAnchor(nowMs: Long) = synchronized(lock) {
        lastHisnAnchorElapsedMs = nowMs
        lastOtherCardTouchedElapsedMs = 0L
    }

    /**
     * Records a passive background-scan Hisn anchor without clearing an active non-Hisn card
     * suppression and without letting an older scan overwrite a newer anchor timestamp.
     */
    fun recordHisnAnchorFromScan(scanStartMs: Long) = synchronized(lock) {
        if (isOtherCardTouchSuppressedLocked(scanStartMs)) return@synchronized
        if (scanStartMs >= lastHisnAnchorElapsedMs) {
            lastHisnAnchorElapsedMs = scanStartMs
        }
    }

    fun recordOtherCardTouched(nowMs: Long) = synchronized(lock) {
        lastOtherCardTouchedElapsedMs = nowMs
    }

    fun clearHisnAnchorIfOlderThan(scanStartMs: Long) = synchronized(lock) {
        if (scanStartMs >= lastHisnAnchorElapsedMs) {
            lastHisnAnchorElapsedMs = 0L
        }
    }

    fun clearHisnAnchor() = synchronized(lock) {
        lastHisnAnchorElapsedMs = 0L
    }

    fun clearAll() = synchronized(lock) {
        lastHisnAnchorElapsedMs = 0L
        lastOtherCardTouchedElapsedMs = 0L
    }

    fun hasRecentHisnAnchor(nowMs: Long): Boolean = synchronized(lock) {
        val anchorMs = lastHisnAnchorElapsedMs
        anchorMs > 0L && (nowMs - anchorMs) in 0L..anchorTtlMs
    }

    fun isOtherCardTouchSuppressed(nowMs: Long): Boolean = synchronized(lock) {
        isOtherCardTouchSuppressedLocked(nowMs)
    }

    /**
     * Returns true when a recent Hisn anchor should be passed to [RecentsLockGuardMatcher.evaluate].
     * Suppressed only when the user just touched a positively identified non-Hisn app card.
     */
    fun isEffectiveRecentAnchorActive(nowMs: Long): Boolean = synchronized(lock) {
        val anchorMs = lastHisnAnchorElapsedMs
        anchorMs > 0L &&
            (nowMs - anchorMs) in 0L..anchorTtlMs &&
            !isOtherCardTouchSuppressedLocked(nowMs)
    }

    internal fun setLastHisnAnchorElapsedForTesting(elapsedMs: Long) = synchronized(lock) {
        lastHisnAnchorElapsedMs = elapsedMs
    }

    private fun isOtherCardTouchSuppressedLocked(nowMs: Long): Boolean {
        val touchedMs = lastOtherCardTouchedElapsedMs
        return touchedMs > 0L && (nowMs - touchedMs) in 0L..otherCardSuppressWindowMs
    }

    companion object {
        const val DEFAULT_HISN_ANCHOR_TTL_MS = 10 * 60_000L
        const val DEFAULT_OTHER_CARD_SUPPRESS_WINDOW_MS = 2_000L
    }
}
