package com.drmohammed.antiporn.ui.control.gate.ui

import androidx.annotation.StringRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.control.gate.model.LockScope
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType

/**
 * User-facing behavioral classification for any [LockTargetIds] entry.
 * Pure UI layer — NEVER alters wire/storage target IDs.
 */
enum class LockTargetBehavior(
    @StringRes val configurePromptRes: Int,
    @StringRes val guardianPromptRes: Int
) {
    /** Locking entry into an entire page (all `page:*` targets). */
    PAGE_ENTRY(
        configurePromptRes = R.string.lock_sheet_prompt_page_entry,
        guardianPromptRes = R.string.guardian_lock_picker_prompt_page_entry
    ),

    /** Locking weakening/disabling of a policy option, fortress, group, or per-app rule. */
    POLICY_WEAKENING(
        configurePromptRes = R.string.lock_sheet_prompt_policy_weakening,
        guardianPromptRes = R.string.guardian_lock_picker_prompt_policy_weakening
    ),

    /** Locking early breakout from an active Fortress or Curfew mode. */
    EARLY_UNLOCK_ACTION(
        configurePromptRes = R.string.lock_sheet_prompt_early_unlock,
        guardianPromptRes = R.string.guardian_lock_picker_prompt_early_unlock
    ),

    /** Locking approval of newly installed apps and weakening of the new-install freeze rule. */
    APPROVAL_ACTION(
        configurePromptRes = R.string.lock_sheet_prompt_new_installs,
        guardianPromptRes = R.string.guardian_lock_picker_prompt_new_installs
    )
}

/**
 * Single source of truth for outcome-first lock ordering and sentence copy inside
 * [OptionLockConfigBottomSheet]. Reordering or renaming any lock is a 1-place edit here.
 */
object LockTargetSemantics {

    /**
     * Exact display order for standard unlock-condition rows inside the grouped card:
     * QR -> Guardian Approval (if supervised) -> NFC (if hardware supported) ->
     * Secret Code -> Delayed Unlock -> Willpower Window -> Motivational Paragraph -> Charger.
     *
     * `TIME_LOCK_VAULT` is intentionally excluded here and rendered in its own
     * visually separated strict-lock card below the grouped list.
     */
    val STANDARD_LOCK_ORDER: List<SelfControlLockType> = listOf(
        SelfControlLockType.QR_CODE,
        SelfControlLockType.GUARDIAN_APPROVAL,
        SelfControlLockType.NFC_TAG,
        SelfControlLockType.RANDOM_SECRET_CODE,
        SelfControlLockType.DELAYED_UNLOCK,
        SelfControlLockType.WILLPOWER_WINDOW,
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH,
        SelfControlLockType.CHARGER
    )

    fun resolveBehavior(targetId: String): LockTargetBehavior = when {
        LockTargetIds.scopeOf(targetId) == LockScope.PAGE -> LockTargetBehavior.PAGE_ENTRY
        targetId == LockTargetIds.FORTRESS_EARLY_UNLOCK ||
            targetId == LockTargetIds.CURFEW_EARLY_UNLOCK -> LockTargetBehavior.EARLY_UNLOCK_ACTION
        targetId == LockTargetIds.APP_NEW_INSTALLS -> LockTargetBehavior.APPROVAL_ACTION
        else -> LockTargetBehavior.POLICY_WEAKENING
    }

    @StringRes
    fun outcomeLabelRes(type: SelfControlLockType): Int = when (type) {
        SelfControlLockType.QR_CODE -> R.string.lock_outcome_qr
        SelfControlLockType.GUARDIAN_APPROVAL -> R.string.lock_outcome_guardian
        SelfControlLockType.NFC_TAG -> R.string.lock_outcome_nfc
        SelfControlLockType.RANDOM_SECRET_CODE -> R.string.lock_outcome_secret_code
        SelfControlLockType.DELAYED_UNLOCK -> R.string.lock_outcome_delayed
        SelfControlLockType.WILLPOWER_WINDOW -> R.string.lock_outcome_willpower
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> R.string.lock_outcome_paragraph
        SelfControlLockType.CHARGER -> R.string.lock_outcome_charger
        SelfControlLockType.TIME_LOCK_VAULT -> R.string.lock_outcome_timelock_title
    }
}
