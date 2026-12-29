package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockBounds
import com.drmohammed.antiporn.ui.control.gate.model.DelayedUnlockConfig
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Stores and validates per-page (`page:*`) and per-control (`opt:*`) v3 lock rules as JSON
 * inside [SelfControlLockStore]'s SharedPreferences, protected by an optional HMAC-SHA256 signature.
 */
class OptionLockRegistry internal constructor(
    private val prefs: SharedPreferences,
    private val trustedTimeProvider: () -> Long,
    private val isTrustedTimeProvider: () -> Boolean,
    private val elapsedRealtimeProvider: () -> Long,
    private val signer: LockPayloadSigner = NoOpLockPayloadSigner,
    private val onTamperDetected: (String) -> Unit = {},
    private val guard: Any = Any()
) {
    private val timeLockEvaluator = TimeLockVaultEvaluator()
    private val delayedUnlockEvaluator = DelayedUnlockEvaluator()

    @Volatile
    private var cachedRules: MutableMap<String, TargetLockRule>? = null

    private var isSelfWriting = false

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_OPTION_LOCKS_JSON || key == KEY_OPTION_LOCKS_HMAC || key == null) {
            synchronized(guard) {
                if (!isSelfWriting) {
                    cachedRules = null
                }
            }
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
    }

    fun hasAnyRules(): Boolean = synchronized(guard) {
        loadRulesLocked().values.any { it.isLocked }
    }

    fun getAllRules(): Map<String, TargetLockRule> = synchronized(guard) {
        loadRulesLocked().toMap()
    }

    fun getRule(targetId: String): TargetLockRule = synchronized(guard) {
        loadRulesLocked()[targetId] ?: TargetLockRule()
    }

    fun getAllLockedTargetIds(): Set<String> = synchronized(guard) {
        loadRulesLocked().filterValues { it.isLocked }.keys.toSet()
    }

    fun getTargetIdsWithDelayedUnlock(): Set<String> = synchronized(guard) {
        loadRulesLocked()
            .filterValues { SelfControlLockType.DELAYED_UNLOCK in it.activeLocks }
            .keys
            .toSet()
    }

    fun getAllUsedLockTypes(): Set<SelfControlLockType> = synchronized(guard) {
        loadRulesLocked().values.flatMapTo(mutableSetOf()) { it.activeLocks }
    }

    fun isLockTypeUsed(type: SelfControlLockType): Boolean = synchronized(guard) {
        loadRulesLocked().values.any { type in it.activeLocks }
    }

    fun isLockTypeUsedOnActiveTimeLockedTarget(type: SelfControlLockType): Boolean = synchronized(guard) {
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        loadRulesLocked().values.any { rule ->
            type in rule.activeLocks && isTimeLockActiveLocked(rule, nowTrusted, isTrusted, nowElapsed)
        }
    }

    fun hasAnyActiveTimeLock(): Boolean = synchronized(guard) {
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        loadRulesLocked().values.any { rule ->
            SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks &&
                rule.timeLockConfig?.isConfigured == true &&
                timeLockEvaluator.evaluate(rule.timeLockConfig, nowTrusted, isTrusted, nowElapsed).isLocked
        }
    }

    fun hasAnyPendingDelayedUnlock(): Boolean = synchronized(guard) {
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        loadRulesLocked().values.any { rule ->
            SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks &&
                delayedUnlockEvaluator.evaluate(
                    rule.delayedUnlockConfig,
                    nowTrusted,
                    isTrusted,
                    nowElapsed
                ) is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending
        }
    }

    fun getLatestActiveTimeLockUnlockAtMs(): Long = synchronized(guard) {
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        var maxUnlockAt = 0L
        for (rule in loadRulesLocked().values) {
            val cfg = rule.timeLockConfig ?: continue
            if (SelfControlLockType.TIME_LOCK_VAULT !in rule.activeLocks || !cfg.isConfigured) continue
            if (!timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed).isLocked) continue
            if (cfg.unlockAtTrustedMs > maxUnlockAt) {
                maxUnlockAt = cfg.unlockAtTrustedMs
            }
        }
        maxUnlockAt
    }

    fun getEarliestActiveTimeLockRemainingMs(): Long = synchronized(guard) {
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        var minRemaining = Long.MAX_VALUE
        for (rule in loadRulesLocked().values) {
            val cfg = rule.timeLockConfig ?: continue
            if (SelfControlLockType.TIME_LOCK_VAULT !in rule.activeLocks || !cfg.isConfigured) continue
            val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
            if (status.isLocked && status.remainingMs > 0L && status.remainingMs < minRemaining) {
                minRemaining = status.remainingMs
            }
        }
        if (minRemaining == Long.MAX_VALUE) 0L else minRemaining
    }

    fun isTimeLockActiveForTarget(targetId: String): Boolean = synchronized(guard) {
        val rule = loadRulesLocked()[targetId] ?: return@synchronized false
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        isTimeLockActiveLocked(rule, nowTrusted, isTrusted, nowElapsed)
    }

    /**
     * Saves or replaces the rule for [targetId].
     * Enforces [SelfControlLockType.TIME_LOCK_VAULT] immutability: while a Time-Lock Vault is
     * actively locked on [targetId], it cannot be removed, shortened, or stripped of companion locks.
     */
    fun setRule(targetId: String, rule: TargetLockRule): Boolean = synchronized(guard) {
        if (targetId.isBlank()) return@synchronized false
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId]
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()

        // Rule A1: Ward can never remove GUARDIAN_APPROVAL directly via setRule.
        if (existing != null &&
            SelfControlLockType.GUARDIAN_APPROVAL in existing.activeLocks &&
            SelfControlLockType.GUARDIAN_APPROVAL !in rule.activeLocks
        ) {
            return@synchronized false
        }

        if (existing != null && isTimeLockActiveLocked(existing, nowTrusted, isTrusted, nowElapsed)) {
            if (!existing.activeLocks.all { it in rule.activeLocks }) {
                return@synchronized false
            }
            val currentCfg = existing.timeLockConfig ?: return@synchronized false
            val currentStatus = timeLockEvaluator.evaluate(currentCfg, nowTrusted, isTrusted, nowElapsed)
            val nextCfg = rule.timeLockConfig ?: return@synchronized false
            if (!nextCfg.isConfigured || nextCfg.accumulatedElapsedMs < 0L) return@synchronized false
            if (nextCfg.durationMs < currentStatus.remainingMs) return@synchronized false
            if ((nextCfg.durationMs - nextCfg.accumulatedElapsedMs) < currentStatus.remainingMs) {
                return@synchronized false
            }
            if (!currentCfg.isOfflineMonotonic && nextCfg.isOfflineMonotonic) return@synchronized false
            if (!currentCfg.isOfflineMonotonic && nextCfg.unlockAtTrustedMs < currentCfg.unlockAtTrustedMs) {
                return@synchronized false
            }
            val nextStatus = timeLockEvaluator.evaluate(nextCfg, nowTrusted, isTrusted, nowElapsed)
            if (nextStatus.remainingMs < currentStatus.remainingMs) {
                return@synchronized false
            }
            if (rule.combinationMode != existing.combinationMode && existing.combinationMode == LockCombinationMode.ALL_REQUIRED) {
                // Hard Override: never weaken combination mode while Time-Lock is active
                return@synchronized false
            }
            val existingDelay = existing.delayedUnlockConfig
            val nextDelay = rule.delayedUnlockConfig
            if (SelfControlLockType.DELAYED_UNLOCK in existing.activeLocks && existingDelay != null) {
                if (nextDelay == null || nextDelay.delayHours < existingDelay.delayHours) {
                    return@synchronized false
                }
            }
            if (SelfControlLockType.WILLPOWER_WINDOW in existing.activeLocks &&
                rule.customWillpowerConfig != existing.customWillpowerConfig
            ) {
                return@synchronized false
            }
        }

        val normalized = normalizeRule(rule, existing, nowTrusted, isTrusted, nowElapsed)
        if (!normalized.isLocked) {
            nextRules.remove(targetId)
        } else {
            nextRules[targetId] = normalized
        }
        persistRulesLocked(nextRules)
    }

    /**
     * Atomically applies multiple rule updates under a single HMAC sign and single `commit()`.
     * Preserves Rule A1 and Time-Lock immutability per target.
     */
    internal fun setRulesBatch(updates: Map<String, TargetLockRule>): Map<String, Boolean> = synchronized(guard) {
        if (updates.isEmpty()) return@synchronized emptyMap()
        val nextRules = loadRulesLocked().toMutableMap()
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        val results = LinkedHashMap<String, Boolean>(updates.size)
        var anyAccepted = false

        for ((targetId, rule) in updates) {
            if (targetId.isBlank() || !canAcceptRuleUpdateLocked(nextRules[targetId], rule, nowTrusted, isTrusted, nowElapsed)) {
                results[targetId] = false
                continue
            }
            val normalized = normalizeRule(rule, nextRules[targetId], nowTrusted, isTrusted, nowElapsed)
            if (!normalized.isLocked) nextRules.remove(targetId) else nextRules[targetId] = normalized
            results[targetId] = true
            anyAccepted = true
        }
        if (anyAccepted && !persistRulesLocked(nextRules)) {
            results.keys.forEach { key -> if (results[key] == true) results[key] = false }
        }
        results
    }

    private fun canAcceptRuleUpdateLocked(
        existing: TargetLockRule?,
        rule: TargetLockRule,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): Boolean {
        if (existing != null &&
            SelfControlLockType.GUARDIAN_APPROVAL in existing.activeLocks &&
            SelfControlLockType.GUARDIAN_APPROVAL !in rule.activeLocks
        ) {
            return false
        }
        if (existing != null && isTimeLockActiveLocked(existing, nowTrusted, isTrusted, nowElapsed)) {
            if (!existing.activeLocks.all { it in rule.activeLocks }) return false
            val currentCfg = existing.timeLockConfig ?: return false
            val currentStatus = timeLockEvaluator.evaluate(currentCfg, nowTrusted, isTrusted, nowElapsed)
            val nextCfg = rule.timeLockConfig ?: return false
            if (!nextCfg.isConfigured || nextCfg.accumulatedElapsedMs < 0L) return false
            if (nextCfg.durationMs < currentStatus.remainingMs) return false
            if ((nextCfg.durationMs - nextCfg.accumulatedElapsedMs) < currentStatus.remainingMs) return false
            if (!currentCfg.isOfflineMonotonic && nextCfg.isOfflineMonotonic) return false
            if (!currentCfg.isOfflineMonotonic && nextCfg.unlockAtTrustedMs < currentCfg.unlockAtTrustedMs) return false
            val nextStatus = timeLockEvaluator.evaluate(nextCfg, nowTrusted, isTrusted, nowElapsed)
            if (nextStatus.remainingMs < currentStatus.remainingMs) return false
            if (rule.combinationMode != existing.combinationMode && existing.combinationMode == LockCombinationMode.ALL_REQUIRED) {
                return false
            }
            val existingDelay = existing.delayedUnlockConfig
            val nextDelay = rule.delayedUnlockConfig
            if (SelfControlLockType.DELAYED_UNLOCK in existing.activeLocks && existingDelay != null) {
                if (nextDelay == null || nextDelay.delayHours < existingDelay.delayHours) return false
            }
            if (SelfControlLockType.WILLPOWER_WINDOW in existing.activeLocks &&
                rule.customWillpowerConfig != existing.customWillpowerConfig
            ) {
                return false
            }
        }
        return true
    }

    /**
     * Internal unchecked write used by migrations, emergency recovery, or Guardian overrides.
     */
    internal fun putRuleUnchecked(targetId: String, rule: TargetLockRule): Boolean = synchronized(guard) {
        if (targetId.isBlank()) return@synchronized false
        val nextRules = loadRulesLocked().toMutableMap()
        if (!rule.isLocked) {
            nextRules.remove(targetId)
        } else {
            nextRules[targetId] = rule
        }
        persistRulesLocked(nextRules)
    }

    /**
     * Batch unchecked write used by migration to commit + sign all targets atomically.
     */
    internal fun putAllRulesUnchecked(entries: Map<String, TargetLockRule>): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        var modified = false
        for ((targetId, rule) in entries) {
            if (targetId.isBlank()) continue
            if (!rule.isLocked) {
                if (nextRules.remove(targetId) != null) modified = true
            } else {
                nextRules[targetId] = rule
                modified = true
            }
        }
        if (!modified) return@synchronized true
        persistRulesLocked(nextRules)
    }

    fun removeRule(targetId: String): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: return@synchronized false
        if (SelfControlLockType.GUARDIAN_APPROVAL in existing.activeLocks) {
            return@synchronized false
        }
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        if (isTimeLockActiveLocked(existing, nowTrusted, isTrusted, nowElapsed)) {
            return@synchronized false
        }
        nextRules.remove(targetId)
        persistRulesLocked(nextRules)
    }

    /**
     * Unchecked removal used ONLY when the Guardian executes REMOVE_LOCK.
     * Strips [SelfControlLockType.GUARDIAN_APPROVAL] while preserving all other Ward locks.
     */
    internal fun removeGuardianApprovalLockUnchecked(targetId: String): Boolean = synchronized(guard) {
        if (targetId.isBlank()) return@synchronized false
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: return@synchronized false
        if (SelfControlLockType.GUARDIAN_APPROVAL !in existing.activeLocks) {
            return@synchronized false
        }
        val nextLocks = existing.activeLocks - SelfControlLockType.GUARDIAN_APPROVAL
        if (nextLocks.isEmpty()) {
            nextRules.remove(targetId)
        } else {
            nextRules[targetId] = existing.copy(activeLocks = nextLocks)
        }
        persistRulesLocked(nextRules)
    }

    /**
     * Unchecked bulk removal used ONLY when supervision ends (Rule A5) or Guardian resets all.
     * Preserves all non-Guardian Ward locks (e.g. Time-Lock Vault, QR Code).
     */
    internal fun releaseAllGuardianApprovalLocksUnchecked(): Boolean =
        stripLockTypeFromAllTargets(
            type = SelfControlLockType.GUARDIAN_APPROVAL,
            preserveTimeLocked = false
        )

    /**
     * Removes [type] from target rules. When [preserveTimeLocked] is false (default, used for
     * Guardian `forceClearLock` and completed emergency recovery), bypasses local Time-Lock
     * immutability guards. When [preserveTimeLocked] is true, targets with an active Time-Lock
     * Vault keep [type] intact.
     */
    fun stripLockTypeFromAllTargets(
        type: SelfControlLockType,
        preserveTimeLocked: Boolean = false
    ): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val nowTrusted = if (preserveTimeLocked) trustedTimeProvider() else 0L
        val isTrusted = preserveTimeLocked && isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = if (preserveTimeLocked) elapsedRealtimeProvider() else 0L
        var modified = false
        val iterator = nextRules.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val rule = entry.value
            if (type !in rule.activeLocks) continue
            if (preserveTimeLocked && isTimeLockActiveLocked(rule, nowTrusted, isTrusted, nowElapsed)) {
                continue
            }
            modified = true
            val nextLocks = rule.activeLocks - type
            if (nextLocks.isEmpty()) {
                iterator.remove()
            } else {
                entry.setValue(
                    rule.copy(
                        activeLocks = nextLocks,
                        timeLockConfig = if (type == SelfControlLockType.TIME_LOCK_VAULT) null else rule.timeLockConfig,
                        delayedUnlockConfig = if (type == SelfControlLockType.DELAYED_UNLOCK) null else rule.delayedUnlockConfig,
                        customWillpowerConfig = if (type == SelfControlLockType.WILLPOWER_WINDOW) null else rule.customWillpowerConfig
                    )
                )
            }
        }
        if (modified) {
            persistRulesLocked(nextRules)
        } else {
            false
        }
    }

    fun clearAll() = synchronized(guard) {
        val committed = try {
            isSelfWriting = true
            prefs.edit()
                .remove(KEY_OPTION_LOCKS_JSON)
                .remove(KEY_OPTION_LOCKS_HMAC)
                .remove(KEY_OPTION_LOCKS_JSON_BACKUP)
                .remove(KEY_OPTION_LOCKS_HMAC_BACKUP)
                .commit()
        } finally {
            isSelfWriting = false
        }
        if (committed) {
            cachedRules = mutableMapOf()
        }
    }

    fun extendTimeLock(targetId: String, newUnlockAtTrustedMs: Long, durationMs: Long): Boolean = synchronized(guard) {
        if (targetId.isBlank() || durationMs <= 0L) return@synchronized false
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: TargetLockRule()
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()

        val currentCfg = existing.timeLockConfig
        if (SelfControlLockType.TIME_LOCK_VAULT in existing.activeLocks && currentCfg?.isConfigured == true) {
            val status = timeLockEvaluator.evaluate(currentCfg, nowTrusted, isTrusted, nowElapsed)
            if (status.isLocked) {
                if (durationMs <= status.remainingMs) return@synchronized false
                if (!currentCfg.isOfflineMonotonic && !isTrusted) return@synchronized false
                if (!currentCfg.isOfflineMonotonic && isTrusted && newUnlockAtTrustedMs <= currentCfg.unlockAtTrustedMs) {
                    return@synchronized false
                }
            }
        }

        val computedUnlockAt = if (isTrusted) {
            val minTarget = safeAdd(nowTrusted, durationMs)
            maxOf(newUnlockAtTrustedMs, minTarget)
        } else {
            0L
        }
        val nextCfg = TimeLockVaultConfig(
            unlockAtTrustedMs = computedUnlockAt,
            startedAtElapsedMs = nowElapsed,
            durationMs = durationMs,
            isOfflineMonotonic = !isTrusted,
            accumulatedElapsedMs = 0L
        )
        nextRules[targetId] = existing.copy(
            activeLocks = existing.activeLocks + SelfControlLockType.TIME_LOCK_VAULT,
            timeLockConfig = nextCfg
        )
        persistRulesLocked(nextRules)
    }

    fun requestDelayedUnlock(targetId: String): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: return@synchronized false
        if (SelfControlLockType.DELAYED_UNLOCK !in existing.activeLocks) return@synchronized false
        val cfg = existing.delayedUnlockConfig ?: DelayedUnlockConfig()
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        val status = delayedUnlockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
        if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending ||
            status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
        ) {
            return@synchronized false
        }
        val boundedHours = cfg.delayHours.coerceIn(DelayedUnlockBounds.MIN_HOURS, DelayedUnlockBounds.MAX_HOURS)
        val updatedCfg = DelayedUnlockConfig(
            delayHours = boundedHours,
            requestedAtTrustedMs = if (isTrusted) nowTrusted else 0L,
            requestedAtElapsedMs = nowElapsed,
            accumulatedElapsedMs = 0L,
            isOfflineMonotonic = !isTrusted,
            readyWindowExpiresAtElapsedMs = 0L,
            readyWindowExpiresAtTrustedMs = 0L,
            requestId = java.util.UUID.randomUUID().toString()
        )
        nextRules[targetId] = existing.copy(delayedUnlockConfig = updatedCfg)
        persistRulesLocked(nextRules)
    }

    fun cancelDelayedUnlock(targetId: String) = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: return@synchronized
        val cfg = existing.delayedUnlockConfig ?: return@synchronized
        nextRules[targetId] = existing.copy(
            delayedUnlockConfig = DelayedUnlockConfig(
                delayHours = cfg.delayHours.coerceIn(DelayedUnlockBounds.MIN_HOURS, DelayedUnlockBounds.MAX_HOURS)
            )
        )
        persistRulesLocked(nextRules)
    }

    fun getDelayedUnlockStatus(targetId: String): DelayedUnlockEvaluator.DelayedUnlockStatus = synchronized(guard) {
        val rule = loadRulesLocked()[targetId] ?: return@synchronized DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
        if (SelfControlLockType.DELAYED_UNLOCK !in rule.activeLocks) {
            return@synchronized DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
        }
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        delayedUnlockEvaluator.evaluate(rule.delayedUnlockConfig, nowTrusted, isTrusted, nowElapsed)
    }

    fun consumeDelayedUnlockIfReady(targetId: String): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val existing = nextRules[targetId] ?: return@synchronized false
        if (SelfControlLockType.DELAYED_UNLOCK !in existing.activeLocks) return@synchronized false
        val cfg = existing.delayedUnlockConfig ?: return@synchronized false
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        val status = delayedUnlockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
        if (status !is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready) {
            return@synchronized false
        }
        nextRules[targetId] = existing.copy(
            delayedUnlockConfig = DelayedUnlockConfig(
                delayHours = cfg.delayHours.coerceIn(DelayedUnlockBounds.MIN_HOURS, DelayedUnlockBounds.MAX_HOURS)
            )
        )
        persistRulesLocked(nextRules)
    }

    fun purgeExpiredTimeLocks(): Boolean = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val nowTrusted = trustedTimeProvider()
        val isTrusted = isTrustedTimeProvider() && nowTrusted > 0L
        val nowElapsed = elapsedRealtimeProvider()
        var changed = false
        val iterator = nextRules.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            var rule = entry.value

            // Purge expired Time-Lock Vaults and checkpoint offline ones (throttled)
            if (SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks) {
                val cfg = rule.timeLockConfig
                if (cfg == null || !cfg.isConfigured) {
                    val nextLocks = rule.activeLocks - SelfControlLockType.TIME_LOCK_VAULT
                    rule = rule.copy(activeLocks = nextLocks, timeLockConfig = null)
                    changed = true
                } else {
                    val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
                    if (!status.isLocked) {
                        val nextLocks = rule.activeLocks - SelfControlLockType.TIME_LOCK_VAULT
                        rule = rule.copy(activeLocks = nextLocks, timeLockConfig = null)
                        changed = true
                    } else if (cfg.isOfflineMonotonic && cfg.startedAtElapsedMs > 0L) {
                        val updatedCfg = checkpointTimeLockConfig(cfg, nowElapsed, force = false)
                        if (updatedCfg != cfg) {
                            rule = rule.copy(timeLockConfig = updatedCfg)
                            changed = true
                        }
                    }
                }
            }

            // Delayed Unlock stays Ready persistently until consumed or cancelled; only clean malformed Idle configs and anchor offline timers
            if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
                val cfg = rule.delayedUnlockConfig
                if (cfg != null && cfg.isPending) {
                    val status = delayedUnlockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
                    if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle) {
                        rule = rule.copy(
                            delayedUnlockConfig = DelayedUnlockConfig(
                                delayHours = cfg.delayHours.coerceIn(
                                    DelayedUnlockBounds.MIN_HOURS,
                                    DelayedUnlockBounds.MAX_HOURS
                                )
                            )
                        )
                        changed = true
                    } else if (cfg.isOfflineMonotonic) {
                        val monotonicElapsed = if (cfg.requestedAtElapsedMs > 0L && nowElapsed >= cfg.requestedAtElapsedMs) {
                            safeAdd(
                                cfg.accumulatedElapsedMs.coerceAtLeast(0L),
                                nowElapsed - cfg.requestedAtElapsedMs
                            ).coerceAtLeast(0L)
                        } else {
                            cfg.accumulatedElapsedMs.coerceAtLeast(0L)
                        }
                        val updatedDelay = if (isTrusted && nowTrusted > 0L && nowTrusted > monotonicElapsed) {
                            cfg.copy(
                                requestedAtTrustedMs = (nowTrusted - monotonicElapsed).coerceAtLeast(1L),
                                requestedAtElapsedMs = if (nowElapsed > 0L) nowElapsed else cfg.requestedAtElapsedMs,
                                accumulatedElapsedMs = monotonicElapsed,
                                isOfflineMonotonic = false
                            )
                        } else if (cfg.requestedAtElapsedMs > 0L) {
                            checkpointDelayedConfig(cfg, nowElapsed, force = false)
                        } else {
                            cfg
                        }
                        if (updatedDelay != cfg) {
                            rule = rule.copy(delayedUnlockConfig = updatedDelay)
                            changed = true
                        }
                    }
                }
            }

            if (rule.activeLocks.isEmpty()) {
                iterator.remove()
            } else if (rule != entry.value) {
                entry.setValue(rule)
            }
        }
        if (changed) {
            persistRulesLocked(nextRules)
        } else {
            false
        }
    }

    fun checkpointOfflineTimers() = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val nowElapsed = elapsedRealtimeProvider()
        if (nowElapsed <= 0L) return@synchronized
        var changed = false
        for ((targetId, rule) in nextRules.toList()) {
            var updated = rule
            val tl = rule.timeLockConfig
            if (SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks &&
                tl != null && tl.isConfigured && tl.isOfflineMonotonic &&
                tl.startedAtElapsedMs > 0L
            ) {
                val updatedTl = checkpointTimeLockConfig(tl, nowElapsed, force = true)
                if (updatedTl != tl) {
                    updated = updated.copy(timeLockConfig = updatedTl)
                }
            }
            val dl = rule.delayedUnlockConfig
            if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks &&
                dl != null && dl.isPending && dl.isOfflineMonotonic &&
                dl.requestedAtElapsedMs > 0L
            ) {
                val updatedDl = checkpointDelayedConfig(dl, nowElapsed, force = true)
                if (updatedDl != dl) {
                    updated = updated.copy(delayedUnlockConfig = updatedDl)
                }
            }
            if (updated != rule) {
                nextRules[targetId] = updated
                changed = true
            }
        }
        if (changed) {
            persistRulesLocked(nextRules)
        }
    }

    fun reanchorOfflineTimersAfterBoot() = synchronized(guard) {
        val nextRules = loadRulesLocked().toMutableMap()
        val nowElapsed = elapsedRealtimeProvider()
        if (nowElapsed <= 0L) return@synchronized
        var changed = false
        for ((targetId, rule) in nextRules.toList()) {
            var updated = rule
            val tl = rule.timeLockConfig
            if (SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks &&
                tl != null && tl.isConfigured && tl.isOfflineMonotonic
            ) {
                val oldAnchor = tl.startedAtElapsedMs
                val nextTl = if (oldAnchor > 0L && nowElapsed > oldAnchor) {
                    val newAccum = safeAdd(
                        tl.accumulatedElapsedMs.coerceAtLeast(0L),
                        nowElapsed - oldAnchor
                    ).coerceAtMost(tl.durationMs)
                    tl.copy(startedAtElapsedMs = nowElapsed, accumulatedElapsedMs = newAccum)
                } else if (oldAnchor <= 0L || nowElapsed < oldAnchor) {
                    tl.copy(startedAtElapsedMs = nowElapsed)
                } else {
                    tl
                }
                if (nextTl != tl) {
                    updated = updated.copy(timeLockConfig = nextTl)
                }
            }
            val dl = rule.delayedUnlockConfig
            if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks &&
                dl != null && dl.isPending && dl.isOfflineMonotonic
            ) {
                val oldAnchor = dl.requestedAtElapsedMs
                val nextDl = if (oldAnchor > 0L && nowElapsed > oldAnchor) {
                    val newAccum = safeAdd(
                        dl.accumulatedElapsedMs.coerceAtLeast(0L),
                        nowElapsed - oldAnchor
                    ).coerceAtLeast(0L)
                    dl.copy(requestedAtElapsedMs = nowElapsed, accumulatedElapsedMs = newAccum)
                } else if (oldAnchor <= 0L || nowElapsed < oldAnchor) {
                    dl.copy(requestedAtElapsedMs = nowElapsed)
                } else {
                    dl
                }
                if (nextDl != dl) {
                    updated = updated.copy(delayedUnlockConfig = nextDl)
                }
            }
            if (updated != rule) {
                nextRules[targetId] = updated
                changed = true
            }
        }
        if (changed) {
            persistRulesLocked(nextRules)
        }
    }

    private fun isTimeLockActiveLocked(
        rule: TargetLockRule,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): Boolean {
        val cfg = rule.timeLockConfig ?: return false
        return SelfControlLockType.TIME_LOCK_VAULT in rule.activeLocks &&
            cfg.isConfigured &&
            timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed).isLocked
    }

    private fun checkpointTimeLockConfig(
        cfg: TimeLockVaultConfig,
        nowElapsed: Long,
        force: Boolean = false
    ): TimeLockVaultConfig {
        if (nowElapsed <= 0L) return cfg
        return if (nowElapsed > cfg.startedAtElapsedMs) {
            val delta = nowElapsed - cfg.startedAtElapsedMs
            if (!force && delta < OFFLINE_CHECKPOINT_INTERVAL_MS) return cfg
            val newAccum = safeAdd(cfg.accumulatedElapsedMs.coerceAtLeast(0L), delta)
                .coerceAtMost(cfg.durationMs)
            cfg.copy(startedAtElapsedMs = nowElapsed, accumulatedElapsedMs = newAccum)
        } else if (nowElapsed < cfg.startedAtElapsedMs) {
            cfg.copy(startedAtElapsedMs = nowElapsed)
        } else {
            cfg
        }
    }

    private fun checkpointDelayedConfig(
        cfg: DelayedUnlockConfig,
        nowElapsed: Long,
        force: Boolean = false
    ): DelayedUnlockConfig {
        if (nowElapsed <= 0L) return cfg
        return if (nowElapsed > cfg.requestedAtElapsedMs) {
            val delta = nowElapsed - cfg.requestedAtElapsedMs
            if (!force && delta < OFFLINE_CHECKPOINT_INTERVAL_MS) return cfg
            val newAccum = safeAdd(cfg.accumulatedElapsedMs.coerceAtLeast(0L), delta)
                .coerceAtLeast(0L)
            cfg.copy(requestedAtElapsedMs = nowElapsed, accumulatedElapsedMs = newAccum)
        } else if (nowElapsed < cfg.requestedAtElapsedMs) {
            cfg.copy(requestedAtElapsedMs = nowElapsed)
        } else {
            cfg
        }
    }

    private fun normalizeRule(
        incoming: TargetLockRule,
        existing: TargetLockRule?,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long
    ): TargetLockRule {
        val delayed = if (SelfControlLockType.DELAYED_UNLOCK in incoming.activeLocks) {
            val rawCfg = incoming.delayedUnlockConfig ?: existing?.delayedUnlockConfig ?: DelayedUnlockConfig()
            val boundedHours = rawCfg.delayHours.coerceIn(
                DelayedUnlockBounds.MIN_HOURS,
                DelayedUnlockBounds.MAX_HOURS
            )
            // Preserve active pending timer if the existing rule already has one running
            val existingCfg = existing?.delayedUnlockConfig
            if (existingCfg != null && existingCfg.isPending) {
                existingCfg
            } else {
                rawCfg.copy(delayHours = boundedHours)
            }
        } else {
            null
        }
        val timeLock = if (SelfControlLockType.TIME_LOCK_VAULT in incoming.activeLocks) {
            incoming.timeLockConfig ?: existing?.timeLockConfig
        } else {
            null
        }
        val willpower = if (SelfControlLockType.WILLPOWER_WINDOW in incoming.activeLocks) {
            incoming.customWillpowerConfig
        } else {
            null
        }
        return incoming.copy(
            timeLockConfig = timeLock,
            delayedUnlockConfig = delayed,
            customWillpowerConfig = willpower
        )
    }

    private fun loadRulesLocked(): MutableMap<String, TargetLockRule> {
        cachedRules?.let { return it }
        val rawJson = prefs.getString(KEY_OPTION_LOCKS_JSON, null)
        if (rawJson.isNullOrBlank()) {
            val restored = tryRestoreBackupLocked("Primary $KEY_OPTION_LOCKS_JSON missing or blank")
            if (restored != null) {
                Timber.tag(TAG).e("Primary OptionLockRegistry JSON missing/blank while valid backup exists; restored backup.")
                onTamperDetected("Primary $KEY_OPTION_LOCKS_JSON missing or blank; restored from backup")
                cachedRules = restored
                return restored
            }
            return mutableMapOf<String, TargetLockRule>().also { cachedRules = it }
        }
        val savedMac = prefs.getString(KEY_OPTION_LOCKS_HMAC, null)
        val verification = signer.verify(rawJson, savedMac)
        if (verification == LockPayloadSigner.VerificationResult.TAMPERED) {
            Timber.tag(TAG).e("OptionLockRegistry HMAC mismatch! Potential SharedPreferences tampering detected.")
            onTamperDetected("HMAC mismatch on $KEY_OPTION_LOCKS_JSON")
            val restored = tryRestoreBackupLocked("HMAC mismatch on primary")
            if (restored != null) {
                cachedRules = restored
                return restored
            }
        }
        val parsed = deserializeStrict(rawJson)
        if (parsed != null) {
            cachedRules = parsed
            return parsed
        }
        onTamperDetected("Corrupt JSON in $KEY_OPTION_LOCKS_JSON")
        val restored = tryRestoreBackupLocked("Corrupt JSON in primary")
        val resolved = restored ?: mutableMapOf()
        cachedRules = resolved
        return resolved
    }

    private fun tryRestoreBackupLocked(reason: String): MutableMap<String, TargetLockRule>? {
        val backupJson = prefs.getString(KEY_OPTION_LOCKS_JSON_BACKUP, null)
        if (backupJson.isNullOrBlank()) return null
        val backupMac = prefs.getString(KEY_OPTION_LOCKS_HMAC_BACKUP, null)
        if (signer.verify(backupJson, backupMac) != LockPayloadSigner.VerificationResult.VALID) {
            return null
        }
        val parsedBackup = deserializeStrict(backupJson) ?: return null
        Timber.tag(TAG).w("Restoring OptionLockRegistry from verified shadow backup (reason=%s)", reason)
        try {
            isSelfWriting = true
            prefs.edit()
                .putString(KEY_OPTION_LOCKS_JSON, backupJson)
                .putString(KEY_OPTION_LOCKS_HMAC, backupMac)
                .commit()
        } finally {
            isSelfWriting = false
        }
        return parsedBackup
    }

    private fun persistRulesLocked(rules: MutableMap<String, TargetLockRule>): Boolean {
        val json = serialize(rules)
        val mac = signer.sign(json)
        val editor = prefs.edit().putString(KEY_OPTION_LOCKS_JSON, json)
        if (mac != null) {
            editor.putString(KEY_OPTION_LOCKS_HMAC, mac)
            editor.putString(KEY_OPTION_LOCKS_JSON_BACKUP, json)
            editor.putString(KEY_OPTION_LOCKS_HMAC_BACKUP, mac)
        } else {
            editor.remove(KEY_OPTION_LOCKS_HMAC)
        }
        val committed = try {
            isSelfWriting = true
            editor.commit()
        } finally {
            isSelfWriting = false
        }
        if (committed) {
            cachedRules = rules
        } else {
            Timber.tag(TAG).e("Failed committing OptionLockRegistry SharedPreferences")
        }
        return committed
    }

    private fun serialize(rules: Map<String, TargetLockRule>): String {
        val root = JSONObject()
        for (targetId in rules.keys.sorted()) {
            val rule = rules[targetId] ?: continue
            if (!rule.isLocked) continue
            val obj = JSONObject()
            val locksArr = JSONArray()
            rule.activeLocks.sortedBy { it.ordinal }.forEach { locksArr.put(it.storageKey) }
            obj.put("locks", locksArr)
            obj.put("mode", rule.combinationMode.storageKey)
            rule.timeLockConfig?.let { tl ->
                obj.put("timeLock", JSONObject().apply {
                    put("unlockAtTrustedMs", tl.unlockAtTrustedMs)
                    put("startedAtElapsedMs", tl.startedAtElapsedMs)
                    put("durationMs", tl.durationMs)
                    put("isOfflineMonotonic", tl.isOfflineMonotonic)
                    put("accumulatedElapsedMs", tl.accumulatedElapsedMs)
                })
            }
            rule.delayedUnlockConfig?.let { dl ->
                obj.put("delayedUnlock", JSONObject().apply {
                    put("delayHours", dl.delayHours)
                    put("requestedAtTrustedMs", dl.requestedAtTrustedMs)
                    put("requestedAtElapsedMs", dl.requestedAtElapsedMs)
                    put("accumulatedElapsedMs", dl.accumulatedElapsedMs)
                    put("isOfflineMonotonic", dl.isOfflineMonotonic)
                    put("readyWindowExpiresAtElapsedMs", dl.readyWindowExpiresAtElapsedMs)
                    put("readyWindowExpiresAtTrustedMs", dl.readyWindowExpiresAtTrustedMs)
                    if (dl.requestId.isNotBlank()) put("requestId", dl.requestId)
                })
            }
            rule.customWillpowerConfig?.let { wp ->
                obj.put("willpower", JSONObject().apply {
                    val daysArr = JSONArray()
                    wp.allowedDays.sorted().forEach { daysArr.put(it) }
                    put("days", daysArr)
                    put("startMin", wp.startMinuteOfDay)
                    put("endMin", wp.endMinuteOfDay)
                })
            }
            root.put(targetId, obj)
        }
        return root.toString()
    }

    private fun deserializeStrict(rawJson: String): MutableMap<String, TargetLockRule>? {
        val result = mutableMapOf<String, TargetLockRule>()
        return try {
            val root = JSONObject(rawJson)
            val keys = root.keys()
            while (keys.hasNext()) {
                val targetId = keys.next()
                val obj = root.optJSONObject(targetId) ?: continue
                val locksArr = obj.optJSONArray("locks") ?: continue
                val locks = mutableSetOf<SelfControlLockType>()
                for (i in 0 until locksArr.length()) {
                    SelfControlLockType.fromKey(locksArr.optString(i))?.let { locks.add(it) }
                }
                if (locks.isEmpty()) continue
                val mode = LockCombinationMode.fromKey(obj.optString("mode", ""))
                val timeLock = obj.optJSONObject("timeLock")?.let { tl ->
                    TimeLockVaultConfig(
                        unlockAtTrustedMs = tl.optLong("unlockAtTrustedMs", 0L),
                        startedAtElapsedMs = tl.optLong("startedAtElapsedMs", 0L),
                        durationMs = tl.optLong("durationMs", 0L),
                        isOfflineMonotonic = tl.optBoolean("isOfflineMonotonic", false),
                        accumulatedElapsedMs = tl.optLong("accumulatedElapsedMs", 0L)
                    )
                }
                val delayedUnlock = obj.optJSONObject("delayedUnlock")?.let { dl ->
                    DelayedUnlockConfig(
                        delayHours = dl.optInt("delayHours", DelayedUnlockBounds.DEFAULT_HOURS)
                            .coerceIn(DelayedUnlockBounds.MIN_HOURS, DelayedUnlockBounds.MAX_HOURS),
                        requestedAtTrustedMs = dl.optLong("requestedAtTrustedMs", 0L),
                        requestedAtElapsedMs = dl.optLong("requestedAtElapsedMs", 0L),
                        accumulatedElapsedMs = dl.optLong("accumulatedElapsedMs", 0L),
                        isOfflineMonotonic = dl.optBoolean("isOfflineMonotonic", false),
                        readyWindowExpiresAtElapsedMs = dl.optLong("readyWindowExpiresAtElapsedMs", 0L),
                        readyWindowExpiresAtTrustedMs = dl.optLong("readyWindowExpiresAtTrustedMs", 0L),
                        requestId = dl.optString("requestId", "")
                    )
                }
                val willpower = obj.optJSONObject("willpower")?.let { wp ->
                    val daysArr = wp.optJSONArray("days")
                    val days = mutableSetOf<Int>()
                    if (daysArr != null) {
                        for (i in 0 until daysArr.length()) {
                            val d = daysArr.optInt(i, -1)
                            if (d in WillpowerWindowConfig.ALL_DAYS) days.add(d)
                        }
                    }
                    WillpowerWindowConfig(
                        allowedDays = days.ifEmpty { WillpowerWindowConfig.ALL_DAYS },
                        startMinuteOfDay = wp.optInt("startMin", 12 * 60).coerceIn(0, 23 * 60 + 59),
                        endMinuteOfDay = wp.optInt("endMin", 13 * 60).coerceIn(0, 23 * 60 + 59)
                    )
                }
                result[targetId] = TargetLockRule(
                    activeLocks = locks,
                    combinationMode = mode,
                    timeLockConfig = timeLock,
                    delayedUnlockConfig = delayedUnlock,
                    customWillpowerConfig = willpower
                )
            }
            result
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed deserializing OptionLockRegistry JSON")
            null
        }
    }

    companion object {
        private const val TAG = "OptionLockRegistry"
        private const val OFFLINE_CHECKPOINT_INTERVAL_MS = 60_000L
        internal const val KEY_OPTION_LOCKS_JSON = "option_locks_v3_json"
        internal const val KEY_OPTION_LOCKS_HMAC = "option_locks_v3_hmac"
        internal const val KEY_OPTION_LOCKS_JSON_BACKUP = "option_locks_v3_json_backup"
        internal const val KEY_OPTION_LOCKS_HMAC_BACKUP = "option_locks_v3_hmac_backup"
    }
}
