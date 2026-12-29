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

    data class ApplyResult(
        val appliedCount: Int,
        val skippedAlreadyProtectedCount: Int,
        val failedCount: Int = 0
    )

    /**
     * Applies [lockType] monotonically to every target in [CORE_WALL_TARGETS] using a single
     * batched commit and state notification. Never strips existing locks or weakens Time-Lock
     * Vault / Guardian rules. Escalates non-override `ANY_ONE` rules to `ALL_REQUIRED` to
     * prevent introducing an OR-bypass when adding a companion key.
     */
    fun applyKeyToCoreWall(
        lockStore: SelfControlLockStore,
        lockType: SelfControlLockType
    ): ApplyResult {
        var skipped = 0
        val updates = LinkedHashMap<String, TargetLockRule>()
        for (targetId in CORE_WALL_TARGETS) {
            val existing = lockStore.getRuleFor(targetId)
            if (lockType in existing.activeLocks) {
                skipped++
                continue
            }
            val hasHardOverride = existing.activeLocks.any {
                it == SelfControlLockType.TIME_LOCK_VAULT || it == SelfControlLockType.GUARDIAN_APPROVAL
            }
            val nextMode = when {
                existing.activeLocks.isEmpty() -> LockCombinationMode.ALL_REQUIRED
                existing.combinationMode == LockCombinationMode.ANY_ONE && !hasHardOverride ->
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
