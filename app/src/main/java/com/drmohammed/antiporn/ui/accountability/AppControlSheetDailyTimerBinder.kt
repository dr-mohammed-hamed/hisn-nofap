package com.drmohammed.antiporn.ui.accountability

import android.text.InputType
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors

/**
 * Binds and gates Daily Timer, Continuous Session Limit, and Session Cooldown UI
 * inside [AppControlBottomSheet].
 */
internal class AppControlSheetDailyTimerBinder(
    private val viewModel: RemoteAppManagerViewModel,
    private val lockStore: SelfControlLockStore,
    private val optionLockHelper: SelfControlOptionLockHelper,
    private val lockCoordinator: AppControlSheetLockCoordinator,
    private val targetPackageName: String,
    private val fragmentManager: FragmentManager,
    private val bindingProvider: () -> BottomSheetAppControlBinding?,
    private val onInstantSaveResult: (LocalInstantSaveOutcome) -> Unit,
    private val onExitRequested: () -> Unit
) {
    fun setupStaticChipLabels(b: BottomSheetAppControlBinding) {
        val ctx = b.root.context
        b.chipTimer15m.text = ctx.getString(R.string.app_timer_chip_minutes, 15)
        b.chipTimer30m.text = ctx.getString(R.string.app_timer_chip_minutes, 30)
        b.chipTimer45m.text = ctx.getString(R.string.app_timer_chip_minutes, 45)
        b.chipTimer60m.text = ctx.getString(R.string.app_timer_chip_minutes, 60)
        b.chipSession10m.text = ctx.getString(R.string.app_timer_chip_minutes, 10)
        b.chipSession15m.text = ctx.getString(R.string.app_timer_chip_minutes, 15)
        b.chipSession20m.text = ctx.getString(R.string.app_timer_chip_minutes, 20)
        b.chipSession30m.text = ctx.getString(R.string.app_timer_chip_minutes, 30)
    }

    fun setupChipClickListeners(b: BottomSheetAppControlBinding) {
        b.chipTimerUnlimited.setOnClickListener { applyDailyLimitWithLockCheck(null) }
        b.chipTimer15m.setOnClickListener { applyDailyLimitWithLockCheck(15) }
        b.chipTimer30m.setOnClickListener { applyDailyLimitWithLockCheck(30) }
        b.chipTimer45m.setOnClickListener { applyDailyLimitWithLockCheck(45) }
        b.chipTimer60m.setOnClickListener { applyDailyLimitWithLockCheck(60) }
        b.chipTimerCustom.setOnClickListener { showCustomLimitDialog() }
        b.chipSessionOff.setOnClickListener { applyMaxSessionWithLockCheck(null) }
        b.chipSession10m.setOnClickListener { applyMaxSessionWithLockCheck(10) }
        b.chipSession15m.setOnClickListener { applyMaxSessionWithLockCheck(15) }
        b.chipSession20m.setOnClickListener { applyMaxSessionWithLockCheck(20) }
        b.chipSession30m.setOnClickListener { applyMaxSessionWithLockCheck(30) }
        b.tvAppCooldownQuickLink.setOnClickListener { showSessionCooldownDialog() }
    }

    fun bindDailyTimer(
        b: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val ctx = b.root.context
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val lockedAll = overview.isDailyLimitLockedByGuardian
        val floor = overview.guardianFloorLimitMinutes

        when {
            lockedAll -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = ctx.getString(R.string.app_timer_locked_by_guardian)
            }
            floor != null -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = ctx.getString(R.string.app_timer_monotonic_floor_hint, floor)
            }
            else -> b.tvSheetTimerPolicyHint.visibility = View.GONE
        }

        b.tvSheetDailyUsageStats.text = AppOverviewFormatter.formatUsageStatsLine(ctx, overview)
        val limit = overview.dailyLimitMinutes
        if (limit != null && limit > 0) {
            b.progressDailyUsage.visibility = View.VISIBLE
            val limitSec = limit * 60
            val pct = ((overview.dailyUsedSeconds.toFloat() / limitSec.toFloat()) * 100f)
                .toInt().coerceIn(0, 100)
            b.progressDailyUsage.setProgressCompat(pct, true)
            val indicatorColor = when {
                overview.isDailyTimerExhausted -> ContextCompat.getColor(ctx, R.color.status_red)
                pct >= 80 -> ContextCompat.getColor(ctx, R.color.shield_amber_calm)
                else -> MaterialColors.getColor(b.root, androidx.appcompat.R.attr.colorPrimary)
            }
            b.progressDailyUsage.setIndicatorColor(indicatorColor)
        } else {
            b.progressDailyUsage.visibility = View.GONE
        }

        val chipsToPresets = listOf(
            b.chipTimerUnlimited to null,
            b.chipTimer15m to 15,
            b.chipTimer30m to 30,
            b.chipTimer45m to 45,
            b.chipTimer60m to 60
        )
        for ((chip, mins) in chipsToPresets) {
            val allowedByFloor = floor == null || (mins != null && mins <= floor)
            applyChipAvailability(chip, enabled = isEditable && !lockedAll && allowedByFloor)
            chip.isChecked = (limit == mins)
        }

        applyChipAvailability(b.chipTimerCustom, enabled = isEditable && !lockedAll)
        val isCustom = limit != null && limit !in AppTimerConfig.QUICK_PRESET_MINUTES
        b.chipTimerCustom.isChecked = isCustom
        b.chipTimerCustom.text = if (isCustom) {
            ctx.getString(R.string.app_timer_chip_minutes, limit)
        } else {
            ctx.getString(R.string.app_timer_chip_custom)
        }

        val sessionLimit = state.maxSessionMinutes[overview.packageName]
        val sessionFloor = if (state.isLocalMode) {
            RemoteAppManagerStateReducer.resolveGuardianSessionCap(state.currentPolicy, overview.packageName)
        } else {
            null
        }
        val sessionPresets = listOf(
            b.chipSessionOff to null,
            b.chipSession10m to 10,
            b.chipSession15m to 15,
            b.chipSession20m to 20,
            b.chipSession30m to 30
        )
        for ((chip, mins) in sessionPresets) {
            val allowedBySessionFloor = sessionFloor == null || (mins != null && mins <= sessionFloor)
            applyChipAvailability(chip, enabled = isEditable && !lockedAll && allowedBySessionFloor)
            chip.isChecked = (sessionLimit == mins)
        }

        val showCooldownLink = sessionLimit != null && sessionLimit > 0
        b.tvAppCooldownQuickLink.isVisible = showCooldownLink
        if (showCooldownLink) {
            b.tvAppCooldownQuickLink.text = ctx.getString(
                R.string.app_control_cooldown_quick_link,
                state.sessionCooldownMinutes
            )
            val canEditCooldown = isEditable && !lockedAll
            b.tvAppCooldownQuickLink.isEnabled = canEditCooldown
            b.tvAppCooldownQuickLink.alpha = if (canEditCooldown) 1.0f else 0.45f
        }

        b.tvDailyTimerRowSummary.text = when {
            limit != null && sessionLimit != null -> ctx.getString(R.string.app_sheet_time_summary_both, limit, sessionLimit)
            limit != null -> ctx.getString(R.string.app_sheet_time_summary_daily, limit)
            sessionLimit != null -> ctx.getString(R.string.app_sheet_time_summary_session, sessionLimit)
            else -> ctx.getString(R.string.app_sheet_row_time_none)
        }
    }

    fun resyncDailyTimerUi() {
        val b = bindingProvider() ?: return
        val latestState = viewModel.uiState.value
        latestState.allOverviews
            .firstOrNull { it.packageName == targetPackageName }
            ?.let { bindDailyTimer(b, it, latestState) }
        b.root.postInvalidate()
    }

    fun applyDailyLimitWithLockCheck(mins: Int?) {
        val state = viewModel.uiState.value
        val initialLimit = state.initialAppTimersMinutes[targetPackageName]
        val isWeakening = state.isLocalMode && initialLimit != null && (mins == null || mins > initialLimit)
        val isStrengthening = state.isLocalMode && !isWeakening && mins != null && (initialLimit == null || mins < initialLimit)
        val targetId = LockTargetIds.appDailyTimer(targetPackageName)
        val apply = {
            if (state.isLocalMode) {
                viewModel.commitLocalDailyLimitMinutes(targetPackageName, mins, onInstantSaveResult)
            } else {
                viewModel.setDailyLimitMinutes(targetPackageName, mins)
            }
        }
        val lockedDailyTargets = if (isWeakening) {
            linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                .filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }
                .toSet()
        } else {
            emptySet()
        }
        if (lockedDailyTargets.isNotEmpty()) {
            resyncDailyTimerUi()
            lockCoordinator.setPendingWeakeningDaily(mins)
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = lockedDailyTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_daily_$targetPackageName",
                onDenied = {
                    lockCoordinator.clearPendingWeakeningDaily()
                    resyncDailyTimerUi()
                },
                onExitRequested = {
                    lockCoordinator.clearPendingWeakeningDaily()
                    onExitRequested()
                }
            ) {
                lockCoordinator.clearPendingWeakeningDaily()
                apply()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            lockCoordinator.pendingDailyMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_daily_$targetPackageName",
                onDenied = {
                    lockCoordinator.pendingDailyMinutes = null
                    resyncDailyTimerUi()
                },
                onAllowed = {
                    lockCoordinator.pendingDailyMinutes = null
                    apply()
                }
            )
        } else {
            apply()
        }
    }

    fun applyMaxSessionWithLockCheck(mins: Int?) {
        val state = viewModel.uiState.value
        val initialSession = state.initialMaxSessionMinutes[targetPackageName]
        val isWeakening = state.isLocalMode && initialSession != null && (mins == null || mins > initialSession)
        val isStrengthening = state.isLocalMode && !isWeakening && mins != null && (initialSession == null || mins < initialSession)
        val targetId = LockTargetIds.appSessionLimit(targetPackageName)
        val apply = {
            if (state.isLocalMode) {
                viewModel.commitLocalMaxSessionMinutes(targetPackageName, mins, onInstantSaveResult)
            } else {
                viewModel.setMaxSessionMinutes(targetPackageName, mins)
            }
        }
        val lockedSessionTargets = if (isWeakening) {
            linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                .filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }
                .toSet()
        } else {
            emptySet()
        }
        if (lockedSessionTargets.isNotEmpty()) {
            resyncDailyTimerUi()
            lockCoordinator.setPendingWeakeningSession(mins)
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = lockedSessionTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_session_$targetPackageName",
                onDenied = {
                    lockCoordinator.clearPendingWeakeningSession()
                    resyncDailyTimerUi()
                },
                onExitRequested = {
                    lockCoordinator.clearPendingWeakeningSession()
                    onExitRequested()
                }
            ) {
                lockCoordinator.clearPendingWeakeningSession()
                apply()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            lockCoordinator.pendingMaxSessionMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_session_$targetPackageName",
                onDenied = {
                    lockCoordinator.pendingMaxSessionMinutes = null
                    resyncDailyTimerUi()
                },
                onAllowed = {
                    lockCoordinator.pendingMaxSessionMinutes = null
                    apply()
                }
            )
        } else {
            apply()
        }
    }

    fun applySessionCooldownWithLockCheck(mins: Int) {
        if (mins !in AppTimerConfig.MIN_SESSION_COOLDOWN_MINUTES..AppTimerConfig.MAX_SESSION_COOLDOWN_MINUTES) {
            bindingProvider()?.let { b ->
                HisnFeedback.show(
                    anchorContainer = b.root,
                    messageRes = R.string.app_control_cooldown_invalid_range,
                    severity = HisnFeedback.Severity.ERROR,
                    anchorView = b.cardSheetFooter
                )
            }
            return
        }
        val state = viewModel.uiState.value
        if (!state.isLocalMode) {
            viewModel.setSessionCooldownMinutes(mins)
            return
        }
        val isWeakening = mins < state.sessionCooldownMinutes
        val isStrengthening = mins > state.sessionCooldownMinutes
        val lockedTargets = if (isWeakening) {
            linkedSetOf(
                LockTargetIds.APP_SESSION_COOLDOWN,
                LockTargetIds.appSessionLimit(targetPackageName),
                LockTargetIds.APP_UNFREEZE_GLOBAL
            ).filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }.toSet()
        } else {
            emptySet()
        }
        if (lockedTargets.isNotEmpty()) {
            lockCoordinator.pendingCooldownMinutes = mins
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = lockedTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_cooldown_$targetPackageName",
                onDenied = { lockCoordinator.pendingCooldownMinutes = null },
                onExitRequested = {
                    lockCoordinator.pendingCooldownMinutes = null
                    onExitRequested()
                }
            ) {
                lockCoordinator.pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, onInstantSaveResult)
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_SESSION_COOLDOWN, state.currentPolicy)) {
            lockCoordinator.pendingCooldownMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = LockTargetIds.APP_SESSION_COOLDOWN,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_cooldown_$targetPackageName",
                onDenied = {
                    lockCoordinator.pendingCooldownMinutes = null
                    resyncDailyTimerUi()
                }
            ) {
                lockCoordinator.pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, onInstantSaveResult)
            }
        } else {
            viewModel.commitLocalSessionCooldownMinutes(mins, onInstantSaveResult)
        }
    }

    private fun applyChipAvailability(chip: Chip, enabled: Boolean) {
        chip.isEnabled = enabled
        chip.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun showSessionCooldownDialog() {
        val current = viewModel.uiState.value.sessionCooldownMinutes
        fragmentManager.showSafely(TAG_SESSION_COOLDOWN) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_SESSION_COOLDOWN,
                titleRes = R.string.app_control_cooldown_dialog_title,
                hintRes = R.string.app_control_cooldown_dialog_hint,
                initialText = current.toString(),
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_120
            )
        }
    }

    private fun showCustomLimitDialog() {
        val current = viewModel.uiState.value.appTimersMinutes[targetPackageName]
        fragmentManager.showSafely(TAG_CUSTOM_LIMIT) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_CUSTOM_LIMIT,
                titleRes = R.string.app_timer_dialog_custom_title,
                hintRes = R.string.app_timer_dialog_custom_hint,
                initialText = current?.toString().orEmpty(),
                positiveRes = R.string.btn_save,
                negativeRes = R.string.dialog_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_720
            )
        }
    }

    companion object {
        const val REQ_CUSTOM_LIMIT = "req_app_timer_custom_limit"
        private const val TAG_CUSTOM_LIMIT = "tag_app_timer_custom_limit"
        const val REQ_SESSION_COOLDOWN = "req_app_session_cooldown"
        private const val TAG_SESSION_COOLDOWN = "tag_app_session_cooldown"
    }
}
