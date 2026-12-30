package com.drmohammed.antiporn.ui.accountability

import android.content.DialogInterface
import android.os.Bundle
import android.transition.TransitionManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified per-app control sheet showing Live Status, Daily App Timer configuration,
 * permanent/curfew/AI rules, and shortcuts to Waqfa and Page Shield settings.
 */
class AppControlBottomSheet : BottomSheetDialogFragment() {

    private val viewModel: RemoteAppManagerViewModel by viewModel(ownerProducer = { requireActivity() })
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var lockCoordinator: AppControlSheetLockCoordinator
    private lateinit var dailyTimerBinder: AppControlSheetDailyTimerBinder
    private var dismissGuard: HisnSheetDismissGuard? = null

    private var _binding: BottomSheetAppControlBinding? = null
    private val binding: BottomSheetAppControlBinding
        get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private lateinit var targetPackageName: String
    private lateinit var policyBinder: AppControlSheetPolicyBinder
    private lateinit var scheduleBinder: AppControlSheetScheduleBinder
    private lateinit var inlineShieldsBinder: AppControlSheetInlineShieldsBinder
    private var hasInitializedExpansion: Boolean = false
    private var isDailyTimerExpanded: Boolean = false
    private var isScheduleExpanded: Boolean = false
    private var isAdvancedExpanded: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetPackageName = arguments?.getString(ARG_PACKAGE_NAME).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetAppControlBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (targetPackageName.isBlank()) {
            dismiss()
            return
        }

        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        optionLockHelper = SelfControlOptionLockHelper(
            activity = requireActivity(),
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        guardianOptionLockHelper = GuardianOptionLockHelper(
            activity = requireActivity(),
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            currentModeProvider = { targetId ->
                GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[targetId])
            },
            onModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = {
                !viewModel.uiState.value.isLocalMode &&
                    viewModel.hasRemoteSheetDraftChanges(targetPackageName)
            },
            disableSwipeToDismiss = true,
            onConfirmDiscard = {
                viewModel.discardRemoteSheetSession(targetPackageName)
                if (isAdded) {
                    dismissAllowingStateLoss()
                }
            }
        ).also { it.attach() }

        lockCoordinator = AppControlSheetLockCoordinator(
            viewModel = viewModel,
            lockStore = lockStore,
            optionLockHelper = optionLockHelper,
            guardianOptionLockHelper = guardianOptionLockHelper,
            targetPackageName = targetPackageName,
            onInstantSaveResult = ::showInstantSaveFeedback,
            onShowQuickUnsuspendConfirm = ::showQuickUnsuspendConfirmation,
            onResyncSheetUi = ::resyncSheetUi,
            onResyncDailyTimerUi = { dailyTimerBinder.resyncDailyTimerUi() },
            onClearDraftAuth = { targetId ->
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(targetId)
            },
            onExitRequested = { dismissAllowingStateLoss() }
        )
        dailyTimerBinder = AppControlSheetDailyTimerBinder(
            viewModel = viewModel,
            lockStore = lockStore,
            optionLockHelper = optionLockHelper,
            lockCoordinator = lockCoordinator,
            targetPackageName = targetPackageName,
            fragmentManager = childFragmentManager,
            bindingProvider = { _binding },
            onInstantSaveResult = ::showInstantSaveFeedback,
            onExitRequested = { dismissAllowingStateLoss() }
        )

        if (!viewModel.uiState.value.isLocalMode) {
            viewModel.beginRemoteSheetSession(targetPackageName)
        } else {
            lockCoordinator.registerAndReattach(savedInstanceState)
        }

        policyBinder = createPolicyBinder()
        scheduleBinder = AppControlSheetScheduleBinder(
            viewModel = viewModel,
            fragmentManager = childFragmentManager,
            onApplyScheduleWindows = lockCoordinator::applyScheduleWindowsWithLockCheck
        )
        inlineShieldsBinder = AppControlSheetInlineShieldsBinder(
            viewModel = viewModel,
            onRuleWeakeningIntercept = lockCoordinator::interceptPerAppWeakening,
            onRuleStrengthened = { targetId ->
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(targetId)
            },
            onResyncUi = ::resyncSheetUi,
            onInstantSaveResult = ::showInstantSaveFeedback
        )

        dailyTimerBinder.setupStaticChipLabels(binding)
        setupFragmentResultListeners()
        setupClickListeners()
        observeUiState()
    }

    private fun createPolicyBinder() = AppControlSheetPolicyBinder(
        viewModel = viewModel,
        onRequestQuickUnsuspendConfirm = { showQuickUnsuspendConfirmation(it) },
        onLaunchSubScreen = { intent ->
            (activity as? RemoteAppManagerActivity)?.launchSubScreenForResult(intent)
                ?: startActivity(intent)
        },
        onNavigateAway = {
            if (!viewModel.uiState.value.isLocalMode) {
                viewModel.commitRemoteSheetSession(targetPackageName)
            }
            dismissGuard?.markCompletedAndDismiss()
        },
        onQuickUnsuspendIntercept = ::interceptQuickUnsuspend,
        onRuleWeakeningIntercept = lockCoordinator::interceptPerAppWeakening,
        onRuleStrengtheningIntercept = lockCoordinator::interceptPerAppStrengthening,
        onCurfewWeakeningIntercept = { pkg, _, _, reqKey, onRevert, onAllowed ->
            lockCoordinator.interceptCurfewWeakening(pkg, reqKey, onRevert, onAllowed)
        },
        onRuleStrengthened = { targetId ->
            (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(targetId)
        },
        onResyncUi = ::resyncSheetUi,
        onInstantSaveResult = ::showInstantSaveFeedback
    )

    private fun interceptQuickUnsuspend(overview: ManagedAppOverview, allow: () -> Unit) {
        val state = viewModel.uiState.value
        if (!state.isLocalMode) {
            allow()
            return
        }
        val requiredTargets = linkedSetOf(
            LockTargetIds.appFreeze247(overview.packageName),
            LockTargetIds.APP_UNFREEZE_GLOBAL
        )
        if (overview.isApprovalPending || overview.isApprovalRejected) {
            if (!SelfControlAccessGateRegistry.isSectionPermitted(requireContext(), SelfControlSection.NEW_APPS)) {
                HisnFeedback.show(
                    anchorContainer = binding.root,
                    messageRes = R.string.self_control_section_locked_by_guardian,
                    severity = HisnFeedback.Severity.WARNING,
                    anchorView = binding.cardSheetFooter
                )
                return
            }
            requiredTargets += LockTargetIds.APP_NEW_INSTALLS
        }
        if (requiredTargets.none { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }) {
            allow()
        } else {
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = requiredTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_unsuspend_${overview.packageName}",
                onExitRequested = { dismissAllowingStateLoss() }
            ) { allow() }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockCoordinator.isInitialized && viewModel.uiState.value.isLocalMode) {
            lockCoordinator.saveInstanceState(outState)
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onResume() {
        super.onResume()
        if (::optionLockHelper.isInitialized && viewModel.uiState.value.isLocalMode) {
            optionLockHelper.refreshAllAttachedPills()
        } else if (::guardianOptionLockHelper.isInitialized && !viewModel.uiState.value.isLocalMode) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        AppIconResolver.cancelLoad(binding.ivSheetAppIcon)
        _binding = null
        super.onDestroyView()
    }

    private fun showInstantSaveFeedback(outcome: LocalInstantSaveOutcome) {
        val b = _binding ?: return
        if (!isAdded) return
        when (outcome.status) {
            LocalInstantSaveStatus.SAVED -> HisnFeedback.show(
                anchorContainer = b.root,
                messageRes = outcome.messageResId ?: R.string.app_control_saved_instant,
                severity = if (outcome.messageResId != null) HisnFeedback.Severity.INFO else HisnFeedback.Severity.SUCCESS,
                anchorView = b.cardSheetFooter
            )
            LocalInstantSaveStatus.NO_OP -> Unit
            LocalInstantSaveStatus.REJECTED_WITH_MESSAGE -> {
                resyncSheetUi()
                when {
                    outcome.errorMessage != null -> HisnFeedback.show(b.root, outcome.errorMessage, HisnFeedback.Severity.WARNING, anchorView = b.cardSheetFooter)
                    outcome.errorResId != null -> HisnFeedback.show(b.root, outcome.errorResId, HisnFeedback.Severity.WARNING, anchorView = b.cardSheetFooter)
                }
            }
            LocalInstantSaveStatus.FAILED_PERSIST -> {
                resyncSheetUi()
                HisnFeedback.show(b.root, outcome.errorResId ?: R.string.toast_app_manager_save_failed, HisnFeedback.Severity.ERROR, anchorView = b.cardSheetFooter)
            }
        }
    }

    private fun resyncSheetUi() {
        if (_binding == null || !isAdded) return
        val latestState = viewModel.uiState.value
        val overview = latestState.allOverviews.firstOrNull { it.packageName == targetPackageName } ?: return
        bindOverview(overview, latestState)
    }

    private fun setupFragmentResultListeners() {
        childFragmentManager.setFragmentResultListener(AppControlSheetDailyTimerBinder.REQ_CUSTOM_LIMIT, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in AppTimerConfig.MIN_LIMIT_MINUTES..AppTimerConfig.MAX_LIMIT_MINUTES) {
                    dailyTimerBinder.applyDailyLimitWithLockCheck(mins)
                }
            }
            dailyTimerBinder.resyncDailyTimerUi()
        }
        childFragmentManager.setFragmentResultListener(AppControlSheetDailyTimerBinder.REQ_SESSION_COOLDOWN, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                    ?.let(dailyTimerBinder::applySessionCooldownWithLockCheck)
            }
        }
        childFragmentManager.setFragmentResultListener(REQ_CONFIRM_UNSUSPEND, viewLifecycleOwner) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                viewModel.uiState.value.allOverviews
                    .firstOrNull { it.packageName == targetPackageName }
                    ?.let { viewModel.executeQuickUnsuspend(it) }
            }
        }
    }

    private fun setupClickListeners() {
        binding.btnSheetDone.setOnClickListener {
            if (!viewModel.uiState.value.isLocalMode) {
                viewModel.commitRemoteSheetSession(targetPackageName)
            }
            dismissGuard?.markCompletedAndDismiss()
        }
        binding.rowExpandDailyTimer.setOnClickListener {
            HisnHaptics.toggle(it)
            isDailyTimerExpanded = !isDailyTimerExpanded
            applyAccordionState(animate = true)
        }
        binding.rowExpandSchedule.setOnClickListener {
            HisnHaptics.toggle(it)
            isScheduleExpanded = !isScheduleExpanded
            applyAccordionState(animate = true)
        }
        binding.rowExpandAdvanced.setOnClickListener {
            HisnHaptics.toggle(it)
            isAdvancedExpanded = !isAdvancedExpanded
            applyAccordionState(animate = true)
        }
        dailyTimerBinder.setupChipClickListeners(binding)
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val overview = state.allOverviews.firstOrNull { it.packageName == targetPackageName } ?: return@collect
                    bindOverview(overview, state)
                }
            }
        }
    }

    private fun bindOverview(overview: ManagedAppOverview, state: RemoteAppManagerUiState) {
        val b = binding
        b.tvSheetAppName.text = overview.appName
        b.tvSheetPackageName.text = overview.packageName
        b.tvSheetHighRiskBadge.visibility = if (overview.isHighRisk) View.VISIBLE else View.GONE
        if (state.isLocalMode) {
            b.btnSheetDone.setText(R.string.app_control_btn_close)
        } else {
            val sheetDirty = viewModel.hasRemoteSheetDraftChanges(overview.packageName)
            b.btnSheetDone.setText(if (sheetDirty) R.string.app_control_btn_apply_draft else R.string.app_control_btn_close)
        }
        dismissGuard?.syncState()
        AppIconResolver.loadIcon(b.ivSheetAppIcon, overview.packageName, overview.appName, state.isLocalMode)
        if (!hasInitializedExpansion) {
            hasInitializedExpansion = true
            isDailyTimerExpanded = overview.dailyLimitMinutes != null || state.maxSessionMinutes[overview.packageName] != null
            isScheduleExpanded = overview.hasActiveSchedule
            isAdvancedExpanded = false
            applyAccordionState(animate = false)
        }
        policyBinder.bindLiveStatus(b, overview)
        policyBinder.bindModeSelector(b, overview, state) {
            if (!isDailyTimerExpanded) {
                isDailyTimerExpanded = true
                applyAccordionState(animate = true)
            }
        }
        dailyTimerBinder.bindDailyTimer(b, overview, state)
        scheduleBinder.bindSchedule(b, overview, state)
        inlineShieldsBinder.bindInlinePageShield(b, overview, state) { policyBinder.openPageShieldSettings(requireContext(), state) }
        inlineShieldsBinder.bindWaqfaToggle(b, overview, state) { policyBinder.openWaqfaSettings(requireContext(), state) }
        policyBinder.bindRuleSwitches(b, overview, state)
        inlineShieldsBinder.bindAdvancedSection(b, overview, state)
        lockCoordinator.bindPerAppLockPills(requireContext(), b, overview, state)
    }

    private fun applyAccordionState(animate: Boolean) {
        val b = _binding ?: return
        if (animate) TransitionManager.beginDelayedTransition(b.layoutSheetContent)
        b.layoutDailyTimerContent.isVisible = isDailyTimerExpanded
        b.layoutScheduleContent.isVisible = isScheduleExpanded
        b.layoutAdvancedContent.isVisible = isAdvancedExpanded
        val dur = if (animate) 180L else 0L
        b.ivChevronDailyTimer.animate().rotation(if (isDailyTimerExpanded) 180f else 0f).setDuration(dur).start()
        b.ivChevronSchedule.animate().rotation(if (isScheduleExpanded) 180f else 0f).setDuration(dur).start()
        b.ivChevronAdvanced.animate().rotation(if (isAdvancedExpanded) 180f else 0f).setDuration(dur).start()
    }

    private fun showQuickUnsuspendConfirmation(overview: ManagedAppOverview) {
        val state = viewModel.uiState.value
        val message = if (state.isLocalMode) {
            getString(R.string.dialog_quick_unsuspend_msg_local, overview.appName)
        } else {
            getString(R.string.dialog_quick_unsuspend_msg_remote, overview.appName, state.wardName)
        }
        childFragmentManager.showSafely(TAG_CONFIRM_UNSUSPEND) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CONFIRM_UNSUSPEND,
                titleRes = R.string.dialog_quick_unsuspend_title,
                messageText = message,
                positiveRes = if (overview.isHiddenAsFreezeFallback) R.string.btn_unhide_app_action else R.string.btn_unsuspend_action,
                negativeRes = android.R.string.cancel,
                payload = bundleOf(ARG_PACKAGE_NAME to overview.packageName)
            )
        }
    }

    companion object {
        const val TAG = "AppControlBottomSheet"
        private const val ARG_PACKAGE_NAME = "arg_package_name"
        private const val REQ_CONFIRM_UNSUSPEND = "req_sheet_quick_unsuspend"
        private const val TAG_CONFIRM_UNSUSPEND = "tag_sheet_quick_unsuspend"

        fun newInstance(packageName: String): AppControlBottomSheet {
            return AppControlBottomSheet().apply {
                arguments = bundleOf(ARG_PACKAGE_NAME to packageName)
            }
        }
    }
}
