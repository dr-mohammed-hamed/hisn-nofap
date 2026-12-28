package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ActiveFreezeReason
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors

/**
 * Binds Live Status pill, 3-mode segmented selector, Rule Switches, and sub-screen launchers
 * for [AppControlBottomSheet].
 */
internal class AppControlSheetPolicyBinder(
    private val viewModel: RemoteAppManagerViewModel,
    private val onRequestQuickUnsuspendConfirm: (ManagedAppOverview) -> Unit,
    private val onLaunchSubScreen: (Intent) -> Unit,
    private val onNavigateAway: () -> Unit,
    private val onQuickUnsuspendIntercept: (ManagedAppOverview, () -> Unit) -> Unit = { _, allow -> allow() },
    private val onRuleWeakeningIntercept: (
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) -> Unit = { _, _, _, allow -> allow() },
    private val onRuleStrengtheningIntercept: (
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) -> Unit = { _, _, _, allow -> allow() },
    private val onCurfewWeakeningIntercept: (
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) -> Unit = { _, _, _, _, _, allow -> allow() },
    private val onRuleStrengthened: (targetId: String) -> Unit = {},
    private val onResyncUi: () -> Unit = {},
    private val onInstantSaveResult: (LocalInstantSaveOutcome) -> Unit = {}
) {

    private var modeCheckedListener: MaterialButtonToggleGroup.OnButtonCheckedListener? = null
    private var isSuppressingListeners: Boolean = false

    fun bindLiveStatus(binding: BottomSheetAppControlBinding, overview: ManagedAppOverview) {
        val ctx = binding.root.context
        binding.tvSheetLiveStatus.text = AppOverviewFormatter.formatFreezeReason(ctx, overview.activeFreezeReason)

        val (statusBgRes, statusColor) = when {
            overview.isFrozen247 ||
                overview.isDailyTimerExhausted ||
                overview.activeFreezeReason == ActiveFreezeReason.APP_SCHEDULE ||
                overview.isApprovalRejected ->
                R.drawable.bg_shield_status_badge_red to ContextCompat.getColor(ctx, R.color.status_red)
            overview.isFrozenNow ->
                R.drawable.bg_shield_status_badge_amber to ContextCompat.getColor(ctx, R.color.shield_amber_calm)
            else ->
                R.drawable.bg_shield_status_badge to MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        }
        binding.tvSheetLiveStatus.setBackgroundResource(statusBgRes)
        binding.tvSheetLiveStatus.setTextColor(statusColor)

        val freezeUntilText = AppOverviewFormatter.formatFreezeUntil(ctx, overview)
        binding.tvSheetFreezeUntil.isVisible = freezeUntilText != null
        binding.tvSheetFreezeUntil.text = freezeUntilText.orEmpty()

        val blockedHint: String? = when {
            !overview.isPhysicallySuspended || overview.canQuickUnsuspend || overview.isFrozen247 -> null
            FreezeLeaseStore.SHIELD_APP_TIMER in overview.activeFreezeOwners || overview.isDailyTimerExhausted ->
                ctx.getString(R.string.app_sheet_unsuspend_blocked_timer)
            FreezeLeaseStore.SHIELD_APP_SCHEDULE in overview.activeFreezeOwners ->
                ctx.getString(R.string.app_sheet_unsuspend_blocked_schedule)
            overview.activeFreezeOwners.isNotEmpty() -> {
                val names = AppOverviewFormatter.formatShieldOwnerNames(ctx, overview.activeFreezeOwners)
                val until = freezeUntilText.orEmpty()
                ctx.getString(R.string.app_sheet_unsuspend_blocked_lease, names, until)
            }
            overview.isApprovalRejected -> ctx.getString(R.string.toast_quick_unsuspend_rejected)
            else -> null
        }

        binding.tvSheetUnsuspendBlockedHint.isVisible = blockedHint != null
        binding.tvSheetUnsuspendBlockedHint.text = blockedHint.orEmpty()

        if (overview.canQuickUnsuspend) {
            binding.btnSheetQuickUnsuspend.isVisible = true
            binding.btnSheetQuickUnsuspend.setText(
                if (overview.isHiddenAsFreezeFallback) R.string.btn_unhide_app_action
                else R.string.btn_unsuspend_action
            )
            binding.btnSheetQuickUnsuspend.setOnClickListener {
                onQuickUnsuspendIntercept(overview) {
                    onRequestQuickUnsuspendConfirm(overview)
                }
            }
        } else {
            binding.btnSheetQuickUnsuspend.isVisible = false
            binding.btnSheetQuickUnsuspend.setOnClickListener(null)
        }

        binding.cardSheetActionBanner.isVisible = (blockedHint != null || overview.canQuickUnsuspend)
    }

    fun bindModeSelector(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState,
        onExpandTimeSection: () -> Unit
    ) {
        val pkg = overview.packageName
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val hasTimeLimitOrSchedule = overview.dailyLimitMinutes != null ||
            overview.hasActiveSchedule ||
            state.maxSessionMinutes[pkg] != null

        val activeModeId = when {
            overview.isFrozen247 -> R.id.btnModeFrozen
            hasTimeLimitOrSchedule -> R.id.btnModeLimited
            else -> R.id.btnModeOpen
        }

        modeCheckedListener?.let { binding.toggleGroupAppMode.removeOnButtonCheckedListener(it) }
        isSuppressingListeners = true
        binding.toggleGroupAppMode.check(activeModeId)
        isSuppressingListeners = false
        binding.btnModeOpen.isEnabled = isEditable
        binding.btnModeLimited.isEnabled = isEditable
        binding.btnModeFrozen.isEnabled = isEditable

        binding.tvSheetFrozenBanner.isVisible = overview.isFrozen247
        if (overview.isFrozen247) {
            binding.tvSheetFrozenBanner.setText(
                if (overview.isHiddenAsFreezeFallback) R.string.app_sheet_hidden_fallback_banner
                else R.string.app_sheet_frozen_mode_banner
            )
        }
        binding.cardSheetTimeAndSchedule.isVisible = !overview.isFrozen247

        val listener = MaterialButtonToggleGroup.OnButtonCheckedListener { group, checkedId, isChecked ->
            if (!isChecked || isSuppressingListeners) return@OnButtonCheckedListener
            HisnHaptics.toggle(group)
            val targetId = LockTargetIds.appFreeze247(pkg)
            when (checkedId) {
                R.id.btnModeFrozen -> {
                    if (!overview.isFrozen247) {
                        if (state.isLocalMode) {
                            onRuleStrengtheningIntercept(
                                targetId,
                                "req_sheet_strengthen_freeze_$pkg",
                                onResyncUi
                            ) {
                                onRuleStrengthened(targetId)
                                viewModel.commitLocalFreeze247(pkg, true, onInstantSaveResult)
                            }
                        } else {
                            onRuleStrengthened(targetId)
                            viewModel.setFreeze247(pkg, true)
                        }
                    }
                }
                R.id.btnModeOpen, R.id.btnModeLimited -> {
                    val tappedLimited = (checkedId == R.id.btnModeLimited)
                    if (overview.isFrozen247) {
                        if (state.isLocalMode) {
                            onRuleWeakeningIntercept(
                                targetId,
                                "req_sheet_freeze_$pkg",
                                onResyncUi
                            ) {
                                viewModel.commitLocalFreeze247(pkg, false) { outcome ->
                                    onInstantSaveResult(outcome)
                                    if (outcome.status == LocalInstantSaveStatus.SAVED && tappedLimited) {
                                        onExpandTimeSection()
                                    }
                                }
                            }
                        } else {
                            viewModel.setFreeze247(pkg, false)
                            if (tappedLimited) onExpandTimeSection()
                        }
                    } else if (tappedLimited) {
                        onExpandTimeSection()
                    }
                }
            }
        }
        modeCheckedListener = listener
        binding.toggleGroupAppMode.addOnButtonCheckedListener(listener)
    }

    fun bindRuleSwitches(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val pkg = overview.packageName
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing

        binding.switchSheetAllowInCurfew.setOnCheckedChangeListener(null)
        binding.switchSheetAllowCurfewInternet.setOnCheckedChangeListener(null)
        binding.switchSheetProtect.setOnCheckedChangeListener(null)
        binding.switchSheetAiScanTarget.setOnCheckedChangeListener(null)

        isSuppressingListeners = true
        binding.layoutCurfewGroup.isVisible = !overview.isFrozen247
        val canAllowInCurfew = isEditable && !overview.isFrozen247
        binding.switchSheetAllowInCurfew.isEnabled = canAllowInCurfew
        binding.switchSheetAllowInCurfew.alpha = if (canAllowInCurfew) 1.0f else 0.4f
        binding.switchSheetAllowInCurfew.isChecked = overview.isCurfewWhitelisted
        binding.tvSheetCurfewDisabledHint.visibility = View.GONE

        binding.layoutCurfewInternetRow.isVisible = overview.isCurfewWhitelisted && !overview.isFrozen247
        val canAllowCurfewInternet = isEditable && overview.isCurfewWhitelisted && !overview.isFrozen247
        binding.switchSheetAllowCurfewInternet.isEnabled = canAllowCurfewInternet
        binding.switchSheetAllowCurfewInternet.alpha = if (canAllowCurfewInternet) 1.0f else 0.4f
        binding.switchSheetAllowCurfewInternet.isChecked = overview.isCurfewVpnBypassed
        binding.tvSheetCurfewInternetDisabledHint.visibility = View.GONE

        binding.switchSheetProtect.isEnabled = isEditable
        binding.switchSheetProtect.isChecked = overview.isProtected

        val canEditAi = isEditable && state.isScreenAiEnabledGlobally
        binding.switchSheetAiScanTarget.isEnabled = canEditAi
        binding.switchSheetAiScanTarget.alpha = if (canEditAi) 1.0f else 0.4f
        binding.switchSheetAiScanTarget.isChecked = if (state.isScreenAiEnabledGlobally) overview.isAiScanConfigured else false
        binding.tvSheetAiScanDisabledHint.visibility = if (!state.isScreenAiEnabledGlobally) View.VISIBLE else View.GONE
        isSuppressingListeners = false

        binding.switchSheetAllowInCurfew.setOnCheckedChangeListener { _, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            val targetId = LockTargetIds.appCurfewAllow(pkg)
            if (isChecked && state.isLocalMode) {
                onCurfewWeakeningIntercept(
                    pkg,
                    true,
                    overview.isCurfewVpnBypassed,
                    "req_sheet_curfew_allow_$pkg",
                    onResyncUi
                ) { viewModel.commitLocalCurfewWhitelist(pkg, true, onInstantSaveResult) }
            } else {
                if (!isChecked && !overview.isCurfewVpnBypassed) onRuleStrengthened(targetId)
                if (state.isLocalMode) {
                    viewModel.commitLocalCurfewWhitelist(pkg, isChecked, onInstantSaveResult)
                } else {
                    viewModel.setCurfewWhitelist(pkg, isChecked)
                }
            }
        }
        binding.switchSheetAllowCurfewInternet.setOnCheckedChangeListener { _, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            val targetId = LockTargetIds.appCurfewAllow(pkg)
            if (isChecked && state.isLocalMode) {
                onCurfewWeakeningIntercept(
                    pkg,
                    overview.isCurfewWhitelisted,
                    true,
                    "req_sheet_curfew_net_$pkg",
                    onResyncUi
                ) { viewModel.commitLocalCurfewVpnBypass(pkg, true, onInstantSaveResult) }
            } else {
                if (!isChecked && !overview.isCurfewWhitelisted) onRuleStrengthened(targetId)
                if (state.isLocalMode) {
                    viewModel.commitLocalCurfewVpnBypass(pkg, isChecked, onInstantSaveResult)
                } else {
                    viewModel.setCurfewVpnBypass(pkg, isChecked)
                }
            }
        }
        binding.switchSheetProtect.setOnCheckedChangeListener { _, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            val targetId = LockTargetIds.appProtect(pkg)
            if (!isChecked && state.isLocalMode) {
                onRuleWeakeningIntercept(
                    targetId,
                    "req_sheet_protect_$pkg",
                    onResyncUi
                ) { viewModel.commitLocalProtectedApp(pkg, false, onInstantSaveResult) }
            } else if (isChecked && state.isLocalMode) {
                onRuleStrengtheningIntercept(
                    targetId,
                    "req_sheet_strengthen_protect_$pkg",
                    onResyncUi
                ) {
                    onRuleStrengthened(targetId)
                    viewModel.commitLocalProtectedApp(pkg, true, onInstantSaveResult)
                }
            } else {
                if (isChecked) onRuleStrengthened(targetId)
                if (state.isLocalMode) {
                    viewModel.commitLocalProtectedApp(pkg, isChecked, onInstantSaveResult)
                } else {
                    viewModel.setProtectedApp(pkg, isChecked)
                }
            }
        }
        binding.switchSheetAiScanTarget.setOnCheckedChangeListener { _, isChecked ->
            if (isSuppressingListeners) return@setOnCheckedChangeListener
            if (state.isLocalMode) {
                viewModel.commitLocalAiScanTarget(pkg, isChecked, onInstantSaveResult)
            } else {
                viewModel.setAiScanTarget(pkg, isChecked)
            }
        }
    }

    fun openWaqfaSettings(context: Context, state: RemoteAppManagerUiState) {
        val intent = Intent(context, WaqfaSettingsActivity::class.java).apply {
            if (!state.isLocalMode) {
                val draftMerged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(state.currentPolicy, state)
                putExtra(WaqfaSettingsActivity.EXTRA_IS_REMOTE, true)
                putExtra(WaqfaSettingsActivity.EXTRA_WARD_ID, state.wardId)
                RemotePolicyHandoffCache.writeToIntent(this, draftMerged, WaqfaSettingsActivity.EXTRA_POLICY_JSON)
            }
        }
        onLaunchSubScreen(intent)
        onNavigateAway()
    }

    fun openPageShieldSettings(context: Context, state: RemoteAppManagerUiState) {
        val intent = Intent(context, PageShieldSettingsActivity::class.java).apply {
            if (!state.isLocalMode) {
                val draftMerged = RemoteAppManagerViewModel.applyAppManagerDiffOntoLatest(state.currentPolicy, state)
                putExtra(PageShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                putExtra(PageShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                RemotePolicyHandoffCache.writeToIntent(this, draftMerged, PageShieldSettingsActivity.EXTRA_POLICY_JSON)
            }
        }
        onLaunchSubScreen(intent)
        onNavigateAway()
    }
}
