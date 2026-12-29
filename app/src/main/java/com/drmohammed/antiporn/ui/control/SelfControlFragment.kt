package com.drmohammed.antiporn.ui.control

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsActivity
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.FragmentSelfControlBinding
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.common.FloatingNavInsets
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.settings.AiShieldSettingsBottomSheet
import com.drmohammed.antiporn.ui.settings.SettingsFragment
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.model.LockScope
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsRenderer
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Self-Control Hub Fragment organized into 4 semantic groups with off-main-thread
 * live status summaries, anti-truncation tile layouts, hidden-when-unlocked lock pills,
 * Key Vault navigation, and active Fortress / Night Curfew unlock controls.
 */
class SelfControlFragment : Fragment() {

    private var _binding: FragmentSelfControlBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val selfControlViewModel: SelfControlViewModel by viewModel()
    private val selfControlGuard: SelfControlGuard by inject()
    private val lockStore: SelfControlLockStore by inject()
    private val policyRepository: com.drmohammed.antiporn.data.repository.PolicyRepository by inject()
    private var approvalsViewBinder: SelfControlApprovalsViewBinder? = null
    private var activeModesViewBinder: SelfControlActiveModesViewBinder? = null
    private var quickActionsBinder: SelfControlQuickActionsBinder? = null
    private var optionLockHelper: SelfControlOptionLockHelper? = null
    private var lastLockState: Boolean? = null
    private var lastRenderedApprovalsCount: Int? = null
    private var lastPageLockPermissionsKey: String? = null
    private var lastRenderedInFlightApprovals: Set<String> = emptySet()
    private var lastTileClickTime = 0L
    private var lastLockFlowClickElapsedMs = 0L
    private var previewBannerJob: Job? = null

    private val subScreenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) selfControlViewModel.checkGateAndRefresh()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FragmentSelfControlBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FloatingNavInsets.bindScrollClearance(this, binding.scrollSelfControl, binding.layoutSelfControlLocked)
        initViews(savedInstanceState)
        registerPersistentResultListeners(savedInstanceState)
        setupListeners()
        observeViewModel()
        updatePreviewBanner()
    }

    private fun updatePreviewBanner() {
        val appCtx = context?.applicationContext ?: return
        val vLifecycle = viewLifecycleOwnerLiveData.value ?: return
        previewBannerJob?.cancel()
        previewBannerJob = vLifecycle.lifecycleScope.launch {
            val isPreviewMode = withContext(Dispatchers.IO) {
                !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.isDeviceOwner(appCtx)
            }
            val b = _binding ?: return@launch
            if (!isAdded) return@launch
            b.cardSelfControlPreviewBanner.isVisible = isPreviewMode
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        optionLockHelper?.exportPendingUnlocks(outState)
        quickActionsBinder?.saveInstanceState(outState)
        activeModesViewBinder?.exportPendingFlows(outState)
        approvalsViewBinder?.exportPendingState(outState)
        allGateRequestKeys().forEach { key ->
            selfControlGuard.exportPendingFlow(key)?.let {
                outState.putBundle("$KEY_PENDING_GUARD_PREFIX$key", it)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            selfControlGuard.revokeVerifiedAccess()
            selfControlViewModel.checkGateAndRefresh()
            syncLockCardUi()
            quickActionsBinder?.refreshLockWallPrompt()
            sweepExpiredTimeLocksAsync()
            updatePreviewBanner()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            selfControlViewModel.checkGateAndRefresh()
            syncLockCardUi()
            quickActionsBinder?.refreshLockWallPrompt()
            sweepExpiredTimeLocksAsync()
            updatePreviewBanner()
        } else {
            flushDeferredRejectionsAndDismissUndo()
        }
    }

    override fun onStop() {
        super.onStop()
        flushDeferredRejectionsAndDismissUndo()
    }

    private fun flushDeferredRejectionsAndDismissUndo() {
        if (selfControlViewModel.hasPendingDeferredRejections()) {
            HisnFeedback.dismissActive()
        }
        selfControlViewModel.flushPendingRejections()
    }

    private fun sweepExpiredTimeLocksAsync() {
        val vLifecycle = viewLifecycleOwnerLiveData.value ?: return
        vLifecycle.lifecycleScope.launch {
            val expired = withContext(Dispatchers.IO) {
                lockStore.clearExpiredTimeLockIfElapsed()
            }
            if (expired && isAdded && _binding != null) {
                syncLockCardUi()
            }
        }
    }

    private fun observeViewModel() {
        var lastLockVersion = lockStore.stateVersion.value
        var lastGrantVersion = lockStore.guardianApprovalGrantStore?.stateVersion?.value ?: 0L
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { selfControlViewModel.uiState.collect { render(it) } }
                launch {
                    while (isActive) {
                        val hasFortress = selfControlViewModel.uiState.value.activeModesSnapshot.activeFortress != null
                        delay(if (hasFortress) 1_000L else 5_000L)
                        if (!isHidden) {
                            selfControlViewModel.refreshActiveModesSnapshot()
                        }
                    }
                }
                var timeLockWatcherJob: Job = launch { scheduleNextTimeLockExpiryCheck() }
                fun onStoreMutated() {
                    if (!isAdded || _binding == null) return
                    syncLockCardUi()
                    quickActionsBinder?.refreshLockWallPrompt()
                    activeModesViewBinder?.render(selfControlViewModel.uiState.value)
                    timeLockWatcherJob.cancel()
                    timeLockWatcherJob = launch { scheduleNextTimeLockExpiryCheck() }
                }
                launch {
                    lockStore.stateVersion.collect { version ->
                        if (version != lastLockVersion) {
                            lastLockVersion = version
                            onStoreMutated()
                        }
                    }
                }
                val grantVersionFlow = lockStore.guardianApprovalGrantStore?.stateVersion
                if (grantVersionFlow != null) {
                    launch {
                        grantVersionFlow.collect { version ->
                            if (version != lastGrantVersion) {
                                lastGrantVersion = version
                                onStoreMutated()
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun scheduleNextTimeLockExpiryCheck() {
        while (viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val expired = withContext(Dispatchers.IO) {
                lockStore.clearExpiredTimeLockIfElapsed()
            }
            if (expired && isAdded && _binding != null) {
                syncLockCardUi()
            }
            val remainingMs = withContext(Dispatchers.IO) {
                lockStore.getEarliestActiveTimeLockRemainingMs()
            }
            if (remainingMs <= 0L) {
                return
            }
            delay(remainingMs.coerceIn(1_000L, 60_000L))
        }
    }

    private fun render(state: SelfControlUiState) {
        if (_binding == null) return
        updateLockState(state.isLocked)
        if (state.isLocked) return

        val policy = state.policy
        val isSupervised = policy.isSupervised || !policy.guardianUid.isNullOrBlank()
        activeModesViewBinder?.render(state)

        // Bind pre-computed off-main-thread live summaries once ready (avoid empty-string flash)
        val summaries = state.hubSummaries
        applyHubStatusSummary(binding.tvWebFilterStatus, summaries.webFilterSummary)
        applyHubStatusSummary(binding.tvAppManagerStatus, summaries.appManagerSummary)
        applyHubStatusSummary(binding.tvScreenTimeStatus, summaries.screenTimeSummary)
        applyHubStatusSummary(binding.tvFortressesStatus, summaries.fortressesSummary)
        applyHubStatusSummary(binding.tvCurfewStatus, summaries.curfewSummary)
        applyHubStatusSummary(binding.tvWaqfaStatus, summaries.waqfaSummary)
        applyHubStatusSummary(binding.tvAiShieldStatus, summaries.aiShieldSummary)
        applyHubStatusSummary(binding.tvPageShieldStatus, summaries.pageShieldSummary)
        applyHubStatusSummary(binding.tvWordShieldStatus, summaries.wordShieldSummary)
        applyHubStatusSummary(binding.tvOtherSettingsStatus, summaries.otherSettingsSummary)

        if (state.pendingApprovalsCount == 0 || (isSupervised && !policy.selfControlNewAppsAllowed)) {
            lastRenderedApprovalsCount = 0
            binding.cardPendingApps.visibility = View.GONE
            binding.tvNoPendingApps.visibility = View.GONE
        } else {
            binding.cardPendingApps.visibility = View.VISIBLE
            if (lastRenderedApprovalsCount != state.pendingApprovalsCount) {
                lastRenderedApprovalsCount = state.pendingApprovalsCount
                loadPendingApprovals()
            }
        }

        if (lastRenderedInFlightApprovals != state.inFlightApprovalPackages) {
            lastRenderedInFlightApprovals = state.inFlightApprovalPackages
            approvalsViewBinder?.updateInFlightPackages(state.inFlightApprovalPackages)
        }

        binding.tileFortresses.alpha = if (isSupervised && !policy.selfControlFortressesAllowed) 0.45f else 1f
        binding.tileCurfew.alpha = if (isSupervised && !policy.selfControlCurfewAllowed) 0.45f else 1f
        binding.tileWebFilter.alpha = if (isSupervised && !policy.selfControlWebAllowed) 0.45f else 1f
        binding.tileAppManager.alpha = if (isSupervised && !policy.selfControlAppsAllowed) 0.45f else 1f
        binding.tileWaqfa.alpha = if (isSupervised && !policy.selfControlWaqfaAllowed) 0.45f else 1f
        binding.tileAiShield.alpha = if (isSupervised && !policy.isSelfControlAllowed) 0.45f else 1f
        binding.tilePageShield.alpha = if (isSupervised && !policy.selfControlPageShieldAllowed) 0.45f else 1f
        binding.tileWordShield.alpha = if (isSupervised && !policy.selfControlWordShieldAllowed) 0.45f else 1f
        binding.tileOtherSettings.alpha = if (isSupervised && !policy.selfControlOtherSettingsAllowed) 0.45f else 1f
        binding.cardQrBarrier.alpha = if (isSupervised && !policy.selfControlLockSettingsAllowed) 0.45f else 1f

        val permissionsKey = pageLockPermissionsKey(isSupervised, policy)
        if (lastPageLockPermissionsKey != permissionsKey) {
            lastPageLockPermissionsKey = permissionsKey
            bindPageLockPills(isSupervised, policy)
            syncLockCardUi(refreshPills = false)
        }
    }

    private fun pageLockPermissionsKey(isSupervised: Boolean, policy: DevicePolicyBundle): String {
        val guardianLocksKey = policy.guardianLockedTargets.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value}" }
        return "$isSupervised:${policy.isSelfControlAllowed}:${policy.selfControlLockSettingsAllowed}:${policy.selfControlFortressesAllowed}:" +
            "${policy.selfControlCurfewAllowed}:${policy.selfControlWebAllowed}:${policy.selfControlAppsAllowed}:" +
            "${policy.selfControlWaqfaAllowed}:${policy.selfControlPageShieldAllowed}:" +
            "${policy.selfControlWordShieldAllowed}:${policy.selfControlOtherSettingsAllowed}:$guardianLocksKey"
    }

    private fun bindPageLockPills(
        isSupervised: Boolean,
        policy: DevicePolicyBundle
    ) {
        val ctx = context ?: return
        val helper = optionLockHelper ?: return
        val lockSettingsLockedByGuardian = isSupervised && !policy.selfControlLockSettingsAllowed
        val entries: List<Triple<HisnLockPillView, String, Pair<SelfControlSection, Boolean>>> = listOf(
            Triple(
                binding.pillLockFortresses,
                LockTargetIds.PAGE_FORTRESSES,
                SelfControlSection.FORTRESSES to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlFortressesAllowed))
            ),
            Triple(
                binding.pillLockCurfew,
                LockTargetIds.PAGE_CURFEW,
                SelfControlSection.CURFEW to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlCurfewAllowed))
            ),
            Triple(
                binding.pillLockWebFilter,
                LockTargetIds.PAGE_WEB_FILTER,
                SelfControlSection.WEB_FILTER to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlWebAllowed))
            ),
            Triple(
                binding.pillLockAppManager,
                LockTargetIds.PAGE_APP_MANAGER,
                SelfControlSection.APP_MANAGER to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlAppsAllowed))
            ),
            Triple(
                binding.pillLockWaqfa,
                LockTargetIds.PAGE_WAQFA,
                SelfControlSection.WAQFA to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlWaqfaAllowed))
            ),
            Triple(
                binding.pillLockPageShield,
                LockTargetIds.PAGE_PAGE_SHIELD,
                SelfControlSection.PAGE_SHIELD to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlPageShieldAllowed))
            ),
            Triple(
                binding.pillLockWordShield,
                LockTargetIds.PAGE_WORD_SHIELD,
                SelfControlSection.WORD_SHIELD to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlWordShieldAllowed))
            ),
            Triple(
                binding.pillLockOtherSettings,
                LockTargetIds.PAGE_OTHER_SETTINGS,
                SelfControlSection.OTHER_SETTINGS to (lockSettingsLockedByGuardian || (isSupervised && !policy.selfControlOtherSettingsAllowed))
            )
        )
        entries.forEach { (pill, targetId, sectionAndGuardian) ->
            helper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId),
                section = sectionAndGuardian.first,
                isGuardianLocked = sectionAndGuardian.second,
                hideWhenUnlocked = true,
                onRuleChanged = { syncLockCardUi() }
            )
        }

        // LockTargetIds currently has no AI Shield constant (matching SettingsViewModel.isAiControlLocked).
        val isAiGuardianLocked = isSupervised && !policy.isSelfControlAllowed
        binding.pillLockAiShield.bindState(
            state = if (isAiGuardianLocked) LockBadgeState.GUARDIAN_LOCKED else LockBadgeState.UNLOCKED,
            rule = null,
            hideWhenUnlocked = true
        )
    }

    private fun applyHubStatusSummary(tv: TextView, summary: String) {
        if (summary.isEmpty()) return
        tv.text = summary
        val disabledText = getString(R.string.self_control_status_disabled)
        val pendingPermText = getString(R.string.self_control_summary_saved_pending_perm)
        val previewText = getString(R.string.self_control_status_preview)
        val previewDraftText = getString(R.string.self_control_status_preview_draft)
        val colorAttr = when (summary) {
            disabledText, previewText, previewDraftText -> com.google.android.material.R.attr.colorOnSurfaceVariant
            pendingPermText -> R.attr.colorCaution
            else -> androidx.appcompat.R.attr.colorPrimary
        }
        tv.alpha = 1.0f
        tv.setTextColor(MaterialColors.getColor(tv, colorAttr))
    }

    private var lockCardBadgeJob: kotlinx.coroutines.Job? = null

    private fun syncLockCardUi(refreshPills: Boolean = true) {
        if (_binding == null) return
        if (refreshPills) {
            optionLockHelper?.refreshAllAttachedPills()
        }
        lockCardBadgeJob?.cancel()
        val vLifecycle = viewLifecycleOwnerLiveData.value ?: return
        lockCardBadgeJob = vLifecycle.lifecycleScope.launch {
            val appCtx = context?.applicationContext ?: return@launch
            val summary = withContext(Dispatchers.IO) {
                val isSupervised = runCatching {
                    com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(appCtx)
                        .getCurrentPolicy().isSupervised
                }.onFailure { error ->
                    timber.log.Timber.w(error, "Failed to read supervision state in syncLockCardUi")
                }.getOrDefault(false)
                val allLockedIds = lockStore.getAllLockedTargetIds()
                val pagesCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.PAGE }
                val optionsCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.CONTROL }
                val emergencyTypes = lockStore.getActiveEmergencyRecoveryTypes()
                val hasElapsedEmergency = emergencyTypes.any { lockStore.isEmergencyRecoveryElapsed(it) }
                val hasDelayedReady = allLockedIds.any { targetId ->
                    lockStore.getDelayedUnlockStatus(targetId) is
                        com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
                }
                val hasDelayedPending = allLockedIds.any { targetId ->
                    lockStore.getDelayedUnlockStatus(targetId) is
                        com.drmohammed.antiporn.ui.control.gate.engine.DelayedUnlockEvaluator.DelayedUnlockStatus.Pending
                }
                val hasGuardianPending = isSupervised && lockStore.guardianApprovalGrantStore
                    ?.getAllActiveStates()
                    ?.values
                    ?.any {
                        it.requestStatus == com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus.PENDING
                    } == true
                val hasGuardianReady = isSupervised && lockStore.guardianApprovalGrantStore
                    ?.getAllActiveStates()
                    ?.values
                    ?.any {
                        it.requestStatus == com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus.APPROVED &&
                            !it.grantNonce.isNullOrBlank()
                    } == true
                val badgeState = when {
                    hasElapsedEmergency || hasDelayedReady || hasGuardianReady -> 1 // Ready
                    emergencyTypes.isNotEmpty() || hasDelayedPending || hasGuardianPending -> 2 // Pending
                    else -> 0 // None
                }
                Triple(pagesCount, optionsCount, badgeState)
            }
            if (!isAdded) return@launch
            val viewBinding = _binding ?: return@launch
            val (pagesCount, optionsCount, badgeState) = summary
            val totalLocks = pagesCount + optionsCount
            viewBinding.tvSelfControlLockTitle.text = if (totalLocks > 0) {
                getString(R.string.self_control_vault_compact_title, totalLocks)
            } else {
                getString(R.string.lock_vault_title)
            }
            viewBinding.tvSelfControlLockDesc.text = SelfControlLockSettingsRenderer.formatCountsSummary(
                resources,
                pagesCount,
                optionsCount
            )
            when (badgeState) {
                1, 2 -> {
                    val isReady = badgeState == 1
                    val badge = viewBinding.layoutSelfControlLockLiveBadge
                    val bgAttr = if (isReady) R.attr.colorSuccessContainer else R.attr.colorCautionContainer
                    val fgAttr = if (isReady) R.attr.colorOnSuccessContainer else R.attr.colorOnCautionContainer
                    val iconRes = if (isReady) R.drawable.ic_lock_open_rounded else R.drawable.ic_lock_hourglass
                    val textRes = if (isReady) R.string.self_control_lock_live_ready_badge else R.string.self_control_lock_live_pending_badge
                    val bg = com.google.android.material.color.MaterialColors.getColor(badge, bgAttr)
                    val fg = com.google.android.material.color.MaterialColors.getColor(badge, fgAttr)
                    badge.backgroundTintList = android.content.res.ColorStateList.valueOf(bg)
                    viewBinding.ivSelfControlLockLiveBadgeIcon.setImageResource(iconRes)
                    viewBinding.ivSelfControlLockLiveBadgeIcon.imageTintList =
                        android.content.res.ColorStateList.valueOf(fg)
                    viewBinding.tvSelfControlLockLiveBadge.setTextColor(fg)
                    viewBinding.tvSelfControlLockLiveBadge.setText(textRes)
                    badge.isVisible = true
                }
                else -> {
                    viewBinding.layoutSelfControlLockLiveBadge.isVisible = false
                }
            }
        }
    }

    private fun updateLockState(isLocked: Boolean) {
        if (lastLockState == isLocked) return
        lastLockState = isLocked
        _binding?.let { b ->
            b.layoutSelfControlLocked.isVisible = isLocked
            b.scrollSelfControl.isVisible = !isLocked
        }
    }

    private fun initViews(savedInstanceState: Bundle?) {
        binding.toolbarSelfControl.navigationIcon = null
        binding.btnGoToAccountability.setOnClickListener {
            (activity as? MainActivity)?.navigateToTab(R.id.nav_accountability)
        }
        (activity as? AppCompatActivity)?.let { act ->
            optionLockHelper = SelfControlOptionLockHelper(
                activity = act,
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                lockStore = lockStore,
                selfControlGuard = selfControlGuard
            ).also { it.observeLockStoreUpdates() }
            approvalsViewBinder = SelfControlApprovalsViewBinder(
                activity = act,
                layoutPendingApps = binding.layoutPendingApps,
                tvNoPendingApps = binding.tvNoPendingApps,
                cardPendingApps = binding.cardPendingApps,
                onReloadRequested = { loadPendingApprovals() },
                lifecycleOwner = viewLifecycleOwner,
                selfControlGuard = selfControlGuard,
                fragmentManager = childFragmentManager,
                viewModel = selfControlViewModel
            ).also { it.restorePendingListener(savedInstanceState) }
        }
        val initialPolicy = selfControlViewModel.uiState.value.policy
        val initialSupervised = initialPolicy.isSupervised || !initialPolicy.guardianUid.isNullOrBlank()
        lastPageLockPermissionsKey = pageLockPermissionsKey(initialSupervised, initialPolicy)
        bindPageLockPills(initialSupervised, initialPolicy)
        syncLockCardUi(refreshPills = false)
        activeModesViewBinder = SelfControlActiveModesViewBinder(
            contextProvider = { context },
            activityProvider = { activity },
            bindingProvider = { _binding },
            fragmentManager = childFragmentManager,
            lifecycleOwner = viewLifecycleOwner,
            viewModel = selfControlViewModel,
            selfControlGuard = selfControlGuard,
            lockStore = lockStore,
            onEmergencyQrBypassTriggered = {
                syncLockCardUi()
            }
        ).also { it.registerListeners(savedInstanceState) }
        val act = activity as? AppCompatActivity
        val helper = optionLockHelper
        if (act != null && helper != null) {
            quickActionsBinder = SelfControlQuickActionsBinder(
                fragment = this,
                activity = act,
                bindingProvider = { _binding },
                lockStore = lockStore,
                policyRepository = policyRepository,
                viewModel = selfControlViewModel,
                optionLockHelper = helper,
                onOpenKeyVault = ::openKeyVault,
                onLaunchAppManager = { executeWithGateProtection(TAG_NAV_APPS) }
            ).also { it.bind(savedInstanceState) }
            helper.reattachPendingUnlocks(savedInstanceState)
        }
    }

    private fun setupListeners() {
        binding.btnSelfControlStartProvisioning.setOnClickListener {
            context?.let { ctx ->
                com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.launchProvisioningWizard(ctx)
            }
        }
        binding.cardQrBarrier.setOnClickListener { openKeyVault() }

        binding.tileScreenTimeProductivity.setOnClickListener {
            startActivity(Intent(requireContext(), ScreenTimeAnalyticsActivity::class.java))
        }
        binding.tileFortresses.setOnClickListener { executeWithGateProtection(TAG_NAV_FORTRESSES) }
        binding.tileCurfew.setOnClickListener { executeWithGateProtection(TAG_NAV_CURFEW) }
        binding.tileWebFilter.setOnClickListener { executeWithGateProtection(TAG_NAV_WEB) }
        binding.tileAppManager.setOnClickListener { executeWithGateProtection(TAG_NAV_APPS) }
        binding.tileWaqfa.setOnClickListener { executeWithGateProtection(TAG_NAV_WAQFA) }
        binding.tileAiShield.setOnClickListener { openAiShieldSettings() }
        binding.tilePageShield.setOnClickListener { executeWithGateProtection(TAG_NAV_PAGE_SHIELD) }
        binding.tileWordShield.setOnClickListener { executeWithGateProtection(TAG_NAV_WORD_SHIELD) }
        binding.tileOtherSettings.setOnClickListener { executeWithGateProtection(TAG_NAV_OTHER) }
    }

    private fun openAiShieldSettings() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTileClickTime < 600L) return
        lastTileClickTime = now

        val policy = selfControlViewModel.uiState.value.policy
        val isSupervised = policy.isSupervised || !policy.guardianUid.isNullOrBlank()
        if (isSupervised && !policy.isSelfControlAllowed) {
            HisnFeedback.show(
                binding.root,
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }
        // Open AiShieldSettingsBottomSheet directly (decoupled from parent fragment in Phase C Task 2.7)
        childFragmentManager.showSafely(AiShieldSettingsBottomSheet.TAG) {
            AiShieldSettingsBottomSheet.newInstance(isRemote = false)
        }
    }

    private fun openKeyVault() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLockFlowClickElapsedMs < 500L) return
        lastLockFlowClickElapsedMs = now
        if (!SelfControlAccessGateRegistry.isSectionPermitted(requireContext(), SelfControlSection.LOCK_SETTINGS)) {
            HisnFeedback.show(
                binding.root,
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }
        startActivity(Intent(requireContext(), SelfControlLockSettingsActivity::class.java))
    }

    private fun registerPersistentResultListeners(savedInstanceState: Bundle?) {
        childFragmentManager.setFragmentResultListener(
            AiShieldSettingsBottomSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            when (bundle.getString(AiShieldSettingsBottomSheet.RESULT_ACTION)) {
                AiShieldSettingsBottomSheet.ACTION_MANAGE_TARGET_APPS ->
                    executeWithGateProtection(TAG_NAV_APPS)
                AiShieldSettingsBottomSheet.ACTION_TOGGLE_AI -> {
                    val enable = bundle.getBoolean(AiShieldSettingsBottomSheet.RESULT_ENABLE_AI, false)
                    (activity as? SettingsFragment.SettingsActionListener)?.onToggleAiRequested(enable)
                }
                AiShieldSettingsBottomSheet.ACTION_REFRESH_AI_STATE -> {
                    selfControlViewModel.refreshHubSummaries()
                }
            }
        }
        allGateRequestKeys().forEach { key ->
            selfControlGuard.reattachPendingUnlock(
                activity = requireActivity(),
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                requestKey = key,
                savedPendingBundle = savedInstanceState?.getBundle("$KEY_PENDING_GUARD_PREFIX$key")
            ) { result ->
                if (result.granted) {
                    if (result.isEmergencyBypass || result.isQrEmergencyBypass) {
                        syncLockCardUi()
                    }
                    performAuthorizedAction(key)
                }
            }
        }
    }

    private fun allGateRequestKeys(): List<String> = listOf(
        TAG_NAV_FORTRESSES,
        TAG_NAV_CURFEW,
        TAG_NAV_WEB,
        TAG_NAV_APPS,
        TAG_NAV_WAQFA,
        TAG_NAV_PAGE_SHIELD,
        TAG_NAV_WORD_SHIELD,
        TAG_NAV_OTHER
    )

    private fun executeWithGateProtection(tag: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTileClickTime < 600L) return
        lastTileClickTime = now

        val policy = selfControlViewModel.uiState.value.policy
        val section = when (tag) {
            TAG_NAV_FORTRESSES -> SelfControlSection.FORTRESSES
            TAG_NAV_CURFEW -> SelfControlSection.CURFEW
            TAG_NAV_WEB -> SelfControlSection.WEB_FILTER
            TAG_NAV_APPS -> SelfControlSection.APP_MANAGER
            TAG_NAV_WAQFA -> SelfControlSection.WAQFA
            TAG_NAV_PAGE_SHIELD -> SelfControlSection.PAGE_SHIELD
            TAG_NAV_WORD_SHIELD -> SelfControlSection.WORD_SHIELD
            TAG_NAV_OTHER -> SelfControlSection.OTHER_SETTINGS
            else -> SelfControlSection.GENERAL
        }
        if (!SelfControlAccessGateRegistry.isSectionPermitted(policy, section)) {
            HisnFeedback.show(
                binding.root,
                R.string.self_control_section_locked_by_guardian,
                HisnFeedback.Severity.WARNING
            )
            return
        }

        val pageTarget = LockTargetIds.pageTargetForSection(section)
        if (pageTarget != null) {
            selfControlGuard.requireUnlockForTarget(
                activity = requireActivity(),
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                requestKey = tag,
                targetId = pageTarget,
                section = section
            ) { result ->
                if (result.granted) {
                    if (result.isEmergencyBypass || result.isQrEmergencyBypass) {
                        syncLockCardUi()
                    }
                    performAuthorizedAction(tag)
                }
            }
        } else {
            selfControlGuard.requireUnlock(
                activity = requireActivity(),
                fragmentManager = childFragmentManager,
                lifecycleOwner = viewLifecycleOwner,
                requestKey = tag,
                section = section
            ) { result ->
                if (result.granted) {
                    if (result.isEmergencyBypass || result.isQrEmergencyBypass) {
                        syncLockCardUi()
                    }
                    performAuthorizedAction(tag)
                }
            }
        }
    }

    private fun performAuthorizedAction(tag: String) {
        if (!isAdded || _binding == null) return
        val ctx = context ?: return
        when (tag) {
            TAG_NAV_FORTRESSES -> launchSubScreen(FortressesListActivity::class.java)
            TAG_NAV_CURFEW -> launchSubScreen(CurfewSettingsActivity::class.java)
            TAG_NAV_WEB -> launchSubScreen(WebFilterSettingsActivity::class.java)
            TAG_NAV_APPS -> subScreenLauncher.launch(
                Intent(ctx, RemoteAppManagerActivity::class.java)
                    .putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
            )
            TAG_NAV_WAQFA -> launchSubScreen(WaqfaSettingsActivity::class.java)
            TAG_NAV_PAGE_SHIELD -> launchSubScreen(PageShieldSettingsActivity::class.java)
            TAG_NAV_WORD_SHIELD -> launchSubScreen(WordShieldSettingsActivity::class.java)
            TAG_NAV_OTHER -> launchSubScreen(OtherSettingsActivity::class.java)
        }
    }

    private fun launchSubScreen(targetClass: Class<*>) {
        if (!isAdded || _binding == null) return
        val ctx = context ?: return
        val policy = selfControlViewModel.uiState.value.policy
        val intent = Intent(ctx, targetClass).apply {
            putExtra(CurfewSettingsActivity.EXTRA_IS_REMOTE, false)
            val jsonKey = if (targetClass == WordShieldSettingsActivity::class.java) {
                WordShieldSettingsActivity.EXTRA_POLICY_JSON
            } else {
                CurfewSettingsActivity.EXTRA_POLICY_JSON
            }
            RemotePolicyHandoffCache.writeToIntent(this, policy, jsonKey)
        }
        subScreenLauncher.launch(intent)
    }

    private var pendingApprovalsJob: kotlinx.coroutines.Job? = null

    private fun loadPendingApprovals() {
        val ctx = context?.applicationContext ?: return
        pendingApprovalsJob?.cancel()
        pendingApprovalsJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val pendingList = ApprovalRepository.getInstance(ctx).getActualLocalPendingApprovals()
            val pm = ctx.packageManager
            val items = pendingList.map { entity ->
                val appInfo = try {
                    pm.getApplicationInfo(entity.packageName, 0)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                } catch (e: Exception) {
                    timber.log.Timber.tag("SelfControlFragment").w(e, "Failed to inspect app info for %s", entity.packageName)
                    null
                }
                val appName = appInfo?.let {
                    try {
                        pm.getApplicationLabel(it).toString()
                    } catch (e: Exception) {
                        timber.log.Timber.tag("SelfControlFragment").w(e, "Failed to resolve label for %s", entity.packageName)
                        null
                    }
                }?.takeIf { it.isNotBlank() }
                    ?: entity.appName.takeIf { it.isNotBlank() && it != entity.packageName }
                    ?: ctx.getString(R.string.self_control_pending_apps_title)
                val appIcon = appInfo?.let {
                    try {
                        pm.getApplicationIcon(it)
                    } catch (e: Exception) {
                        timber.log.Timber.tag("SelfControlFragment").w(e, "Failed to load icon for %s", entity.packageName)
                        null
                    }
                }
                PendingApprovalItem(
                    packageName = entity.packageName,
                    appName = appName,
                    appIcon = appIcon,
                    requestedAt = entity.requestedAt,
                    isFallbackHidden = entity.isFallbackHidden
                )
            }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                approvalsViewBinder?.renderPendingApprovals(items)
            }
        }
    }

    override fun onDestroyView() {
        lockCardBadgeJob?.cancel()
        lockCardBadgeJob = null
        previewBannerJob?.cancel()
        previewBannerJob = null
        pendingApprovalsJob?.cancel()
        pendingApprovalsJob = null
        flushDeferredRejectionsAndDismissUndo()
        super.onDestroyView()
        lastLockState = null
        lastRenderedApprovalsCount = null
        lastPageLockPermissionsKey = null
        lastRenderedInFlightApprovals = emptySet()
        optionLockHelper = null
        quickActionsBinder?.clear()
        quickActionsBinder = null
        activeModesViewBinder?.dismiss()
        activeModesViewBinder = null
        approvalsViewBinder?.dismissDialogs()
        approvalsViewBinder = null
        _binding = null
    }

    companion object {
        private const val KEY_PENDING_GUARD_PREFIX = "pending_guard_"
        private const val TAG_NAV_FORTRESSES = "qr_nav_fortresses"
        private const val TAG_NAV_CURFEW = "qr_nav_curfew"
        private const val TAG_NAV_WEB = "qr_nav_web"
        private const val TAG_NAV_APPS = "qr_nav_apps"
        private const val TAG_NAV_WAQFA = "qr_nav_waqfa"
        private const val TAG_NAV_PAGE_SHIELD = "qr_nav_page_shield"
        private const val TAG_NAV_WORD_SHIELD = "qr_nav_word_shield"
        private const val TAG_NAV_OTHER = "qr_nav_other"
    }
}
