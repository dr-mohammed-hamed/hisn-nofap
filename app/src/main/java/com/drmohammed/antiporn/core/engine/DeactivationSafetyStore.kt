package com.drmohammed.antiporn.core.engine

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Local SharedPreferences store for the user's Device Owner deactivation delay tier
 * and any pending downward ratchet reduction.
 * Always invoke on Dispatchers.IO.
 */
class DeactivationSafetyStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSnapshot(nowMs: Long): DeactivationSafetyConfigSnapshot {
        val savedTier = DeactivationDelayTier.fromKey(prefs.getString(KEY_ACTIVE_TIER, null))
        val pendingKey = prefs.getString(KEY_PENDING_REDUCTION_TIER, null)
        val pendingTier = pendingKey?.let { DeactivationDelayTier.fromKey(it) }
        val pendingAt = prefs.getLong(KEY_PENDING_REDUCTION_AT, 0L).takeIf { it > 0L }

        val resolved = DeactivationSafetyPolicy.resolveConfig(
            savedTier = savedTier,
            pendingReductionTier = pendingTier,
            pendingReductionAt = pendingAt,
            nowMs = nowMs
        )

        if (pendingTier != null && resolved.pendingReductionTier == null) {
            prefs.edit {
                putString(KEY_ACTIVE_TIER, resolved.effectiveTier.storageKey)
                remove(KEY_PENDING_REDUCTION_TIER)
                remove(KEY_PENDING_REDUCTION_AT)
            }
        }
        return resolved
    }

    fun requestTierChange(targetTier: DeactivationDelayTier, nowMs: Long): TierChangeDecision {
        val current = getSnapshot(nowMs)
        val decision = DeactivationSafetyPolicy.evaluateTierChange(
            currentTier = current.effectiveTier,
            targetTier = targetTier,
            nowMs = nowMs
        )
        when (decision) {
            is TierChangeDecision.AppliedImmediately -> {
                prefs.edit {
                    putString(KEY_ACTIVE_TIER, decision.newTier.storageKey)
                    remove(KEY_PENDING_REDUCTION_TIER)
                    remove(KEY_PENDING_REDUCTION_AT)
                }
            }
            is TierChangeDecision.ScheduledReduction -> {
                prefs.edit {
                    putString(KEY_PENDING_REDUCTION_TIER, decision.targetTier.storageKey)
                    putLong(KEY_PENDING_REDUCTION_AT, decision.effectiveAt)
                }
            }
            is TierChangeDecision.Unchanged -> {
                if (current.pendingReductionTier != null) {
                    prefs.edit {
                        remove(KEY_PENDING_REDUCTION_TIER)
                        remove(KEY_PENDING_REDUCTION_AT)
                    }
                }
            }
        }
        return decision
    }

    fun cancelPendingReduction() {
        prefs.edit {
            remove(KEY_PENDING_REDUCTION_TIER)
            remove(KEY_PENDING_REDUCTION_AT)
        }
    }

    fun clearAllSync() {
        prefs.edit(commit = true) { clear() }
    }

    companion object {
        const val PREFS_NAME = "hisn_deactivation_safety_prefs"
        private const val KEY_ACTIVE_TIER = "active_tier"
        private const val KEY_PENDING_REDUCTION_TIER = "pending_reduction_tier"
        private const val KEY_PENDING_REDUCTION_AT = "pending_reduction_at"
    }
}
