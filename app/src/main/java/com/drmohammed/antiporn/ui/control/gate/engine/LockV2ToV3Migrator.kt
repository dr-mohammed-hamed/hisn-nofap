package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.SharedPreferences
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.TimeLockVaultConfig
import timber.log.Timber

/**
 * One-shot migrator moving existing v2 global [SelfControlLockStore.KEY_ACTIVE_LOCKS] rules
 * into v3 per-target [OptionLockRegistry] without losing any credential or active Time-Lock Vault.
 */
internal object LockV2ToV3Migrator {
    private const val TAG = "LockV2ToV3Migrator"
    internal const val KEY_MIGRATED_V3 = "migrated_v3"
    internal const val KEY_V3_AUTHORITATIVE = "v3_rules_authoritative"

    val MIGRATED_TARGET_IDS: List<String> = LockTargetIds.ALL_PAGES + listOf(
        LockTargetIds.CURFEW_EARLY_UNLOCK,
        LockTargetIds.FORTRESS_EARLY_UNLOCK,
        LockTargetIds.APP_NEW_INSTALLS
    )

    fun migrateIfNeeded(
        prefs: SharedPreferences,
        registry: OptionLockRegistry,
        v2ActiveLocksProvider: () -> Set<SelfControlLockType>,
        v2CombinationModeProvider: () -> LockCombinationMode,
        v2TimeLockConfigProvider: () -> TimeLockVaultConfig
    ): Boolean {
        if (prefs.getBoolean(KEY_MIGRATED_V3, false)) {
            return false
        }
        val activeV2 = v2ActiveLocksProvider()
        if (activeV2.isNotEmpty()) {
            val mode = v2CombinationModeProvider()
            val timeLock = if (SelfControlLockType.TIME_LOCK_VAULT in activeV2) {
                v2TimeLockConfigProvider().takeIf { it.isConfigured }
            } else {
                null
            }
            val rule = TargetLockRule(
                activeLocks = activeV2,
                combinationMode = mode,
                timeLockConfig = timeLock
            )
            val committed = registry.putAllRulesUnchecked(MIGRATED_TARGET_IDS.associateWith { rule })
            if (!committed) {
                Timber.tag(TAG).e("Failed persisting migrated v3 rules; keeping migration pending")
                return false
            }
            prefs.edit()
                .putBoolean(KEY_MIGRATED_V3, true)
                .putBoolean(KEY_V3_AUTHORITATIVE, true)
                .commit()
            Timber.tag(TAG).i(
                "Migrated v2 global lock (%d types, mode=%s) to %d v3 targets",
                activeV2.size,
                mode.storageKey,
                MIGRATED_TARGET_IDS.size
            )
        } else {
            prefs.edit()
                .putBoolean(KEY_MIGRATED_V3, true)
                .putBoolean(KEY_V3_AUTHORITATIVE, true)
                .commit()
            Timber.tag(TAG).i("No active v2 locks to migrate; marked migrated_v3=true and v3_rules_authoritative=true")
        }
        return true
    }
}
