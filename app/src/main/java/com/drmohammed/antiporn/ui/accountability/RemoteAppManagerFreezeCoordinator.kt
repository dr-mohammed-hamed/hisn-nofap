package com.drmohammed.antiporn.ui.accountability

import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.policy.MatchedInstalledApp
import com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
import com.drmohammed.antiporn.databinding.ActivityRemoteAppManagerBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper

/**
 * Coordinates New-Install Freeze configuration sheet, lock pill attachment,
 * matched installed app prompts, and prefill handling in [RemoteAppManagerActivity].
 */
internal class RemoteAppManagerFreezeCoordinator(
    private val activity: AppCompatActivity,
    private val binding: ActivityRemoteAppManagerBinding,
    private val viewModel: RemoteAppManagerViewModel,
    private val lockStore: SelfControlLockStore,
    private val optionLockHelper: SelfControlOptionLockHelper,
    private val guardianOptionLockHelper: GuardianOptionLockHelper,
    private val draftAuthTracker: RemoteAppManagerDraftAuthTracker,
    private val isLocalMode: Boolean,
    private val wardId: String
) {
    private var lastAttachedGuardianNewInstallsKey: Pair<String, String>? = null
    var pendingPrefillFreezePackage: String? = null

    fun bindNewInstallsLockPill(isGuardianLocked: Boolean) {
        if (!isLocalMode) {
            val attachmentKey = wardId to LockTargetIds.APP_NEW_INSTALLS
            if (lastAttachedGuardianNewInstallsKey != attachmentKey) {
                lastAttachedGuardianNewInstallsKey = attachmentKey
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = binding.pillLockAppNewInstalls,
                    targetId = LockTargetIds.APP_NEW_INSTALLS,
                    title = LockTargetLabelResolver.resolveTargetLabel(activity, LockTargetIds.APP_NEW_INSTALLS),
                    isCompactIconOnly = true
                )
            }
            return
        }
        binding.pillLockAppNewInstalls.isVisible = true
        optionLockHelper.attachTargetLockPill(
            pill = binding.pillLockAppNewInstalls,
            targetId = LockTargetIds.APP_NEW_INSTALLS,
            title = LockTargetLabelResolver.resolveTargetLabel(activity, LockTargetIds.APP_NEW_INSTALLS),
            section = SelfControlSection.APP_MANAGER,
            isGuardianLocked = isGuardianLocked,
            isCompactIconOnly = true,
            hideWhenUnlocked = false
        )
    }

    fun consumePendingPrefillFreezePackage(state: RemoteAppManagerUiState) {
        val pkg = pendingPrefillFreezePackage ?: return
        pendingPrefillFreezePackage = null
        if (state.isLocalMode && !SelfControlAccessGateRegistry.isSectionPermitted(activity, SelfControlSection.NEW_APPS)) {
            HisnFeedback.show(
                anchorContainer = binding.layoutRootAppManager,
                messageRes = R.string.self_control_section_locked_by_guardian,
                severity = HisnFeedback.Severity.WARNING
            )
            return
        }
        openNewInstallFreezeConfigSheet(prefillPackage = pkg)
    }

    fun openNewInstallFreezeConfigSheet(prefillPackage: String? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        val state = viewModel.uiState.value
        val installedArgs = ArrayList(state.allApps.map { "${it.appName}|${it.packageName}" })
        activity.supportFragmentManager.showSafely(NewInstallFreezeConfigBottomSheet.TAG) {
            NewInstallFreezeConfigBottomSheet.newInstance(
                initialConfig = state.newInstallFreezeConfig,
                installedApps = installedArgs,
                prefillPackage = prefillPackage,
                isRemote = !isLocalMode
            )
        }
    }

    fun handleConfigSelected(draftConfig: NewInstallFreezeConfig) {
        if (activity.isFinishing || activity.isDestroyed) return
        val state = viewModel.uiState.value
        val normDraft = draftConfig.normalized()
        val isSwitchingToAll = normDraft.mode == NewInstallFreezeMode.ALL &&
            state.newInstallFreezeConfig.normalized().mode != NewInstallFreezeMode.ALL
        if (isSwitchingToAll) {
            activity.supportFragmentManager.showSafely(TAG_CONFIRM_FREEZE_ALL) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_CONFIRM_FREEZE_ALL,
                    titleRes = R.string.dialog_freeze_new_installs_title,
                    messageRes = R.string.dialog_freeze_new_installs_msg,
                    positiveRes = R.string.btn_confirm_freeze_new_installs,
                    negativeRes = R.string.btn_cancel,
                    cancelable = false
                )
            }
            return
        }
        val applyConfig: (NewInstallFreezeConfig) -> Unit = { cfg ->
            if (isLocalMode) viewModel.commitLocalNewInstallFreezeConfig(cfg)
            else viewModel.setNewInstallFreezeConfig(cfg)
        }
        val isWeakening = NewInstallFreezeEvaluator.isWeakening(state.initialNewInstallFreezeConfig, normDraft)
        if (!isWeakening) {
            draftAuthTracker.clearTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
            applyConfig(normDraft)
            return
        }
        val isGuardianLocked = state.isLocalMode &&
            state.currentPolicy.isSupervised &&
            !state.currentPolicy.selfControlNewAppsAllowed
        if (isGuardianLocked) {
            HisnFeedback.show(
                anchorContainer = binding.layoutRootAppManager,
                messageRes = R.string.self_control_section_locked_by_guardian,
                severity = HisnFeedback.Severity.WARNING
            )
            return
        }
        if (isLocalMode && lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_NEW_INSTALLS, state.currentPolicy)) {
            draftAuthTracker.pendingNewInstallFreezeConfigJson = normDraft.toJson().toString()
            optionLockHelper.interceptWeakeningAction(
                targetId = LockTargetIds.APP_NEW_INSTALLS,
                section = SelfControlSection.APP_MANAGER,
                requestKey = REQ_UNLOCK_NEW_INSTALLS
            ) {
                draftAuthTracker.pendingNewInstallFreezeConfigJson = null
                applyConfig(normDraft)
            }
        } else {
            applyConfig(normDraft)
        }
    }

    fun formatSummary(config: NewInstallFreezeConfig): String {
        val norm = config.normalized()
        return when (norm.mode) {
            NewInstallFreezeMode.OFF -> activity.getString(R.string.freeze_summary_off)
            NewInstallFreezeMode.ALL -> activity.getString(R.string.freeze_summary_all)
            NewInstallFreezeMode.CUSTOM -> {
                val rulesCount = norm.frozenCategories.size +
                    (if (norm.freezeUnmanagedBrowsers) 1 else 0) +
                    (if (norm.freezeVpnApps) 1 else 0)
                val appsCount = norm.customPackages.size
                val rulesText = activity.resources.getQuantityString(R.plurals.freeze_rules_count, rulesCount, rulesCount)
                val appsText = activity.resources.getQuantityString(R.plurals.freeze_apps_count, appsCount, appsCount)
                activity.getString(R.string.freeze_summary_custom, rulesText, appsText)
            }
        }
    }

    fun showInstalledMatchesDialog(matches: List<MatchedInstalledApp>) {
        if (activity.isFinishing || activity.isDestroyed || matches.isEmpty()) return
        activity.supportFragmentManager.showSafely(MatchedInstalledAppsDialogFragment.TAG) {
            MatchedInstalledAppsDialogFragment.newInstance(matches)
        }
    }

    companion object {
        const val REQ_CONFIRM_FREEZE_ALL = "req_ram_confirm_freeze_all"
        private const val TAG_CONFIRM_FREEZE_ALL = "tag_ram_confirm_freeze_all"
        const val REQ_UNLOCK_NEW_INSTALLS = "req_ram_unlock_new_installs"
    }
}
