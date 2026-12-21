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

    @Volatile
    private var verifiedGrant: VerifiedGrant? = null

    private val verifiedTargetGrants = ConcurrentHashMap<String, ScopedTargetGrant>()

    private fun isGrantUnexpiredLocked(grant: VerifiedGrant, now: Long): Boolean =
        now > 0L && now < grant.hardCapExpiresAtElapsedMs && (
            grant.activeStartedCount > 0 ||
                (now < grant.expiresAtElapsedMs &&
                    grant.expiresAtElapsedMs - now <= SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS)
            )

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
        synchronized(lockSetGuard) {
            ensureMigrated()
            val prev = verifiedGrant
            val mergedSatisfied = if (
                prev != null &&
                isGrantUnexpiredLocked(prev, now) &&
                isSectionCompatible(prev.section, section)
            ) {
                prev.satisfiedLockTypes + satisfiedLockTypes
            } else {
                satisfiedLockTypes
            }
            verifiedGrant = VerifiedGrant(
                section = section,
                expiresAtElapsedMs = now + boundedMs,
                hardCapExpiresAtElapsedMs = now + SelfControlLockStore.HARD_SESSION_CAP_MS,
                satisfiedLockTypes = mergedSatisfied
            )
        }
    }

    fun getPageSatisfiedLocks(section: SelfControlSection): Set<SelfControlLockType> = synchronized(lockSetGuard) {
        val grant = verifiedGrant ?: return@synchronized emptySet()
        if (!isSectionCompatible(grant.section, section)) return@synchronized emptySet()
        val now = elapsedRealtimeProvider()
        if (!isGrantUnexpiredLocked(grant, now)) {
            verifiedGrant = null
            return@synchronized emptySet()
        }
        grant.satisfiedLockTypes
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
        val grant = verifiedGrant ?: return@synchronized false
        if (!isSectionCompatible(grant.section, section)) return@synchronized false
        val now = elapsedRealtimeProvider()
        if (!isGrantUnexpiredLocked(grant, now)) {
            verifiedGrant = null
            return@synchronized false
        }
        verifiedGrant = grant.copy(
            activeStartedCount = grant.activeStartedCount + 1,
            backgroundedAtElapsedMs = 0L
        )
        true
    }

    fun endVerifiedActivitySession(section: SelfControlSection) = synchronized(lockSetGuard) {
        val grant = verifiedGrant ?: return@synchronized
        if (!isSectionCompatible(grant.section, section)) return@synchronized
        val nextCount = (grant.activeStartedCount - 1).coerceAtLeast(0)
        if (nextCount == 0) {
            val bgAt = elapsedRealtimeProvider()
            val nextExpiry = minOf(
                bgAt + SelfControlLockStore.VERIFIED_ACCESS_WINDOW_MS,
                grant.hardCapExpiresAtElapsedMs
            )
            verifiedGrant = if (bgAt <= 0L || nextExpiry <= bgAt) {
                null
            } else {
                grant.copy(
                    activeStartedCount = 0,
                    backgroundedAtElapsedMs = bgAt,
                    expiresAtElapsedMs = nextExpiry
                )
            }
        } else {
            verifiedGrant = grant.copy(activeStartedCount = nextCount)
        }
    }

    fun hasVerifiedAccessWindow(section: SelfControlSection?): Boolean = synchronized(lockSetGuard) {
        val grant = verifiedGrant ?: return@synchronized false
        val now = elapsedRealtimeProvider()
        if (!isGrantUnexpiredLocked(grant, now)) {
            verifiedGrant = null
            return@synchronized false
        }
        section == null || isSectionCompatible(grant.section, section)
    }

    fun consumeVerifiedAccessWindow(section: SelfControlSection): Boolean = synchronized(lockSetGuard) {
        val grant = verifiedGrant ?: return@synchronized false
        val now = elapsedRealtimeProvider()
        if (!isGrantUnexpiredLocked(grant, now)) {
            verifiedGrant = null
            return@synchronized false
        }
        if (!isSectionCompatible(grant.section, section)) {
            return@synchronized false
        }
        verifiedGrant = null
        true
    }

    fun revokeAllLocked() {
        verifiedGrant = null
        verifiedTargetGrants.clear()
    }

    fun revokeAll() = synchronized(lockSetGuard) {
        revokeAllLocked()
    }
}
