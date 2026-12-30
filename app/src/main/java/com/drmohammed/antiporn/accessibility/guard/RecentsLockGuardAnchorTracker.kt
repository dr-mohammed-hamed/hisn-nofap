package com.drmohammed.antiporn.accessibility.guard

/**
 * Pure, thread-safe state tracker for Recents Lock Guard anchor lifetime and
 * menu-lifecycle-scoped non-Hisn card suppression.
 *
 * Invariants:
 *  - A positively identified Hisn card touch or visible Recents Hisn anchor arms [lastHisnAnchorElapsedMs]
 *    and immediately clears any non-Hisn card suppression and menu state.
 *  - A positively identified non-Hisn app card touch (e.g. long-pressing HisnGram in a 2-column grid)
 *    opens a short pre-menu touch window ([otherCardSuppressWindowMs]) without wiping the underlying
 *    Recents anchor, so immediately touching Hisn afterwards still blocks.
 *  - Once a launcher menu is observed during that touch window, suppression stays scoped to the open
 *    menu lifecycle (bounded by [menuStaleCeilingMs]) until [clearOtherCardSuppressionOnMenuClosed]
 *    or [recordHisnAnchor] is called.
 */
internal class RecentsLockGuardAnchorTracker(
    private val anchorTtlMs: Long = DEFAULT_HISN_ANCHOR_TTL_MS,
    private val otherCardSuppressWindowMs: Long = DEFAULT_OTHER_CARD_SUPPRESS_WINDOW_MS,
    private val menuStaleCeilingMs: Long = DEFAULT_MENU_STALE_CEILING_MS
) {
    private val lock = Any()
    private var lastHisnAnchorElapsedMs: Long = 0L
    private var otherCardTouchedElapsedMs: Long = 0L
    private var otherCardMenuObserved: Boolean = false
    private var lastOtherCardMenuObservedMs: Long = 0L

    fun recordHisnAnchor(nowMs: Long) = synchronized(lock) {
        lastHisnAnchorElapsedMs = nowMs
        clearOtherCardSuppressionLocked()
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
        otherCardTouchedElapsedMs = nowMs
        otherCardMenuObserved = false
        lastOtherCardMenuObservedMs = 0L
    }

    /**
     * Promotes a recent non-Hisn card touch into menu-lifecycle-scoped suppression (or refreshes
     * an already-active menu suppression when [allowRefresh] is true). Returns true if suppression
     * is active for this menu.
     */
    fun markOtherCardMenuObserved(nowMs: Long, allowRefresh: Boolean = true): Boolean = synchronized(lock) {
        val touchActive = isTouchWindowActiveLocked(nowMs)
        val menuActive = isMenuWindowActiveLocked(nowMs)
        if (!touchActive && !menuActive) {
            return@synchronized false
        }
        if (!otherCardMenuObserved || allowRefresh) {
            otherCardMenuObserved = true
            lastOtherCardMenuObservedMs = nowMs
        }
        true
    }

    /**
     * Drops menu-lifecycle suppression when a Recents scan confirms no open menu is present.
     * Preserves an in-flight pre-menu touch window and ignores scans older than the latest touch
     * or menu observation.
     */
    fun clearOtherCardSuppressionOnMenuClosed(
        scanStartMs: Long = Long.MAX_VALUE,
        minMenuOpenAgeMs: Long = 0L
    ) = synchronized(lock) {
        if (otherCardMenuObserved &&
            otherCardTouchedElapsedMs <= scanStartMs &&
            lastOtherCardMenuObservedMs <= scanStartMs &&
            (scanStartMs - lastOtherCardMenuObservedMs) >= minMenuOpenAgeMs
        ) {
            clearOtherCardSuppressionLocked()
        }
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
        clearOtherCardSuppressionLocked()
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
     * Suppressed only when the user just touched a positively identified non-Hisn app card or is
     * interacting with that card's open menu.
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

    private fun clearOtherCardSuppressionLocked() {
        otherCardTouchedElapsedMs = 0L
        otherCardMenuObserved = false
        lastOtherCardMenuObservedMs = 0L
    }

    private fun isTouchWindowActiveLocked(nowMs: Long): Boolean {
        val touchedMs = otherCardTouchedElapsedMs
        return touchedMs > 0L && (nowMs - touchedMs) in 0L..otherCardSuppressWindowMs
    }

    private fun isMenuWindowActiveLocked(nowMs: Long): Boolean =
        otherCardMenuObserved &&
            lastOtherCardMenuObservedMs > 0L &&
            (nowMs - lastOtherCardMenuObservedMs) in 0L..menuStaleCeilingMs

    private fun isOtherCardTouchSuppressedLocked(nowMs: Long): Boolean =
        isTouchWindowActiveLocked(nowMs) || isMenuWindowActiveLocked(nowMs)

    companion object {
        const val DEFAULT_HISN_ANCHOR_TTL_MS = 10 * 60_000L
        const val DEFAULT_OTHER_CARD_SUPPRESS_WINDOW_MS = 900L
        const val DEFAULT_MENU_STALE_CEILING_MS = 15_000L
        const val DEFAULT_MENU_CLOSE_CONTENT_SETTLE_MS = 250L
    }
}
