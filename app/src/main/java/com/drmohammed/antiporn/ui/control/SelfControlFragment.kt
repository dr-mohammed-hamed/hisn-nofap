package com.drmohammed.antiporn.ui.control

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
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
 * Self-Control Hub Fragment providing granular per-page locks (`page:*`),
 * Key Vault navigation, and active Fortress / Night Curfew unlock controls.
 */
class SelfControlFragment : Fragment() {

    private var _binding: FragmentSelfControlBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private val selfControlViewModel: SelfControlViewModel by viewModel()
    private val selfControlGuard: SelfControlGuard by inject()
    private val lockStore: SelfControlLockStore by inject()
    private var approvalsViewBinder: SelfControlApprovalsViewBinder? = null
    private var activeModesViewBinder: SelfControlActiveModesViewBinder? = null
    private var optionLockHelper: SelfControlOptionLockHelper? = null
    private var lastLockState: Boolean? = null
    private var lastRenderedApprovalsCount: Int? = null
    private var lastPageLockPermissionsKey: String? = null
    private var lastRenderedInFlightApprovals: Set<String> = emptySet()
    private var lastTileClickTime = 0L
    private var lastQuickAddClickTime = 0L
    private var lastLockFlowClickElapsedMs = 0L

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
        val b = _binding ?: return
        val ctx = context ?: return
        val isPreviewMode = !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.isDeviceOwner(ctx)
        b.cardSelfControlPreviewBanner.isVisible = isPreviewMode
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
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
            sweepExpiredTimeLocksAsync()
            updatePreviewBanner()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            selfControlViewModel.checkGateAndRefresh()
            syncLockCardUi()
            sweepExpiredTimeLocksAsync()
            updatePreviewBanner()
        }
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
                launch {
                    lockStore.stateVersion.drop(1).collect {
                        if (!isAdded || _binding == null) return@collect
                        syncLockCardUi()
                        activeModesViewBinder?.render(selfControlViewModel.uiState.value)
                        timeLockWatcherJob.cancel()
                        timeLockWatcherJob = launch { scheduleNextTimeLockExpiryCheck() }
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
        binding.tilePageShield.alpha = if (isSupervised && !policy.selfControlPageShieldAllowed) 0.45f else 1f
        binding.tileWordShield.alpha = if (isSupervised && !policy.selfControlWordShieldAllowed) 0.45f else 1f
        val quickAddPermitted = SelfControlAccessGateRegistry.isSectionPermitted(policy, SelfControlSection.WORD_SHIELD)
        val parentTileDimmed = isSupervised && !policy.selfControlWordShieldAllowed
        binding.btnQuickAddWord.isEnabled = quickAddPermitted
        binding.btnQuickAddWord.alpha = if (quickAddPermitted || parentTileDimmed) 1f else 0.45f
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
        return "$isSupervised:${policy.selfControlLockSettingsAllowed}:${policy.selfControlFortressesAllowed}:" +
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
                onRuleChanged = { syncLockCardUi() }
            )
        }
    }

    private fun syncLockCardUi(refreshPills: Boolean = true) {
        val b = _binding ?: return
        val allLockedIds = lockStore.getAllLockedTargetIds()
        val pagesCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.PAGE }
        val optionsCount = allLockedIds.count { LockTargetIds.scopeOf(it) == LockScope.CONTROL }
        b.tvSelfControlLockTitle.setText(R.string.lock_vault_title)
        b.tvSelfControlLockDesc.text = SelfControlLockSettingsRenderer.formatCountsSummary(
            resources,
            pagesCount,
            optionsCount
        )
        if (refreshPills) {
            optionLockHelper?.refreshAllAttachedPills()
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
        binding.tilePageShield.setOnClickListener { executeWithGateProtection(TAG_NAV_PAGE_SHIELD) }
        binding.tileWordShield.setOnClickListener { executeWithGateProtection(TAG_NAV_WORD_SHIELD) }
        binding.btnQuickAddWord.setOnClickListener { launchQuickAddWordDialog() }
        binding.tileOtherSettings.setOnClickListener { executeWithGateProtection(TAG_NAV_OTHER) }
    }

    private fun openKeyVault() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLockFlowClickElapsedMs < 500L) return
        lastLockFlowClickElapsedMs = now
        if (!SelfControlAccessGateRegistry.isSectionPermitted(requireContext(), SelfControlSection.LOCK_SETTINGS)) {
            Toast.makeText(requireContext(), R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(Intent(requireContext(), SelfControlLockSettingsActivity::class.java))
    }

    private fun registerPersistentResultListeners(savedInstanceState: Bundle?) {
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
        childFragmentManager.setFragmentResultListener(REQ_QUICK_ADD_WORD, viewLifecycleOwner) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED)) {
                bundle.getString(TextInputDialogFragment.RESULT_TEXT).orEmpty().let(::performQuickAddWord)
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

    private fun launchQuickAddWordDialog() {
        val hostActivity = activity ?: return
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(
                activity = hostActivity,
                lifecycleOwner = viewLifecycleOwner
            )
        ) return
        val policy = selfControlViewModel.uiState.value.policy
        if (!SelfControlAccessGateRegistry.isSectionPermitted(policy, SelfControlSection.WORD_SHIELD)) {
            Toast.makeText(requireContext(), R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastQuickAddClickTime < 600L) return
        lastQuickAddClickTime = now
        childFragmentManager.showSafely(TAG_QUICK_ADD_WORD) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_QUICK_ADD_WORD,
                titleRes = R.string.word_shield_quick_add_title,
                messageRes = R.string.word_shield_quick_add_message,
                hintRes = R.string.word_shield_add_word_hint,
                positiveRes = R.string.word_shield_add_btn,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                singleLine = false,
                validationMode = TextInputDialogFragment.VALIDATION_NON_BLANK,
                maxLength = MAX_QUICK_ADD_LENGTH
            )
        }
    }

    private fun performQuickAddWord(raw: String) {
        val hostActivity = activity ?: return
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(
                activity = hostActivity,
                lifecycleOwner = viewLifecycleOwner
            )
        ) return
        val appCtx = context?.applicationContext ?: return
        selfControlViewModel.quickAddWordShieldWords(raw) { result ->
            if (!isAdded || _binding == null) return@quickAddWordShieldWords
            when (result) {
                is SelfControlViewModel.QuickAddWordResult.Success -> {
                    Toast.makeText(appCtx, R.string.word_shield_quick_add_success_toast, Toast.LENGTH_SHORT).show()
                    if (!result.isWordShieldEnabled) {
                        Toast.makeText(appCtx, R.string.word_shield_quick_add_disabled_toast, Toast.LENGTH_SHORT).show()
                    }
                }
                SelfControlViewModel.QuickAddWordResult.Failed ->
                    Toast.makeText(appCtx, R.string.word_shield_quick_add_failed_toast, Toast.LENGTH_SHORT).show()
            }
        }
    }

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
            Toast.makeText(requireContext(), R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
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
                    .putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, true)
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
            if (targetClass == WordShieldSettingsActivity::class.java) {
                putExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN, RemotePolicyHandoffCache.put(policy))
                val json = policy.toJson()
                if (json.length <= 100_000) putExtra(WordShieldSettingsActivity.EXTRA_POLICY_JSON, json)
            } else {
                putExtra(CurfewSettingsActivity.EXTRA_POLICY_JSON, policy.toJson())
            }
        }
        subScreenLauncher.launch(intent)
    }

    private fun loadPendingApprovals() {
        val ctx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val pendingList = ApprovalRepository.getInstance(ctx).getLocalPendingApprovals()
                .filter { !it.isApproved && !it.isRejected }
            val pm = ctx.packageManager
            val items = pendingList.map { entity ->
                val appName = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(entity.packageName, 0)).toString()
                }.getOrDefault(entity.packageName)
                entity.packageName to appName
            }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                approvalsViewBinder?.renderPendingApprovals(items)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastLockState = null
        lastRenderedApprovalsCount = null
        lastPageLockPermissionsKey = null
        lastRenderedInFlightApprovals = emptySet()
        optionLockHelper = null
        activeModesViewBinder?.dismiss()
        activeModesViewBinder = null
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
        private const val REQ_QUICK_ADD_WORD = "req_quick_add_word"
        private const val TAG_QUICK_ADD_WORD = "tag_quick_add_word"
        private const val MAX_QUICK_ADD_LENGTH = 2000
    }
}
