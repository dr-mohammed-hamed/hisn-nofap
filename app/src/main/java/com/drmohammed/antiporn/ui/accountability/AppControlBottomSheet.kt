package com.drmohammed.antiporn.ui.accountability

import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.transition.TransitionManager
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.AppTimerConfig
import org.json.JSONObject
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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

    private var _binding: BottomSheetAppControlBinding? = null
    private val binding: BottomSheetAppControlBinding
        get() = _binding ?: throw IllegalStateException("Binding only valid between onCreateView and onDestroyView")

    private lateinit var targetPackageName: String
    private lateinit var policyBinder: AppControlSheetPolicyBinder
    private lateinit var scheduleBinder: AppControlSheetScheduleBinder
    private lateinit var inlineShieldsBinder: AppControlSheetInlineShieldsBinder
    private var lastBoundPillSignature: String? = null
    private var hasInitializedExpansion: Boolean = false
    private var isDailyTimerExpanded: Boolean = false
    private var isScheduleExpanded: Boolean = false
    private var isAdvancedExpanded: Boolean = false
    private var pendingCooldownMinutes: Int? = null
    private var pendingDailyMinutes: Int? = null
    private var pendingMaxSessionMinutes: Int? = null
    private var pendingScheduleJson: String? = null
    private var pendingHasScheduleDraft: Boolean = false
    private var discardDialog: AlertDialog? = null
    private var allowImmediateDismiss: Boolean = false
    private var remoteSheetBehaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null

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
                com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode.fromWireValue(
                    viewModel.uiState.value.guardianLockedTargets[targetId]
                )
            },
            onModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        if (!viewModel.uiState.value.isLocalMode) {
            viewModel.beginRemoteSheetSession(targetPackageName)
            setupRemoteBackAndCancelGuard()
        }
        if (viewModel.uiState.value.isLocalMode) {
            pendingCooldownMinutes = savedInstanceState?.getInt(STATE_PENDING_COOLDOWN_MINUTES, -1)?.takeIf { it > 0 }
            pendingDailyMinutes = savedInstanceState?.getInt(STATE_PENDING_DAILY_MINUTES, -1)?.takeIf { it > 0 }
            pendingMaxSessionMinutes = savedInstanceState?.getInt(STATE_PENDING_MAX_SESSION_MINUTES, -1)?.takeIf { it > 0 }
            pendingScheduleJson = savedInstanceState?.getString(STATE_PENDING_SCHEDULE_JSON)
            pendingHasScheduleDraft = savedInstanceState?.getBoolean(STATE_PENDING_HAS_SCHEDULE_DRAFT, false) == true
            optionLockHelper.observeLockStoreUpdates()
            optionLockHelper.registerSaveChainHandler(
                "req_sheet_unsuspend_$targetPackageName",
                SelfControlSection.APP_MANAGER
            ) {
                viewModel.uiState.value.allOverviews
                    .firstOrNull { it.packageName == targetPackageName }
                    ?.let { showQuickUnsuspendConfirmation(it) }
            }
            optionLockHelper.registerSaveChainExitHandler("req_sheet_unsuspend_$targetPackageName") {
                dismissAllowingStateLoss()
            }
            optionLockHelper.registerSaveChainHandler(
                "req_sheet_cooldown_$targetPackageName",
                SelfControlSection.APP_MANAGER
            ) {
                pendingCooldownMinutes?.let { mins ->
                    pendingCooldownMinutes = null
                    viewModel.commitLocalSessionCooldownMinutes(mins, ::showInstantSaveFeedback)
                }
            }
            optionLockHelper.registerSaveChainDeniedHandler("req_sheet_cooldown_$targetPackageName") {
                pendingCooldownMinutes = null
            }
            optionLockHelper.registerSaveChainExitHandler("req_sheet_cooldown_$targetPackageName") {
                pendingCooldownMinutes = null
                dismissAllowingStateLoss()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_cooldown_$targetPackageName") {
                pendingCooldownMinutes?.let { mins ->
                    pendingCooldownMinutes = null
                    viewModel.commitLocalSessionCooldownMinutes(mins, ::showInstantSaveFeedback)
                }
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_cooldown_$targetPackageName") {
                pendingCooldownMinutes = null
                resyncDailyTimerUi()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_daily_$targetPackageName") {
                pendingDailyMinutes?.let { mins ->
                    pendingDailyMinutes = null
                    viewModel.commitLocalDailyLimitMinutes(targetPackageName, mins, ::showInstantSaveFeedback)
                }
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_daily_$targetPackageName") {
                pendingDailyMinutes = null
                resyncDailyTimerUi()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_session_$targetPackageName") {
                pendingMaxSessionMinutes?.let { mins ->
                    pendingMaxSessionMinutes = null
                    viewModel.commitLocalMaxSessionMinutes(targetPackageName, mins, ::showInstantSaveFeedback)
                }
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_session_$targetPackageName") {
                pendingMaxSessionMinutes = null
                resyncDailyTimerUi()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_schedule_$targetPackageName") {
                if (pendingHasScheduleDraft) {
                    val json = pendingScheduleJson
                    pendingHasScheduleDraft = false
                    pendingScheduleJson = null
                    val windows = json?.let {
                        runCatching {
                            AppScheduleConfig.fromJson(JSONObject(it)).appSchedules[targetPackageName]
                        }.getOrNull()
                    }.orEmpty()
                    viewModel.commitLocalAppScheduleWindows(targetPackageName, windows, ::showInstantSaveFeedback)
                }
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_schedule_$targetPackageName") {
                pendingHasScheduleDraft = false
                pendingScheduleJson = null
                resyncSheetUi()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_freeze_$targetPackageName") {
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(
                    LockTargetIds.appFreeze247(targetPackageName)
                )
                viewModel.commitLocalFreeze247(targetPackageName, true, ::showInstantSaveFeedback)
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_freeze_$targetPackageName") {
                resyncSheetUi()
            }
            optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_protect_$targetPackageName") {
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(
                    LockTargetIds.appProtect(targetPackageName)
                )
                viewModel.commitLocalProtectedApp(targetPackageName, true, ::showInstantSaveFeedback)
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_protect_$targetPackageName") {
                resyncSheetUi()
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }

        policyBinder = AppControlSheetPolicyBinder(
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
                allowImmediateDismiss = true
                dismiss()
            },
            onQuickUnsuspendIntercept = { overview, allow ->
                val state = viewModel.uiState.value
                if (!state.isLocalMode) {
                    allow()
                } else {
                    val requiredTargets = linkedSetOf(LockTargetIds.appFreeze247(overview.packageName))
                    if (overview.isApprovalPending || overview.isApprovalRejected) {
                        if (!SelfControlAccessGateRegistry.isSectionPermitted(
                                requireContext(),
                                SelfControlSection.NEW_APPS
                            )
                        ) {
                            HisnFeedback.show(
                                anchorContainer = binding.root,
                                messageRes = R.string.self_control_section_locked_by_guardian,
                                severity = HisnFeedback.Severity.WARNING,
                                anchorView = binding.cardSheetFooter
                            )
                            return@AppControlSheetPolicyBinder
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
                        ) {
                            allow()
                        }
                    }
                }
            },
            onRuleWeakeningIntercept = { targetId, reqKey, onRevert, onAllowed ->
                interceptPerAppWeakening(targetId, reqKey, onRevert, onAllowed)
            },
            onRuleStrengtheningIntercept = { targetId, reqKey, onRevert, onAllowed ->
                interceptPerAppStrengthening(targetId, reqKey, onRevert, onAllowed)
            },
            onCurfewWeakeningIntercept = { pkg, desiredWhitelist, desiredVpnBypass, reqKey, onRevert, onAllowed ->
                interceptCurfewWeakening(pkg, desiredWhitelist, desiredVpnBypass, reqKey, onRevert, onAllowed)
            },
            onRuleStrengthened = { targetId ->
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(targetId)
            },
            onResyncUi = ::resyncSheetUi,
            onInstantSaveResult = ::showInstantSaveFeedback
        )
        scheduleBinder = AppControlSheetScheduleBinder(
            viewModel = viewModel,
            fragmentManager = childFragmentManager,
            onApplyScheduleWindows = ::applyScheduleWindowsWithLockCheck
        )
        inlineShieldsBinder = AppControlSheetInlineShieldsBinder(
            viewModel = viewModel,
            onRuleWeakeningIntercept = { targetId, reqKey, onRevert, onAllowed ->
                interceptPerAppWeakening(targetId, reqKey, onRevert, onAllowed)
            },
            onRuleStrengthened = { targetId ->
                (activity as? RemoteAppManagerActivity)?.clearTargetAuthorizedInDraft(targetId)
            },
            onResyncUi = ::resyncSheetUi,
            onInstantSaveResult = ::showInstantSaveFeedback
        )

        setupStaticChipLabels()
        setupFragmentResultListeners()
        setupClickListeners()
        observeUiState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingCooldownMinutes?.let { outState.putInt(STATE_PENDING_COOLDOWN_MINUTES, it) }
        pendingDailyMinutes?.let { outState.putInt(STATE_PENDING_DAILY_MINUTES, it) }
        pendingMaxSessionMinutes?.let { outState.putInt(STATE_PENDING_MAX_SESSION_MINUTES, it) }
        outState.putBoolean(STATE_PENDING_HAS_SCHEDULE_DRAFT, pendingHasScheduleDraft)
        pendingScheduleJson?.let { outState.putString(STATE_PENDING_SCHEDULE_JSON, it) }
        if (::optionLockHelper.isInitialized && viewModel.uiState.value.isLocalMode) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::optionLockHelper.isInitialized && viewModel.uiState.value.isLocalMode) {
            optionLockHelper.refreshAllAttachedPills()
        } else if (::guardianOptionLockHelper.isInitialized && !viewModel.uiState.value.isLocalMode) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    private fun interceptPerAppWeakening(
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        val state = viewModel.uiState.value
        if (!state.isLocalMode ||
            !lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)
        ) {
            onAllowed()
            return
        }
        onRevert()
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.APP_MANAGER,
            requestKey = reqKey
        ) {
            onAllowed()
        }
    }

    private fun interceptPerAppStrengthening(
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        val state = viewModel.uiState.value
        if (!state.isLocalMode ||
            !lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)
        ) {
            onAllowed()
            return
        }
        optionLockHelper.interceptStrengtheningAction(
            targetId = targetId,
            section = SelfControlSection.APP_MANAGER,
            requestKey = reqKey,
            onDenied = onRevert,
            onAllowed = onAllowed
        )
    }

    private fun interceptCurfewWeakening(
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        val state = viewModel.uiState.value
        val targetId = LockTargetIds.appCurfewAllow(packageName)
        if (!state.isLocalMode ||
            !lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)
        ) {
            onAllowed()
            return
        }
        onRevert()
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.APP_MANAGER,
            requestKey = reqKey
        ) {
            onAllowed()
        }
    }

    private fun showInstantSaveFeedback(outcome: LocalInstantSaveOutcome) {
        val b = _binding ?: return
        if (!isAdded) return
        when (outcome.status) {
            LocalInstantSaveStatus.SAVED -> {
                HisnFeedback.show(
                    anchorContainer = b.root,
                    messageRes = R.string.app_control_saved_instant,
                    severity = HisnFeedback.Severity.SUCCESS,
                    anchorView = b.cardSheetFooter
                )
            }
            LocalInstantSaveStatus.NO_OP -> Unit
            LocalInstantSaveStatus.REJECTED_WITH_MESSAGE -> {
                resyncSheetUi()
                when {
                    outcome.errorMessage != null -> HisnFeedback.show(
                        anchorContainer = b.root,
                        message = outcome.errorMessage,
                        severity = HisnFeedback.Severity.WARNING,
                        anchorView = b.cardSheetFooter
                    )
                    outcome.errorResId != null -> HisnFeedback.show(
                        anchorContainer = b.root,
                        messageRes = outcome.errorResId,
                        severity = HisnFeedback.Severity.WARNING,
                        anchorView = b.cardSheetFooter
                    )
                }
            }
            LocalInstantSaveStatus.FAILED_PERSIST -> {
                resyncSheetUi()
                HisnFeedback.show(
                    anchorContainer = b.root,
                    messageRes = outcome.errorResId ?: R.string.toast_app_manager_save_failed,
                    severity = HisnFeedback.Severity.ERROR,
                    anchorView = b.cardSheetFooter
                )
            }
        }
    }

    private fun applyDailyLimitWithLockCheck(mins: Int?) {
        val state = viewModel.uiState.value
        val initialLimit = state.initialAppTimersMinutes[targetPackageName]
        val isWeakening = state.isLocalMode && initialLimit != null && (mins == null || mins > initialLimit)
        val isStrengthening = state.isLocalMode && !isWeakening && mins != null && (initialLimit == null || mins < initialLimit)
        val targetId = LockTargetIds.appDailyTimer(targetPackageName)
        val apply = {
            if (state.isLocalMode) {
                viewModel.commitLocalDailyLimitMinutes(targetPackageName, mins, ::showInstantSaveFeedback)
            } else {
                viewModel.setDailyLimitMinutes(targetPackageName, mins)
            }
        }
        if (isWeakening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            resyncDailyTimerUi()
            optionLockHelper.interceptWeakeningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_daily_$targetPackageName"
            ) {
                apply()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            pendingDailyMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_daily_$targetPackageName",
                onDenied = {
                    pendingDailyMinutes = null
                    resyncDailyTimerUi()
                },
                onAllowed = {
                    pendingDailyMinutes = null
                    apply()
                }
            )
        } else {
            apply()
        }
    }

    private fun applyMaxSessionWithLockCheck(mins: Int?) {
        val state = viewModel.uiState.value
        val initialSession = state.initialMaxSessionMinutes[targetPackageName]
        val isWeakening = state.isLocalMode && initialSession != null && (mins == null || mins > initialSession)
        val isStrengthening = state.isLocalMode && !isWeakening && mins != null && (initialSession == null || mins < initialSession)
        val targetId = LockTargetIds.appSessionLimit(targetPackageName)
        val apply = {
            if (state.isLocalMode) {
                viewModel.commitLocalMaxSessionMinutes(targetPackageName, mins, ::showInstantSaveFeedback)
            } else {
                viewModel.setMaxSessionMinutes(targetPackageName, mins)
            }
        }
        if (isWeakening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            resyncDailyTimerUi()
            optionLockHelper.interceptWeakeningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_session_$targetPackageName"
            ) {
                apply()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            pendingMaxSessionMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_session_$targetPackageName",
                onDenied = {
                    pendingMaxSessionMinutes = null
                    resyncDailyTimerUi()
                },
                onAllowed = {
                    pendingMaxSessionMinutes = null
                    apply()
                }
            )
        } else {
            apply()
        }
    }

    private fun applySessionCooldownWithLockCheck(mins: Int) {
        if (mins !in AppTimerConfig.MIN_SESSION_COOLDOWN_MINUTES..AppTimerConfig.MAX_SESSION_COOLDOWN_MINUTES) {
            _binding?.let { b ->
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
                LockTargetIds.appSessionLimit(targetPackageName)
            ).filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }.toSet()
        } else {
            emptySet()
        }
        if (lockedTargets.isNotEmpty()) {
            pendingCooldownMinutes = mins
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = lockedTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_cooldown_$targetPackageName",
                onDenied = { pendingCooldownMinutes = null },
                onExitRequested = {
                    pendingCooldownMinutes = null
                    dismissAllowingStateLoss()
                }
            ) {
                pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, ::showInstantSaveFeedback)
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_SESSION_COOLDOWN, state.currentPolicy)) {
            pendingCooldownMinutes = mins
            optionLockHelper.interceptStrengtheningAction(
                targetId = LockTargetIds.APP_SESSION_COOLDOWN,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_cooldown_$targetPackageName",
                onDenied = {
                    pendingCooldownMinutes = null
                    resyncDailyTimerUi()
                }
            ) {
                pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, ::showInstantSaveFeedback)
            }
        } else {
            viewModel.commitLocalSessionCooldownMinutes(mins, ::showInstantSaveFeedback)
        }
    }

    private fun applyScheduleWindowsWithLockCheck(
        packageName: String,
        updatedWindows: List<AppScheduleWindow>,
        onRevert: () -> Unit,
        onAccepted: () -> Unit
    ) {
        val state = viewModel.uiState.value
        val targetId = LockTargetIds.appSchedule(packageName)
        if (!state.isLocalMode) {
            viewModel.setAppScheduleWindows(packageName, updatedWindows)
            onAccepted()
            return
        }
        val base = state.currentPolicy
        val initBundle = base.copy(appScheduleConfig = base.appScheduleConfig.copy(appSchedules = state.initialAppSchedules))
        val draftMap = state.appSchedules.toMutableMap().apply {
            if (updatedWindows.isEmpty()) remove(packageName) else put(packageName, updatedWindows)
        }
        val draftBundle = base.copy(appScheduleConfig = base.appScheduleConfig.copy(appSchedules = draftMap))
        val isWeakening = targetId in PolicyWeakeningDiffEvaluator.evaluateAppControls(initBundle, draftBundle)
        val isStrengthening = !isWeakening &&
            targetId in PolicyWeakeningDiffEvaluator.evaluateAppControls(draftBundle, initBundle)
        val commitLocal = {
            viewModel.commitLocalAppScheduleWindows(packageName, updatedWindows) { outcome ->
                when (outcome.status) {
                    LocalInstantSaveStatus.SAVED, LocalInstantSaveStatus.NO_OP -> onAccepted()
                    LocalInstantSaveStatus.REJECTED_WITH_MESSAGE, LocalInstantSaveStatus.FAILED_PERSIST -> onRevert()
                }
                showInstantSaveFeedback(outcome)
            }
        }
        if (isWeakening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            onRevert()
            optionLockHelper.interceptWeakeningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_schedule_$packageName"
            ) {
                commitLocal()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            pendingHasScheduleDraft = true
            pendingScheduleJson = AppScheduleConfig(
                appSchedules = mapOf(packageName to updatedWindows)
            ).toJson().toString()
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_schedule_$packageName",
                onDenied = {
                    pendingHasScheduleDraft = false
                    pendingScheduleJson = null
                    onRevert()
                },
                onAllowed = {
                    pendingHasScheduleDraft = false
                    pendingScheduleJson = null
                    commitLocal()
                }
            )
        } else {
            commitLocal()
        }
    }

    private fun resyncSheetUi() {
        if (_binding == null || !isAdded) return
        val latestState = viewModel.uiState.value
        val overview = latestState.allOverviews.firstOrNull { it.packageName == targetPackageName } ?: return
        bindOverview(overview, latestState)
    }

    private fun resyncDailyTimerUi() {
        val b = _binding ?: return
        val latestState = viewModel.uiState.value
        latestState.allOverviews
            .firstOrNull { it.packageName == targetPackageName }
            ?.let { bindDailyTimer(it, latestState) }
        b.root.postInvalidate()
    }

    override fun onStart() {
        super.onStart()
        attachRemoteTouchAndDragGuards()
    }

    private fun setupRemoteBackAndCancelGuard() {
        val currentDialog = dialog ?: return
        currentDialog.setOnKeyListener { _, keyCode, event ->
            if (!viewModel.uiState.value.isLocalMode &&
                keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                viewModel.hasRemoteSheetDraftChanges(targetPackageName)
            ) {
                showDiscardRemoteSheetDialog()
                true
            } else {
                false
            }
        }
    }

    private fun attachRemoteTouchAndDragGuards() {
        val currentDialog = dialog ?: return
        currentDialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
            ?.setOnClickListener {
                if (!viewModel.uiState.value.isLocalMode &&
                    !allowImmediateDismiss &&
                    viewModel.hasRemoteSheetDraftChanges(targetPackageName)
                ) {
                    showDiscardRemoteSheetDialog()
                } else if (isCancelable) {
                    currentDialog.cancel()
                }
            }
        val behavior = (currentDialog as? BottomSheetDialog)?.behavior ?: return
        remoteSheetBehaviorCallback?.let { behavior.removeBottomSheetCallback(it) }
        val callback = object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (!viewModel.uiState.value.isLocalMode &&
                    !allowImmediateDismiss &&
                    viewModel.hasRemoteSheetDraftChanges(targetPackageName) &&
                    newState == BottomSheetBehavior.STATE_HIDDEN
                ) {
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                    showDiscardRemoteSheetDialog()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        }
        remoteSheetBehaviorCallback = callback
        behavior.addBottomSheetCallback(callback)
    }

    override fun onCancel(dialog: DialogInterface) {
        if (!viewModel.uiState.value.isLocalMode &&
            !allowImmediateDismiss &&
            viewModel.hasRemoteSheetDraftChanges(targetPackageName)
        ) {
            showDiscardRemoteSheetDialog()
            return
        }
        super.onCancel(dialog)
    }

    private fun showDiscardRemoteSheetDialog() {
        val act = activity ?: return
        if (!isAdded || act.isFinishing || act.isDestroyed) return
        if (discardDialog?.isShowing == true) return
        discardDialog = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.dialog_unsaved_changes_title)
            .setMessage(R.string.dialog_unsaved_changes_msg)
            .setPositiveButton(R.string.btn_discard_changes) { d, _ ->
                d.dismiss()
                viewModel.discardRemoteSheetSession(targetPackageName)
                allowImmediateDismiss = true
                dismissAllowingStateLoss()
            }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .setOnDismissListener { discardDialog = null }
            .show()
    }

    override fun onDestroyView() {
        remoteSheetBehaviorCallback?.let { cb ->
            (dialog as? BottomSheetDialog)?.behavior?.removeBottomSheetCallback(cb)
        }
        remoteSheetBehaviorCallback = null
        discardDialog?.dismiss()
        discardDialog = null
        AppIconResolver.cancelLoad(binding.ivSheetAppIcon)
        _binding = null
        super.onDestroyView()
    }

    private fun setupStaticChipLabels() {
        val b = binding
        b.chipTimer15m.text = getString(R.string.app_timer_chip_minutes, 15)
        b.chipTimer30m.text = getString(R.string.app_timer_chip_minutes, 30)
        b.chipTimer45m.text = getString(R.string.app_timer_chip_minutes, 45)
        b.chipTimer60m.text = getString(R.string.app_timer_chip_minutes, 60)
        b.chipSession10m.text = getString(R.string.app_timer_chip_minutes, 10)
        b.chipSession15m.text = getString(R.string.app_timer_chip_minutes, 15)
        b.chipSession20m.text = getString(R.string.app_timer_chip_minutes, 20)
        b.chipSession30m.text = getString(R.string.app_timer_chip_minutes, 30)
    }

    private fun setupFragmentResultListeners() {
        childFragmentManager.setFragmentResultListener(REQ_CUSTOM_LIMIT, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in AppTimerConfig.MIN_LIMIT_MINUTES..AppTimerConfig.MAX_LIMIT_MINUTES) {
                    applyDailyLimitWithLockCheck(mins)
                }
            }
            // Always re-sync chips (handles cancel, invalid input, floor violation, lock, or unchanged limit).
            resyncDailyTimerUi()
        }

        childFragmentManager.setFragmentResultListener(REQ_SESSION_COOLDOWN, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null) {
                    applySessionCooldownWithLockCheck(mins)
                }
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
            allowImmediateDismiss = true
            dismiss()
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
        binding.chipTimerUnlimited.setOnClickListener { applyDailyLimitWithLockCheck(null) }
        binding.chipTimer15m.setOnClickListener { applyDailyLimitWithLockCheck(15) }
        binding.chipTimer30m.setOnClickListener { applyDailyLimitWithLockCheck(30) }
        binding.chipTimer45m.setOnClickListener { applyDailyLimitWithLockCheck(45) }
        binding.chipTimer60m.setOnClickListener { applyDailyLimitWithLockCheck(60) }
        binding.chipTimerCustom.setOnClickListener { showCustomLimitDialog() }
        binding.chipSessionOff.setOnClickListener { applyMaxSessionWithLockCheck(null) }
        binding.chipSession10m.setOnClickListener { applyMaxSessionWithLockCheck(10) }
        binding.chipSession15m.setOnClickListener { applyMaxSessionWithLockCheck(15) }
        binding.chipSession20m.setOnClickListener { applyMaxSessionWithLockCheck(20) }
        binding.chipSession30m.setOnClickListener { applyMaxSessionWithLockCheck(30) }
        binding.tvAppCooldownQuickLink.setOnClickListener { showSessionCooldownDialog() }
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
            isCancelable = true
        } else {
            val sheetDirty = viewModel.hasRemoteSheetDraftChanges(overview.packageName)
            b.btnSheetDone.setText(
                if (sheetDirty) R.string.app_control_btn_apply_draft else R.string.app_control_btn_close
            )
            isCancelable = !sheetDirty
        }

        AppIconResolver.loadIcon(
            imageView = b.ivSheetAppIcon,
            packageName = overview.packageName,
            appName = overview.appName,
            isLocalMode = state.isLocalMode
        )

        if (!hasInitializedExpansion) {
            hasInitializedExpansion = true
            isDailyTimerExpanded = overview.dailyLimitMinutes != null ||
                state.maxSessionMinutes[overview.packageName] != null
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
        bindDailyTimer(overview, state)
        scheduleBinder.bindSchedule(b, overview, state)
        inlineShieldsBinder.bindInlinePageShield(b, overview, state) {
            policyBinder.openPageShieldSettings(requireContext(), state)
        }
        inlineShieldsBinder.bindWaqfaToggle(b, overview, state) {
            policyBinder.openWaqfaSettings(requireContext(), state)
        }
        policyBinder.bindRuleSwitches(b, overview, state)
        inlineShieldsBinder.bindAdvancedSection(b, overview, state)
        bindPerAppLockPills(b, overview, state)
    }

    private fun applyAccordionState(animate: Boolean) {
        val b = _binding ?: return
        if (animate) {
            TransitionManager.beginDelayedTransition(b.layoutSheetContent)
        }
        b.layoutDailyTimerContent.isVisible = isDailyTimerExpanded
        b.layoutScheduleContent.isVisible = isScheduleExpanded
        b.layoutAdvancedContent.isVisible = isAdvancedExpanded
        val dur = if (animate) 180L else 0L
        b.ivChevronDailyTimer.animate().rotation(if (isDailyTimerExpanded) 180f else 0f).setDuration(dur).start()
        b.ivChevronSchedule.animate().rotation(if (isScheduleExpanded) 180f else 0f).setDuration(dur).start()
        b.ivChevronAdvanced.animate().rotation(if (isAdvancedExpanded) 180f else 0f).setDuration(dur).start()
    }

    private fun bindPerAppLockPills(
        b: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val pills: List<Triple<HisnLockPillView, String, Boolean>> = listOf(
            Triple(b.pillLockAppFreeze247, LockTargetIds.appFreeze247(overview.packageName), false),
            Triple(b.pillLockAppDailyTimer, LockTargetIds.appDailyTimer(overview.packageName), overview.isDailyLimitLockedByGuardian),
            Triple(b.pillLockAppSessionLimit, LockTargetIds.appSessionLimit(overview.packageName), overview.isDailyLimitLockedByGuardian),
            Triple(b.pillLockAppSchedule, LockTargetIds.appSchedule(overview.packageName), overview.isScheduleLockedByGuardian),
            Triple(b.pillLockAppCurfewAllow, LockTargetIds.appCurfewAllow(overview.packageName), false),
            Triple(b.pillLockAppProtect, LockTargetIds.appProtect(overview.packageName), false)
        )
        if (!state.isLocalMode) {
            val remoteSig = "remote|${overview.packageName}|${state.guardianLockedTargets.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"
            if (remoteSig == lastBoundPillSignature) return
            lastBoundPillSignature = remoteSig
            val ctx = requireContext()
            pills.forEach { (pill, targetId, _) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId),
                    isCompactIconOnly = true
                )
            }
            return
        }
        val sig = "${overview.packageName}|${overview.isDailyLimitLockedByGuardian}|${overview.isScheduleLockedByGuardian}"
        pills.forEach { (pill, targetId, guardianLocked) ->
            pill.isVisible = true
            val isLocked = guardianLocked || lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)
            pill.alpha = if (isLocked) 1.0f else 0.45f
        }
        if (sig == lastBoundPillSignature) return
        lastBoundPillSignature = sig
        val ctx = requireContext()
        pills.forEach { (pill, targetId, guardianLocked) ->
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId),
                section = SelfControlSection.APP_MANAGER,
                isGuardianLocked = guardianLocked,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
    }

    private fun bindDailyTimer(overview: ManagedAppOverview, state: RemoteAppManagerUiState) {
        val b = binding
        val ctx = requireContext()
        val isEditable = (state.isLocalMode || !state.isPolicyLoadFailed) &&
            !state.isSaving && !state.isLoading && !state.isRepairing
        val lockedAll = overview.isDailyLimitLockedByGuardian
        val floor = overview.guardianFloorLimitMinutes

        when {
            lockedAll -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = getString(R.string.app_timer_locked_by_guardian)
            }
            floor != null -> {
                b.tvSheetTimerPolicyHint.visibility = View.VISIBLE
                b.tvSheetTimerPolicyHint.text = getString(R.string.app_timer_monotonic_floor_hint, floor)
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
            getString(R.string.app_timer_chip_minutes, limit)
        } else {
            getString(R.string.app_timer_chip_custom)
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
            b.tvAppCooldownQuickLink.text = getString(
                R.string.app_control_cooldown_quick_link,
                state.sessionCooldownMinutes
            )
            val canEditCooldown = isEditable && !lockedAll
            b.tvAppCooldownQuickLink.isEnabled = canEditCooldown
            b.tvAppCooldownQuickLink.alpha = if (canEditCooldown) 1.0f else 0.45f
        }

        b.tvDailyTimerRowSummary.text = when {
            limit != null && sessionLimit != null -> getString(R.string.app_sheet_time_summary_both, limit, sessionLimit)
            limit != null -> getString(R.string.app_sheet_time_summary_daily, limit)
            sessionLimit != null -> getString(R.string.app_sheet_time_summary_session, sessionLimit)
            else -> getString(R.string.app_sheet_row_time_none)
        }
    }

    private fun applyChipAvailability(chip: Chip, enabled: Boolean) {
        chip.isEnabled = enabled
        chip.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun showSessionCooldownDialog() {
        val current = viewModel.uiState.value.sessionCooldownMinutes
        childFragmentManager.showSafely(TAG_SESSION_COOLDOWN) {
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
        childFragmentManager.showSafely(TAG_CUSTOM_LIMIT) {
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
                positiveRes = R.string.btn_unsuspend_action,
                negativeRes = android.R.string.cancel,
                payload = bundleOf(ARG_PACKAGE_NAME to overview.packageName)
            )
        }
    }

    companion object {
        const val TAG = "AppControlBottomSheet"
        private const val ARG_PACKAGE_NAME = "arg_package_name"
        private const val REQ_CUSTOM_LIMIT = "req_app_timer_custom_limit"
        private const val TAG_CUSTOM_LIMIT = "tag_app_timer_custom_limit"
        private const val REQ_SESSION_COOLDOWN = "req_app_session_cooldown"
        private const val TAG_SESSION_COOLDOWN = "tag_app_session_cooldown"
        private const val STATE_PENDING_COOLDOWN_MINUTES = "state_pending_cooldown_minutes"
        private const val STATE_PENDING_DAILY_MINUTES = "state_pending_daily_minutes"
        private const val STATE_PENDING_MAX_SESSION_MINUTES = "state_pending_max_session_minutes"
        private const val STATE_PENDING_SCHEDULE_JSON = "state_pending_schedule_json"
        private const val STATE_PENDING_HAS_SCHEDULE_DRAFT = "state_pending_has_schedule_draft"
        private const val REQ_CONFIRM_UNSUSPEND = "req_sheet_quick_unsuspend"
        private const val TAG_CONFIRM_UNSUSPEND = "tag_sheet_quick_unsuspend"

        fun newInstance(packageName: String): AppControlBottomSheet {
            return AppControlBottomSheet().apply {
                arguments = bundleOf(ARG_PACKAGE_NAME to packageName)
            }
        }
    }
}
