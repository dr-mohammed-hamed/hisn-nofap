package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ActiveFreezeReason
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.freeze.FreezeLeaseStore
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.google.android.material.color.MaterialColors

/**
 * Binds Sections 1 (Live Status), 3 (Rules & Protection Switches), and 4 (Shields Summary & Shortcuts)
 * for [AppControlBottomSheet] so UI logic stays concise and well within constitution limits.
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
    private val onCurfewWeakeningIntercept: (
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) -> Unit = { _, _, _, _, _, allow -> allow() },
    private val onRuleStrengthened: (targetId: String) -> Unit = {}
) {

    fun bindLiveStatus(binding: BottomSheetAppControlBinding, overview: ManagedAppOverview) {
        val ctx = binding.root.context
        binding.tvSheetLiveStatus.text = AppOverviewFormatter.formatFreezeReason(ctx, overview.activeFreezeReason)

        val statusColor = when {
            overview.isFrozen247 ||
                overview.isDailyTimerExhausted ||
                overview.activeFreezeReason == ActiveFreezeReason.APP_SCHEDULE ||
                overview.isApprovalRejected ->
                ContextCompat.getColor(ctx, R.color.status_red)
            overview.isFrozenNow ->
                ContextCompat.getColor(ctx, R.color.shield_amber_calm)
            else ->
                MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
        }
        binding.tvSheetLiveStatus.setTextColor(statusColor)

        val freezeUntilText = AppOverviewFormatter.formatFreezeUntil(ctx, overview)
        binding.tvSheetFreezeUntil.visibility = if (freezeUntilText != null) View.VISIBLE else View.GONE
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

        if (blockedHint != null) {
            binding.tvSheetUnsuspendBlockedHint.visibility = View.VISIBLE
            binding.tvSheetUnsuspendBlockedHint.text = blockedHint
        } else {
            binding.tvSheetUnsuspendBlockedHint.visibility = View.GONE
        }

        if (overview.canQuickUnsuspend) {
            binding.btnSheetQuickUnsuspend.visibility = View.VISIBLE
            binding.btnSheetQuickUnsuspend.setOnClickListener {
                onQuickUnsuspendIntercept(overview) {
                    onRequestQuickUnsuspendConfirm(overview)
                }
            }
        } else {
            binding.btnSheetQuickUnsuspend.visibility = View.GONE
            binding.btnSheetQuickUnsuspend.setOnClickListener(null)
        }
    }

    fun bindRuleSwitches(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val pkg = overview.packageName
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing

        binding.switchSheetFreeze247.setOnCheckedChangeListener(null)
        binding.switchSheetAllowInCurfew.setOnCheckedChangeListener(null)
        binding.switchSheetAllowCurfewInternet.setOnCheckedChangeListener(null)
        binding.switchSheetProtect.setOnCheckedChangeListener(null)
        binding.switchSheetAiScanTarget.setOnCheckedChangeListener(null)

        binding.switchSheetFreeze247.isEnabled = isEditable
        binding.switchSheetFreeze247.isChecked = overview.isFrozen247

        val canAllowInCurfew = isEditable && !overview.isFrozen247
        binding.switchSheetAllowInCurfew.isEnabled = canAllowInCurfew
        binding.switchSheetAllowInCurfew.alpha = if (canAllowInCurfew) 1.0f else 0.4f
        binding.switchSheetAllowInCurfew.isChecked = overview.isCurfewWhitelisted
        binding.tvSheetCurfewDisabledHint.visibility = if (overview.isFrozen247) View.VISIBLE else View.GONE

        val canAllowCurfewInternet = isEditable && overview.isCurfewWhitelisted && !overview.isFrozen247
        binding.switchSheetAllowCurfewInternet.isEnabled = canAllowCurfewInternet
        binding.switchSheetAllowCurfewInternet.alpha = if (canAllowCurfewInternet) 1.0f else 0.4f
        binding.switchSheetAllowCurfewInternet.isChecked = overview.isCurfewVpnBypassed
        binding.tvSheetCurfewInternetDisabledHint.visibility =
            if (!overview.isCurfewWhitelisted) View.VISIBLE else View.GONE

        binding.switchSheetProtect.isEnabled = isEditable
        binding.switchSheetProtect.isChecked = overview.isProtected

        val canEditAi = isEditable && state.isScreenAiEnabledGlobally
        binding.switchSheetAiScanTarget.isEnabled = canEditAi
        binding.switchSheetAiScanTarget.alpha = if (canEditAi) 1.0f else 0.4f
        binding.switchSheetAiScanTarget.isChecked = if (state.isScreenAiEnabledGlobally) overview.isAiScanConfigured else false
        binding.tvSheetAiScanDisabledHint.visibility = if (!state.isScreenAiEnabledGlobally) View.VISIBLE else View.GONE

        binding.switchSheetFreeze247.setOnCheckedChangeListener { _, isChecked ->
            val targetId = LockTargetIds.appFreeze247(pkg)
            if (!isChecked && state.isLocalMode) {
                onRuleWeakeningIntercept(
                    targetId,
                    "req_sheet_freeze_$pkg",
                    { bindRuleSwitches(binding, overview, state) }
                ) { viewModel.setFreeze247(pkg, false) }
            } else {
                if (isChecked) onRuleStrengthened(targetId)
                viewModel.setFreeze247(pkg, isChecked)
            }
        }
        binding.switchSheetAllowInCurfew.setOnCheckedChangeListener { _, isChecked ->
            val targetId = LockTargetIds.appCurfewAllow(pkg)
            if (isChecked && state.isLocalMode) {
                onCurfewWeakeningIntercept(
                    pkg,
                    true,
                    overview.isCurfewVpnBypassed,
                    "req_sheet_curfew_allow_$pkg",
                    { bindRuleSwitches(binding, overview, state) }
                ) { viewModel.setCurfewWhitelist(pkg, true) }
            } else {
                if (!isChecked && !overview.isCurfewVpnBypassed) onRuleStrengthened(targetId)
                viewModel.setCurfewWhitelist(pkg, isChecked)
            }
        }
        binding.switchSheetAllowCurfewInternet.setOnCheckedChangeListener { _, isChecked ->
            val targetId = LockTargetIds.appCurfewAllow(pkg)
            if (isChecked && state.isLocalMode) {
                onCurfewWeakeningIntercept(
                    pkg,
                    overview.isCurfewWhitelisted,
                    true,
                    "req_sheet_curfew_net_$pkg",
                    { bindRuleSwitches(binding, overview, state) }
                ) { viewModel.setCurfewVpnBypass(pkg, true) }
            } else {
                if (!isChecked && !overview.isCurfewWhitelisted) onRuleStrengthened(targetId)
                viewModel.setCurfewVpnBypass(pkg, isChecked)
            }
        }
        binding.switchSheetProtect.setOnCheckedChangeListener { _, isChecked ->
            val targetId = LockTargetIds.appProtect(pkg)
            if (!isChecked && state.isLocalMode) {
                onRuleWeakeningIntercept(
                    targetId,
                    "req_sheet_protect_$pkg",
                    { bindRuleSwitches(binding, overview, state) }
                ) { viewModel.setProtectedApp(pkg, false) }
            } else {
                if (isChecked) onRuleStrengthened(targetId)
                viewModel.setProtectedApp(pkg, isChecked)
            }
        }
        binding.switchSheetAiScanTarget.setOnCheckedChangeListener { _, isChecked ->
            viewModel.setAiScanTarget(pkg, isChecked)
        }
    }

    fun bindOtherShields(
        binding: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val ctx = binding.root.context
        binding.tvSheetWaqfaStatus.text = if (overview.isWaqfaTargeted) {
            ctx.getString(R.string.app_sheet_shield_waqfa_active)
        } else {
            ctx.getString(R.string.app_sheet_shield_waqfa_inactive)
        }
        binding.tvSheetPageShieldStatus.text = if (overview.hasPageShieldRules) {
            ctx.resources.getQuantityString(
                R.plurals.app_sheet_shield_page_active,
                overview.pageShieldEnabledCount,
                overview.pageShieldEnabledCount
            )
        } else {
            ctx.getString(R.string.app_sheet_shield_page_inactive)
        }

        val waqfaAllowed = !state.isLocalMode || SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.WAQFA)
        val pageAllowed = !state.isLocalMode || SelfControlAccessGateRegistry.isSectionPermitted(ctx, SelfControlSection.PAGE_SHIELD)

        binding.btnSheetOpenWaqfa.isEnabled = waqfaAllowed && (state.isLocalMode || !state.isPolicyLoadFailed)
        binding.btnSheetOpenPageShield.isEnabled = pageAllowed && (state.isLocalMode || !state.isPolicyLoadFailed)

        binding.btnSheetOpenWaqfa.setOnClickListener {
            launchWaqfaSettings(ctx, state)
            onNavigateAway()
        }
        binding.btnSheetOpenPageShield.setOnClickListener {
            launchPageShieldSettings(ctx, state)
            onNavigateAway()
        }
    }

    private fun launchWaqfaSettings(context: Context, state: RemoteAppManagerUiState) {
        val intent = Intent(context, WaqfaSettingsActivity::class.java).apply {
            if (!state.isLocalMode) {
                putExtra(WaqfaSettingsActivity.EXTRA_IS_REMOTE, true)
                putExtra(WaqfaSettingsActivity.EXTRA_WARD_ID, state.wardId)
                putExtra(WaqfaSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
            }
        }
        onLaunchSubScreen(intent)
    }

    private fun launchPageShieldSettings(context: Context, state: RemoteAppManagerUiState) {
        val intent = Intent(context, PageShieldSettingsActivity::class.java).apply {
            if (!state.isLocalMode) {
                putExtra(PageShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                putExtra(PageShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                putExtra(PageShieldSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
            }
        }
        onLaunchSubScreen(intent)
    }
}
