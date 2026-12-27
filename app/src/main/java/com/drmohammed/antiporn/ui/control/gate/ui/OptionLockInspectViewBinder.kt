package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetOptionLockConfigBinding
import com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.engine.TimeLockVaultEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.LockCombinationMode
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.model.TargetLockRule
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.google.android.material.color.MaterialColors
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Renders the read-only inspect mode section of [OptionLockConfigBottomSheet].
 */
internal class OptionLockInspectViewBinder(
    private val lockStore: SelfControlLockStore,
    private val timeLockEvaluator: TimeLockVaultEvaluator
) {
    private val guardianApprovalEvaluator = GuardianApprovalEvaluator()

    data class InspectActionState(
        val pendingEmergencyType: SelfControlLockType? = null,
        val hasReadyGuardianGrant: Boolean = false
    )

    fun render(
        context: Context,
        binding: BottomSheetOptionLockConfigBinding,
        targetId: String,
        rule: TargetLockRule,
        hasActiveTimeLock: Boolean,
        isGuardianControlled: Boolean = false,
        policy: DevicePolicyBundle? = null
    ): InspectActionState {
        val effectivePolicy = policy ?: runCatching {
            PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
        }.getOrNull()
        binding.pillInspectStatus.bindForTarget(targetId, lockStore, policy = effectivePolicy)
        binding.tvInspectModeSummary.text = context.getString(
            if (rule.combinationMode == LockCombinationMode.ANY_ONE) {
                R.string.lock_sheet_inspect_mode_or
            } else {
                R.string.lock_sheet_inspect_mode_and
            }
        )

        binding.layoutInspectActiveItems.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context.applicationContext ?: context)
        val isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L
        val nowElapsed = SystemClock.elapsedRealtime()

        rule.activeLocks.sortedBy { it.ordinal }.forEach { type ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            val icon = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams((20 * dp).toInt(), (20 * dp).toInt())
                setImageResource(LockTargetLabelResolver.resolveLockTypeIconRes(type))
                val tint = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tint))
            }
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (10 * dp).toInt()
                }
            }
            val tvTitle = TextView(context).apply {
                text = LockTargetLabelResolver.resolveLockTypeName(context, type)
                TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
            col.addView(tvTitle)

            val detail = resolveInspectDetailForLock(
                context = context,
                targetId = targetId,
                type = type,
                rule = rule,
                nowTrusted = nowTrusted,
                isTrusted = isTrusted,
                nowElapsed = nowElapsed,
                policy = effectivePolicy
            )
            if (detail != null) {
                val tvDetail = TextView(context).apply {
                    text = detail
                    TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Caption)
                    setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                    fontFeatureSettings = "tnum"
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                }
                col.addView(tvDetail)
            }
            row.addView(icon)
            row.addView(col)
            binding.layoutInspectActiveItems.addView(row)
        }

        val delayStatus = if (SelfControlLockType.DELAYED_UNLOCK in rule.activeLocks) {
            lockStore.getDelayedUnlockStatus(targetId)
        } else {
            DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
        }

        val isGuardianLocked = isGuardianControlled ||
            (effectivePolicy?.isEffectivelySupervised == true &&
                (SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks ||
                    effectivePolicy.guardianLockModeFor(targetId) != null))

        val pendingEmergencyType = rule.activeLocks
            .sortedBy { it.ordinal }
            .firstOrNull { it.supportsEmergencyDelay && lockStore.isEmergencyRecoveryRequested(it) }

        val hasReadyGuardianGrant = if (
            SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks ||
            (effectivePolicy?.isEffectivelySupervised == true && effectivePolicy.guardianLockModeFor(targetId) != null)
        ) {
            guardianApprovalEvaluator.evaluate(
                guardianMode = effectivePolicy?.guardianLockModeFor(targetId),
                hasLocalGuardianApprovalLock = SelfControlLockType.GUARDIAN_APPROVAL in rule.activeLocks,
                state = lockStore.guardianApprovalGrantStore?.getState(targetId),
                isSupervised = effectivePolicy?.isEffectivelySupervised == true,
                nowTrustedMs = nowTrusted,
                isTrusted = isTrusted,
                nowElapsedMs = nowElapsed
            ) is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready
        } else {
            false
        }

        binding.cardInspectTimeLockNote.isVisible = hasActiveTimeLock
        binding.btnInspectExtendTimeLock.isVisible = hasActiveTimeLock
        binding.btnInspectCancelEmergency.isVisible = pendingEmergencyType != null
        binding.btnInspectRevokeGuardianGrant.isVisible = hasReadyGuardianGrant
        binding.btnInspectCancelDelay.isVisible =
            delayStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending ||
            delayStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
        binding.btnInspectStartDelay.isVisible = delayStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle
        binding.btnInspectManageOrRemove.isVisible = !isGuardianLocked
        binding.btnInspectManageOrRemove.setText(
            if (hasActiveTimeLock && !isGuardianLocked) {
                R.string.lock_inspect_strengthen_only
            } else {
                R.string.lock_sheet_btn_manage_or_remove
            }
        )
        return InspectActionState(
            pendingEmergencyType = pendingEmergencyType,
            hasReadyGuardianGrant = hasReadyGuardianGrant
        )
    }

    private fun resolveInspectDetailForLock(
        context: Context,
        targetId: String,
        type: SelfControlLockType,
        rule: TargetLockRule,
        nowTrusted: Long,
        isTrusted: Boolean,
        nowElapsed: Long,
        policy: DevicePolicyBundle?
    ): String? {
        if (type.supportsEmergencyDelay && lockStore.isEmergencyRecoveryRequested(type)) {
            val rem = lockStore.getEmergencyRecoveryRemainingMs(type)
            return if (rem <= 0L) {
                context.getString(R.string.lock_vault_live_timers_emergency_ready)
            } else {
                context.getString(
                    R.string.lock_sheet_inspect_emergency_pending,
                    LockTargetLabelResolver.resolveLockTypeName(context, type),
                    LockTargetLabelResolver.formatUnlockEta(context, rem),
                    LockTargetLabelResolver.formatReadableDuration(context, rem)
                )
            }
        }
        return when (type) {
            SelfControlLockType.TIME_LOCK_VAULT -> {
                val cfg = rule.timeLockConfig ?: return null
                val status = timeLockEvaluator.evaluate(cfg, nowTrusted, isTrusted, nowElapsed)
                if (status.isLocked) {
                    context.getString(
                        R.string.lock_sheet_inspect_timelock_eta,
                        LockTargetLabelResolver.formatUnlockEta(context, status.remainingMs),
                        LockTargetLabelResolver.formatReadableDuration(context, status.remainingMs)
                    )
                } else {
                    null
                }
            }
            SelfControlLockType.DELAYED_UNLOCK -> {
                when (val s = lockStore.getDelayedUnlockStatus(targetId)) {
                    is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> context.getString(
                        R.string.lock_sheet_inspect_delay_idle,
                        LockTargetLabelResolver.formatReadableDuration(context, TimeUnit.HOURS.toMillis(s.delayHours.toLong()))
                    )
                    is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> context.getString(
                        R.string.lock_sheet_inspect_delay_pending_eta,
                        LockTargetLabelResolver.formatUnlockEta(context, s.remainingMs),
                        LockTargetLabelResolver.formatReadableDuration(context, s.remainingMs)
                    )
                    is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> context.getString(
                        R.string.lock_inspect_delay_ready_persistent
                    )
                    DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> null
                }
            }
            SelfControlLockType.WILLPOWER_WINDOW -> {
                val wp = rule.customWillpowerConfig ?: lockStore.getWillpowerWindowConfig()
                formatWillpowerSummary(context, wp)
            }
            SelfControlLockType.GUARDIAN_APPROVAL -> {
                val status = guardianApprovalEvaluator.evaluate(
                    guardianMode = policy?.guardianLockModeFor(targetId),
                    hasLocalGuardianApprovalLock = true,
                    state = lockStore.guardianApprovalGrantStore?.getState(targetId),
                    isSupervised = policy?.isEffectivelySupervised == true,
                    nowTrustedMs = nowTrusted,
                    isTrusted = isTrusted,
                    nowElapsedMs = nowElapsed
                )
                when (status) {
                    GuardianApprovalEvaluator.GuardianApprovalStatus.HardLocked ->
                        context.getString(R.string.lock_pill_guardian_hard_locked)
                    is GuardianApprovalEvaluator.GuardianApprovalStatus.Pending ->
                        context.getString(R.string.lock_pill_guardian_pending)
                    is GuardianApprovalEvaluator.GuardianApprovalStatus.Ready ->
                        context.getString(R.string.lock_banner_guardian_ready)
                    else -> context.getString(R.string.lock_guardian_controlled_hint)
                }
            }
            else -> null
        }
    }

    companion object {
        fun formatWillpowerSummary(context: Context, cfg: WillpowerWindowConfig): String {
            val start = String.format(Locale.US, "%02d:%02d", cfg.startMinuteOfDay / 60, cfg.startMinuteOfDay % 60)
            val end = String.format(Locale.US, "%02d:%02d", cfg.endMinuteOfDay / 60, cfg.endMinuteOfDay % 60)
            val daysCount = cfg.allowedDays.size
            val daysLabel = context.resources.getQuantityString(R.plurals.lock_willpower_days_fmt, daysCount, daysCount)
            return context.getString(R.string.lock_vault_willpower_summary_fmt, daysLabel, start, end)
        }
    }
}
