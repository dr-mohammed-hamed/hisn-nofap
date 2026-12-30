package com.drmohammed.antiporn.ui.control.gate.engine

import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule

/**
 * Single declarative source of truth for Hisn's "Core Protection Wall" ("حائط الصد الأساسي").
 * Every target here is option-level (opt:*) so tightening (adding sites, freezing apps,
 * adding words) remains unrestricted while weakening requires the user's key.
 *
 * Intentionally excluded:
 * - Night Curfew (opt:curfew_*)
 * - Waqfa (opt:waqfa_*)
 * - Page Shield (page:page_shield)
 * - Hidden Browser Shield (opt:hb_*)
 * - Phone Date/Time lock (opt:other_datetime)
 */
object CoreProtectionWallSpec {

    val CORE_WALL_TARGETS: List<String> = listOf(
        // 1. Web & Network
        LockTargetIds.WEB_DNS,
        LockTargetIds.WEB_SITE_RULES,
        LockTargetIds.WEB_SITE_MODE,
        LockTargetIds.WEB_FORCE_GOOGLE,
        LockTargetIds.WEB_EXTERNAL_VPN,
        LockTargetIds.WEB_INCOGNITO,
        LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
        // 2. App Manager
        LockTargetIds.APP_NEW_INSTALLS,
        LockTargetIds.APP_UNFREEZE_GLOBAL,
        // 3. Emergency Fortress
        LockTargetIds.FORTRESS_EARLY_UNLOCK,
        LockTargetIds.FORTRESS_EMERGENCY,
        // 4. Word Shield
        LockTargetIds.WS_MASTER,
        LockTargetIds.WS_WORDS,
        // 5. Additional Settings (Timezone only — not phone clock)
        LockTargetIds.OTHER_TIMEZONE
    )

    enum class CoreWallConflictPolicy(val storageKey: String) {
        SKIP_ALREADY_LOCKED("skip_already_locked"),
        COMBINE_ALL_REQUIRED("combine_all_required");

        companion object {
            fun fromKey(key: String?): CoreWallConflictPolicy =
                entries.firstOrNull { it.storageKey == key } ?: SKIP_ALREADY_LOCKED
        }
    }

    data class CoreWallInspection(
        val totalTargets: Int,
        val alreadyLockedCount: Int,
        val unlockedCount: Int,
        val anyOneEscalationCount: Int
    )

    data class ApplyResult(
        val appliedCount: Int,
        val skippedAlreadyProtectedCount: Int,
        val failedCount: Int = 0
    )

    private fun hasHardOverride(rule: TargetLockRule): Boolean =
        rule.activeLocks.any {
            it == SelfControlLockType.TIME_LOCK_VAULT || it == SelfControlLockType.GUARDIAN_APPROVAL
        }

    fun inspectCoreWall(
        lockStore: SelfControlLockStore,
        candidateLockType: SelfControlLockType? = null
    ): CoreWallInspection {
        lockStore.clearExpiredTimeLockIfElapsed()
        var alreadyLockedCount = 0
        var anyOneEscalationCount = 0
        for (targetId in CORE_WALL_TARGETS) {
            val existing = lockStore.getRuleFor(targetId)
            if (existing.isLocked) {
                alreadyLockedCount++
                if (
                    candidateLockType != null &&
                    candidateLockType !in existing.activeLocks &&
                    existing.combinationMode == LockCombinationMode.ANY_ONE &&
                    !hasHardOverride(existing)
                ) {
                    anyOneEscalationCount++
                }
            }
        }
        return CoreWallInspection(
            totalTargets = CORE_WALL_TARGETS.size,
            alreadyLockedCount = alreadyLockedCount,
            unlockedCount = CORE_WALL_TARGETS.size - alreadyLockedCount,
            anyOneEscalationCount = anyOneEscalationCount
        )
    }

    /**
     * Applies [lockType] monotonically to every target in [CORE_WALL_TARGETS] using a single
     * batched commit and state notification. Never strips existing locks or weakens Time-Lock
     * Vault / Guardian rules. Under [CoreWallConflictPolicy.COMBINE_ALL_REQUIRED], escalates
     * non-override `ANY_ONE` rules to `ALL_REQUIRED` to prevent introducing an OR-bypass when
     * adding a companion key; under [CoreWallConflictPolicy.SKIP_ALREADY_LOCKED], leaves any
     * already-locked target untouched.
     */
    fun applyKeyToCoreWall(
        lockStore: SelfControlLockStore,
        lockType: SelfControlLockType,
        conflictPolicy: CoreWallConflictPolicy = CoreWallConflictPolicy.COMBINE_ALL_REQUIRED
    ): ApplyResult {
        var skipped = 0
        val updates = LinkedHashMap<String, TargetLockRule>()
        for (targetId in CORE_WALL_TARGETS) {
            val existing = lockStore.getRuleFor(targetId)
            if (lockType in existing.activeLocks) {
                skipped++
                continue
            }
            if (conflictPolicy == CoreWallConflictPolicy.SKIP_ALREADY_LOCKED && existing.isLocked) {
                skipped++
                continue
            }
            val nextMode = when {
                existing.activeLocks.isEmpty() -> LockCombinationMode.ALL_REQUIRED
                existing.combinationMode == LockCombinationMode.ANY_ONE && !hasHardOverride(existing) ->
                    LockCombinationMode.ALL_REQUIRED
                else -> existing.combinationMode
            }
            updates[targetId] = existing.copy(
                activeLocks = existing.activeLocks + lockType,
                combinationMode = nextMode
            )
        }
        if (updates.isEmpty()) {
            return ApplyResult(appliedCount = 0, skippedAlreadyProtectedCount = skipped, failedCount = 0)
        }
        val results = lockStore.setRulesForBatch(updates)
        val applied = results.values.count { it }
        val failed = results.values.count { !it }
        return ApplyResult(
            appliedCount = applied,
            skippedAlreadyProtectedCount = skipped,
            failedCount = failed
        )
    }

    fun isCoreWallProtected(lockStore: SelfControlLockStore): Boolean {
        lockStore.clearExpiredTimeLockIfElapsed()
        return CORE_WALL_TARGETS.all { lockStore.getRuleFor(it).isLocked }
    }
}
