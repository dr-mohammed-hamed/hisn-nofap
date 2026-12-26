package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages short-lived verified access sessions (page/section level) and single-use scoped
 * target grants for [SelfControlLockStore].
 */
internal class VerifiedAccessGrantCoordinator(
    private val lockSetGuard: Any,
    private val elapsedRealtimeProvider: () -> Long,
    private val ensureMigrated: () -> Unit,
    private val isV3AuthoritativeLocked: () -> Boolean
) {
    private data class VerifiedGrant(
        val section: SelfControlSection,
        val expiresAtElapsedMs: Long,
        val hardCapExpiresAtElapsedMs: Long,
        val activeStartedCount: Int = 0,
        val backgroundedAtElapsedMs: Long = 0L,
        val satisfiedLockTypes: Set<SelfControlLockType> = emptySet()
    )

    private data class ScopedTargetGrant(
        val expiresAtElapsedMs: Long,
        val satisfiedLockTypes: Set<SelfControlLockType> = emptySet()
    )

    private val verifiedGrants = mutableMapOf<SelfControlSection, VerifiedGrant>()

    private val verifiedTargetGrants = ConcurrentHashMap<String, ScopedTargetGrant>()

    private fun hasAnyActiveSessionLocked(now: Long): Boolean =
        now > 0L && verifiedGrants.values.any { grant ->
            grant.activeStartedCount > 0 && now < grant.hardCapExpiresAtElapsedMs
        }

    private fun isGrantUnexpiredLocked(
        grant: VerifiedGrant,
        now: Long,
        hasActiveStackSession: Boolean
    ): Boolean =
        now > 0L && now < grant.hardCapExpiresAtElapsedMs && (
            grant.activeStartedCount > 0 ||
                hasActiveStackSession ||
                (now < grant.expiresAtElapsedMs &&
                    grant.expiresAtElapsedMs - now <= SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS)
            )

    private fun pruneExpiredGrantsLocked(now: Long) {
        val hasActive = hasAnyActiveSessionLocked(now)
        val iter = verifiedGrants.entries.iterator()
        while (iter.hasNext()) {
            if (!isGrantUnexpiredLocked(iter.next().value, now, hasActive)) {
                iter.remove()
            }
        }
    }

    private fun resolveCompatibleGrantKeyLocked(
        section: SelfControlSection,
        now: Long
    ): SelfControlSection? {
        pruneExpiredGrantsLocked(now)
        if (verifiedGrants.containsKey(section)) return section
        return verifiedGrants.keys.firstOrNull { isSectionCompatible(it, section) }
    }

    private fun isSectionCompatible(
        grantedSection: SelfControlSection,
        requestedSection: SelfControlSection
    ): Boolean {
        if (grantedSection == SelfControlSection.GENERAL || grantedSection == requestedSection) return true
        if (isV3AuthoritativeLocked()) return false
        return when (grantedSection) {
            SelfControlSection.FORTRESSES -> requestedSection == SelfControlSection.FORTRESS_UNLOCK
            SelfControlSection.FORTRESS_UNLOCK -> requestedSection == SelfControlSection.FORTRESSES
            SelfControlSection.PAGE_SHIELD -> requestedSection == SelfControlSection.HIDDEN_BROWSER_SHIELD
            SelfControlSection.WEB_FILTER -> requestedSection == SelfControlSection.HIDDEN_BROWSER_SHIELD
            else -> false
        }
    }

    fun grantVerifiedAccessWindow(
        section: SelfControlSection,
        durationMs: Long,
        satisfiedLockTypes: Set<SelfControlLockType>
    ) {
        if (durationMs <= 0L) return
        val boundedMs = durationMs.coerceAtMost(SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS)
        val now = elapsedRealtimeProvider()
        if (now <= 0L) return
        synchronized(lockSetGuard) {
            ensureMigrated()
            pruneExpiredGrantsLocked(now)
            val prevKey = resolveCompatibleGrantKeyLocked(section, now)
            val prev = prevKey?.let { verifiedGrants[it] }
            val mergedSatisfied = if (prev != null) {
                prev.satisfiedLockTypes + satisfiedLockTypes
            } else {
                satisfiedLockTypes
            }
            val existingSame = verifiedGrants[section]
            verifiedGrants[section] = VerifiedGrant(
                section = section,
                expiresAtElapsedMs = now + boundedMs,
                hardCapExpiresAtElapsedMs = now + SelfControlLockStore.HARD_SESSION_CAP_MS,
                activeStartedCount = existingSame?.activeStartedCount ?: 0,
                backgroundedAtElapsedMs = existingSame?.backgroundedAtElapsedMs ?: 0L,
                satisfiedLockTypes = mergedSatisfied
            )
        }
    }

    fun getPageSatisfiedLocks(section: SelfControlSection): Set<SelfControlLockType> = synchronized(lockSetGuard) {
        val now = elapsedRealtimeProvider()
        val key = resolveCompatibleGrantKeyLocked(section, now) ?: return@synchronized emptySet()
        verifiedGrants[key]?.satisfiedLockTypes ?: emptySet()
    }

    fun grantVerifiedTargetAccess(
        targetId: String,
        satisfiedTypes: Set<SelfControlLockType>
    ) {
        if (targetId.isBlank()) return
        val now = elapsedRealtimeProvider()
        verifiedTargetGrants[targetId] = ScopedTargetGrant(
            expiresAtElapsedMs = now + SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS,
            satisfiedLockTypes = satisfiedTypes
        )
    }

    fun consumeVerifiedTargetAccess(targetId: String): Boolean {
        val grant = verifiedTargetGrants.remove(targetId) ?: return false
        val now = elapsedRealtimeProvider()
        return now > 0L &&
            now < grant.expiresAtElapsedMs &&
            grant.expiresAtElapsedMs - now <= SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS
    }

    fun beginVerifiedActivitySession(section: SelfControlSection): Boolean = synchronized(lockSetGuard) {
        val now = elapsedRealtimeProvider()
        val key = resolveCompatibleGrantKeyLocked(section, now) ?: return@synchronized false
        val grant = verifiedGrants[key] ?: return@synchronized false
        verifiedGrants[key] = grant.copy(
            activeStartedCount = grant.activeStartedCount + 1,
            backgroundedAtElapsedMs = 0L
        )
        true
    }

    fun endVerifiedActivitySession(section: SelfControlSection) = synchronized(lockSetGuard) {
        val now = elapsedRealtimeProvider()
        val key = verifiedGrants.entries.firstOrNull { it.key == section && it.value.activeStartedCount > 0 }?.key
            ?: verifiedGrants.entries.firstOrNull { isSectionCompatible(it.key, section) && it.value.activeStartedCount > 0 }?.key
            ?: verifiedGrants.keys.firstOrNull { it == section }
            ?: verifiedGrants.keys.firstOrNull { isSectionCompatible(it, section) }
            ?: return@synchronized
        val grant = verifiedGrants[key] ?: return@synchronized
        val nextCount = (grant.activeStartedCount - 1).coerceAtLeast(0)
        if (nextCount == 0) {
            val nextExpiry = minOf(
                now + SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS,
                grant.hardCapExpiresAtElapsedMs
            )
            if (now <= 0L || nextExpiry <= now) {
                verifiedGrants.remove(key)
            } else {
                verifiedGrants[key] = grant.copy(
                    activeStartedCount = 0,
                    backgroundedAtElapsedMs = now,
                    expiresAtElapsedMs = nextExpiry
                )
            }
            if (!hasAnyActiveSessionLocked(now)) {
                val updates = verifiedGrants.entries.mapNotNull { (sec, g) ->
                    if (sec == key) return@mapNotNull null
                    if (now <= 0L || now >= g.hardCapExpiresAtElapsedMs) {
                        return@mapNotNull sec to null
                    }
                    if (g.activeStartedCount == 0 && g.backgroundedAtElapsedMs <= 0L && now >= g.expiresAtElapsedMs) {
                        return@mapNotNull sec to null
                    }
                    val parentExpiry = minOf(
                        now + SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS,
                        g.hardCapExpiresAtElapsedMs
                    )
                    if (parentExpiry <= now) {
                        sec to null
                    } else if (g.expiresAtElapsedMs < parentExpiry) {
                        sec to g.copy(backgroundedAtElapsedMs = now, expiresAtElapsedMs = parentExpiry)
                    } else {
                        null
                    }
                }
                for ((sec, updated) in updates) {
                    if (updated == null) verifiedGrants.remove(sec) else verifiedGrants[sec] = updated
                }
            }
        } else {
            verifiedGrants[key] = grant.copy(activeStartedCount = nextCount)
        }
    }

    fun hasVerifiedAccessWindow(section: SelfControlSection?): Boolean = synchronized(lockSetGuard) {
        val now = elapsedRealtimeProvider()
        pruneExpiredGrantsLocked(now)
        if (verifiedGrants.isEmpty()) return@synchronized false
        section == null || resolveCompatibleGrantKeyLocked(section, now) != null
    }

    fun consumeVerifiedAccessWindow(section: SelfControlSection): Boolean = synchronized(lockSetGuard) {
        val now = elapsedRealtimeProvider()
        pruneExpiredGrantsLocked(now)
        val matchingKeys = verifiedGrants.keys.filter { isSectionCompatible(it, section) }
        if (matchingKeys.isEmpty()) return@synchronized false
        matchingKeys.forEach { verifiedGrants.remove(it) }
        true
    }

    fun revokeAllLocked() {
        verifiedGrants.clear()
        verifiedTargetGrants.clear()
    }

    fun revokeAll() = synchronized(lockSetGuard) {
        revokeAllLocked()
    }
}
