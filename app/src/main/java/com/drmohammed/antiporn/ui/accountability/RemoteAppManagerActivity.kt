package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.BuildConfig
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.ui.AppGroupsActivity
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.core.config.HisnFeatureFlags
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.model.NewInstallFreezeMode
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityRemoteAppManagerBinding
import com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.common.smoothScrollChipIntoCenter
import com.drmohammed.antiporn.ui.control.gate.LocalAccessResult
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified App Manager hub supporting both Self-Control local mode (`EXTRA_IS_REMOTE = false`)
 * and Remote Guardian management (`EXTRA_IS_REMOTE = true`).
 */
class RemoteAppManagerActivity : AppCompatActivity() {

    private val viewModel: RemoteAppManagerViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private val draftAuthTracker = RemoteAppManagerDraftAuthTracker()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var freezeCoordinator: RemoteAppManagerFreezeCoordinator
    private lateinit var binding: ActivityRemoteAppManagerBinding
    private lateinit var adapter: RemoteAppsAdapter
    private var lastRenderedGuardianLocks: Map<String, String>? = null
    private var pendingFocusPackage: String? = null
    private var isLocalMode = false
    private lateinit var wardId: String
    private lateinit var wardName: String
    private var isImeCompactHidden: Boolean = false

    fun isTargetAuthorizedInDraft(targetId: String): Boolean =
        draftAuthTracker.isTargetAuthorizedInDraft(targetId)

    fun clearTargetAuthorizedInDraft(targetId: String) =
        draftAuthTracker.clearTargetAuthorizedInDraft(targetId)

    fun isDailyLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean =
        draftAuthTracker.isDailyLimitAuthorized(packageName, desiredMinutes)

    fun isSessionLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean =
        draftAuthTracker.isSessionLimitAuthorized(packageName, desiredMinutes)

    fun isScheduleAuthorized(
        packageName: String,
        desiredWindows: List<AppScheduleWindow>,
        basePolicy: DevicePolicyBundle
    ): Boolean = draftAuthTracker.isScheduleAuthorized(packageName, desiredWindows, basePolicy)

    fun isCurfewStateAuthorized(
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean
    ): Boolean = draftAuthTracker.isCurfewStateAuthorized(packageName, desiredWhitelist, desiredVpnBypass)

    private val subScreenPolicyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            RemotePolicyHandoffCache.resolveFromIntent(result.data, WaqfaSettingsActivity.EXTRA_POLICY_JSON)
                ?.let(viewModel::mergeSubScreenPolicyResult)
        }
    }

    fun launchSubScreenForResult(intent: Intent) = subScreenPolicyLauncher.launch(intent)

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (viewModel.uiState.value.hasUnsavedChanges) showDiscardConfirmationDialog() else finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteAppManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

        isLocalMode = resolveIsLocalMode(intent, defaultLocal = false)
        wardId = intent.getStringExtra(EXTRA_WARD_ID) ?: ""
        wardName = intent.getStringExtra(EXTRA_WARD_NAME) ?: getString(R.string.status_ward_badge)
        if (!ensureLocalAccessPermitted(showToastOnDeny = true) || (!isLocalMode && wardId.isBlank())) {
            finish(); return
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        draftAuthTracker.restoreState(savedInstanceState)
        optionLockHelper = SelfControlOptionLockHelper(this, supportFragmentManager, this, lockStore, selfControlGuard)
        guardianOptionLockHelper = GuardianOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            currentModeProvider = { GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[it]) },
            onModeSelected = { targetId, mode -> viewModel.setGuardianTargetLockMode(targetId, mode) }
        )
        freezeCoordinator = RemoteAppManagerFreezeCoordinator(
            this, binding, viewModel, lockStore, optionLockHelper, guardianOptionLockHelper, draftAuthTracker, isLocalMode, wardId
        )
        if (isLocalMode) setupLocalLocks(savedInstanceState)

        setupFragmentResultListeners()
        initViews()
        setupSelfControlOptionLocks()
        setupListeners()
        observeViewModel()
        if (savedInstanceState == null) {
            pendingFocusPackage = intent.getStringExtra(EXTRA_FOCUS_PACKAGE)?.takeIf { it.isNotBlank() }
            freezeCoordinator.pendingPrefillFreezePackage = intent.getStringExtra(EXTRA_PREFILL_FREEZE_PACKAGE)?.takeIf { it.isNotBlank() }
        } else {
            pendingFocusPackage = savedInstanceState.getString(STATE_PENDING_FOCUS_PACKAGE)
        }
        viewModel.initialize(isLocalMode, wardId, wardName)
    }

    private fun setupLocalLocks(savedInstanceState: Bundle?) {
        optionLockHelper.observeLockStoreUpdates()
        binding.bannerLockStatus?.let { banner ->
            LockStatusBannerBinder(this, banner, lockStore, this).bindProvider {
                val dynamicAppIds = lockStore.getAllLockedTargetIds()
                    .filter { it.startsWith("opt:app:") && !it.startsWith("opt:app_group:") }
                listOf(LockTargetIds.PAGE_APP_MANAGER, LockTargetIds.APP_NEW_INSTALLS, LockTargetIds.APP_SESSION_COOLDOWN) + dynamicAppIds
            }
        }
        optionLockHelper.registerSaveChainHandler(REQ_UNLOCK_SAVE, SelfControlSection.APP_MANAGER) { viewModel.saveChanges() }
        optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_SAVE) { backPressedCallback.isEnabled = false; finish() }
        optionLockHelper.registerSingleUnlockHandler(
            RemoteAppManagerFreezeCoordinator.REQ_UNLOCK_NEW_INSTALLS,
            LockTargetIds.APP_NEW_INSTALLS
        ) {
            val pending = draftAuthTracker.parseFreezeConfigJson(draftAuthTracker.pendingNewInstallFreezeConfigJson, "pending_unlock")
            draftAuthTracker.pendingNewInstallFreezeConfigJson = null
            pending?.let(viewModel::commitLocalNewInstallFreezeConfig)
        }
        selfControlGuard.reattachPendingUnlock(
            this, supportFragmentManager, this, REQ_UNLOCK_APP_GROUPS, savedInstanceState?.getBundle(STATE_PENDING_APP_GROUPS_GUARD)
        ) { result ->
            if (HisnFeatureFlags.ENABLE_APP_GROUPS_UI && result.granted && !isFinishing && !isDestroyed) {
                startActivity(Intent(this, AppGroupsActivity::class.java))
            }
        }
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (resolveIsLocalMode(intent, defaultLocal = false) != isLocalMode) {
            startActivity(Intent(intent).apply { flags = intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP.inv() })
            finish(); return
        }
        setIntent(intent)
        intent.getStringExtra(EXTRA_FOCUS_PACKAGE)?.takeIf { it.isNotBlank() }?.let { pkg ->
            pendingFocusPackage = pkg
            if (!viewModel.uiState.value.isLoading) consumePendingFocusPackage(viewModel.uiState.value)
        }
        intent.getStringExtra(EXTRA_PREFILL_FREEZE_PACKAGE)?.takeIf { it.isNotBlank() }?.let { pkg ->
            freezeCoordinator.pendingPrefillFreezePackage = pkg
            if (!viewModel.uiState.value.isLoading) freezeCoordinator.consumePendingPrefillFreezePackage(viewModel.uiState.value)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && isLocalMode) {
            optionLockHelper.exportPendingUnlocks(outState)
            selfControlGuard.exportPendingFlow(REQ_UNLOCK_APP_GROUPS)?.let { outState.putBundle(STATE_PENDING_APP_GROUPS_GUARD, it) }
        }
        pendingFocusPackage?.let { outState.putString(STATE_PENDING_FOCUS_PACKAGE, it) }
        draftAuthTracker.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || isDestroyed) return
        if (!ensureLocalAccessPermitted(showToastOnDeny = true)) { finish(); return }
        if (isLocalMode && ::optionLockHelper.isInitialized) optionLockHelper.refreshAllAttachedPills()
        else if (!isLocalMode && ::guardianOptionLockHelper.isInitialized) guardianOptionLockHelper.refreshAllAttachedPills()
    }

    private fun ensureLocalAccessPermitted(showToastOnDeny: Boolean): Boolean {
        if (!isLocalMode) return true
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.APP_MANAGER)
        if (result != LocalAccessResult.ALLOWED) {
            if (showToastOnDeny) SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun applyWindowInsets() {
        val inner = binding.layoutBottomBarAppManagerInner
        val (baseL, baseT, baseR, baseB) = listOf(inner.paddingLeft, inner.paddingTop, inner.paddingRight, inner.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootAppManager) { view, windowInsets ->
            val sys = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val isCompact = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                resources.configuration.screenHeightDp < 640 || resources.configuration.fontScale >= 1.3f
            view.setPadding(sys.left, sys.top, sys.right, 0)
            isImeCompactHidden = windowInsets.isVisible(WindowInsetsCompat.Type.ime()) && isCompact
            if (isImeCompactHidden) {
                binding.cardBottomBarAppManager.visibility = View.GONE
                binding.rvAppsList.setPadding(binding.rvAppsList.paddingLeft, binding.rvAppsList.paddingTop, binding.rvAppsList.paddingRight, maxOf(sys.bottom, ime.bottom))
            } else {
                val s = viewModel.uiState.value
                binding.cardBottomBarAppManager.visibility = if (s.hasUnsavedChanges && !s.isSaving) View.VISIBLE else View.GONE
                inner.setPadding(baseL, baseT, baseR, baseB + maxOf(sys.bottom, ime.bottom))
                binding.rvAppsList.setPadding(binding.rvAppsList.paddingLeft, binding.rvAppsList.paddingTop, binding.rvAppsList.paddingRight, 0)
            }
            windowInsets
        }
    }

    private fun setupSelfControlOptionLocks() {
        if (!isLocalMode) {
            guardianOptionLockHelper.bindToolbarPageLock(binding.toolbarAppManager, LockTargetIds.PAGE_APP_MANAGER, getString(R.string.lock_target_page_app_manager))
        } else {
            optionLockHelper.bindToolbarPageLock(binding.toolbarAppManager, LockTargetIds.PAGE_APP_MANAGER, getString(R.string.lock_target_page_app_manager), SelfControlSection.APP_MANAGER)
        }
        freezeCoordinator.bindNewInstallsLockPill(isGuardianLocked = false)
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(NewInstallFreezeConfigBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val raw = bundle.getString(NewInstallFreezeConfigBottomSheet.RESULT_CONFIG_JSON) ?: return@setFragmentResultListener
            draftAuthTracker.parseFreezeConfigJson(raw, "sheet_result")?.let(freezeCoordinator::handleConfigSelected)
        }
        supportFragmentManager.setFragmentResultListener(MatchedInstalledAppsDialogFragment.REQUEST_KEY, this) { _, bundle ->
            bundle.getStringArrayList(MatchedInstalledAppsDialogFragment.RESULT_SELECTED_PACKAGES)
                .orEmpty().takeIf { it.isNotEmpty() }?.let(viewModel::freezeMatchedInstalledAppsToPending)
        }
        supportFragmentManager.setFragmentResultListener(RemoteAppManagerFreezeCoordinator.REQ_CONFIRM_FREEZE_ALL, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                clearTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
                val allConfig = NewInstallFreezeConfig(mode = NewInstallFreezeMode.ALL)
                if (isLocalMode) viewModel.commitLocalNewInstallFreezeConfig(allConfig) else viewModel.setNewInstallFreezeConfig(allConfig)
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false; finish()
            }
        }
    }

    private fun initViews() {
        binding.toolbarAppManager.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        if (isLocalMode) {
            binding.toolbarAppManager.inflateMenu(R.menu.menu_remote_app_manager)
            binding.toolbarAppManager.menu
                .findItem(R.id.action_system_apps_manager)
                ?.isVisible = BuildConfig.DEBUG
            binding.toolbarAppManager.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_repair_stuck_apps -> { viewModel.executeRepairStuckApps(); true }
                    R.id.action_system_apps_manager -> {
                        if (BuildConfig.DEBUG) openSystemAppsManager()
                        true
                    }
                    else -> false
                }
            }
            binding.toolbarAppManager.title = getString(R.string.local_app_manager_toolbar_title)
            binding.tvWardName.isVisible = false
        } else {
            binding.toolbarAppManager.title = if (wardName.isNotBlank()) getString(R.string.remote_app_manager_toolbar_title_format, wardName) else getString(R.string.remote_app_manager_title)
            binding.tvWardName.isVisible = true
            binding.tvWardName.text = getString(R.string.guardian_control_ward_name, wardName)
        }
        binding.cardAppGroupsEntry.isVisible = isLocalMode && HisnFeatureFlags.ENABLE_APP_GROUPS_UI
        adapter = RemoteAppsAdapter(isLocalMode = isLocalMode) { overview ->
            supportFragmentManager.showSafely("${AppControlBottomSheet.TAG}_${overview.packageName}") { AppControlBottomSheet.newInstance(overview.packageName) }
        }
        binding.rvAppsList.layoutManager = LinearLayoutManager(this)
        binding.rvAppsList.adapter = adapter
    }

    private fun openAppGroupsWithGate() {
        if (!HisnFeatureFlags.ENABLE_APP_GROUPS_UI || !isLocalMode || isFinishing || isDestroyed) return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.APP_GROUPS)) {
            HisnFeedback.show(binding.layoutRootAppManager, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING); return
        }
        selfControlGuard.requireUnlockForTarget(this, supportFragmentManager, this, REQ_UNLOCK_APP_GROUPS, LockTargetIds.PAGE_APP_GROUPS, SelfControlSection.APP_GROUPS) { res ->
            if (res.granted && !isFinishing && !isDestroyed) startActivity(Intent(this, AppGroupsActivity::class.java))
        }
    }

    private fun openSystemAppsManager() {
        if (!BuildConfig.DEBUG) return
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) return
        val policy = viewModel.uiState.value.currentPolicy
        startActivity(Intent(this, SystemAppsManagerActivity::class.java).apply {
            putExtra(SystemAppsManagerActivity.EXTRA_FROM_APP_MANAGER, true)
            putExtra(SystemAppsManagerActivity.EXTRA_READ_ONLY, policy.isSupervised && !policy.selfControlAppsAllowed)
        })
    }

    private fun setupListeners() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { viewModel.filter(s?.toString().orEmpty()) }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.cardFreezeNewInstalls.setOnClickListener { freezeCoordinator.openNewInstallFreezeConfigSheet() }
        binding.cardAppGroupsEntry.setOnClickListener { openAppGroupsWithGate() }
        listOf(
            binding.chipFilterAll to ManagedAppFilter.ALL, binding.chipFilterFrozenNow to ManagedAppFilter.FROZEN_NOW,
            binding.chipFilterDailyTimer to ManagedAppFilter.DAILY_TIMER, binding.chipFilterScheduled to ManagedAppFilter.SCHEDULED,
            binding.chipFilterFrozen247 to ManagedAppFilter.FROZEN_247, binding.chipFilterShields to ManagedAppFilter.PROTECTED_SHIELDS,
            binding.chipFilterCurfewAllowed to ManagedAppFilter.CURFEW_ALLOWED, binding.chipFilterPending to ManagedAppFilter.NEW_PENDING
        ).forEach { (chip, filter) ->
            chip.setOnClickListener { viewModel.selectFilter(filter); binding.hsvFilterChips.smoothScrollChipIntoCenter(it) }
        }
        binding.btnEmptyStateReset.setOnClickListener {
            val s = viewModel.uiState.value
            when { s.allApps.isEmpty() -> viewModel.loadData(); s.searchQuery.isNotBlank() -> binding.etSearch.setText(""); else -> viewModel.selectFilter(ManagedAppFilter.ALL) }
        }
        binding.btnSaveAppManagerChanges.setOnClickListener { handleSaveClicked() }
    }

    private fun handleSaveClicked() {
        if (!isLocalMode) { viewModel.saveChanges(); return }
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) return
        val state = viewModel.uiState.value
        if (!state.hasUnsavedChanges || state.isSaving || state.isLoading || state.isRepairing) return
        val (weakened, strengthened) = draftAuthTracker.computeUnverifiedWeakenedAndStrengthenedTargets(state)
        if (weakened.isEmpty() && strengthened.isEmpty()) { viewModel.saveChanges(); return }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened, section = SelfControlSection.APP_MANAGER, requestKey = REQ_UNLOCK_SAVE,
            strengthenedTargetIds = strengthened, onExitRequested = { backPressedCallback.isEnabled = false; finish() }
        ) { viewModel.saveChanges() }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::renderUiState) }
                launch { viewModel.events.collect(::handleEvent) }
                launch {
                    viewModel.localPolicyFlow.collect {
                        if (!isFinishing && !isDestroyed && isLocalMode && !ensureLocalAccessPermitted(true)) finish()
                    }
                }
            }
        }
    }

    private fun renderUiState(state: RemoteAppManagerUiState) {
        binding.progressBar.visibility = if (state.isLoading || state.isSaving || state.isRepairing) View.VISIBLE else View.GONE
        val showEmpty = !state.isLoading && state.isEmptyState
        binding.layoutEmptyState.isVisible = showEmpty
        binding.rvAppsList.visibility = if (showEmpty) View.GONE else View.VISIBLE
        if (!state.isLocalMode && state.wardName.isNotBlank()) {
            val expectedTitle = getString(R.string.remote_app_manager_toolbar_title_format, state.wardName)
            if (binding.toolbarAppManager.title?.toString() != expectedTitle) binding.toolbarAppManager.title = expectedTitle
        }
        if (showEmpty) {
            if (state.allApps.isNotEmpty()) {
                binding.tvEmptyState.setText(R.string.app_manager_empty_search_title)
                binding.tvEmptyStateFilterHint.isVisible = state.selectedFilter != ManagedAppFilter.ALL
                if (state.selectedFilter != ManagedAppFilter.ALL) {
                    binding.tvEmptyStateFilterHint.text = getString(R.string.app_manager_empty_active_filter_hint, getString(RemoteAppManagerFilterChipsBinder.resolveFilterLabelRes(state.selectedFilter)))
                }
                binding.btnEmptyStateReset.setText(if (state.searchQuery.isNotBlank()) R.string.btn_clear_search else R.string.btn_reset_filters)
            } else {
                binding.tvEmptyState.setText(R.string.remote_app_manager_empty)
                binding.tvEmptyStateFilterHint.isVisible = false
                binding.btnEmptyStateReset.setText(R.string.btn_retry)
            }
            binding.btnEmptyStateReset.isVisible = true
        }
        val dirty = state.hasUnsavedChanges
        binding.cardBottomBarAppManager.isVisible = dirty && !state.isSaving && !isImeCompactHidden
        binding.btnSaveAppManagerChanges.isEnabled = state.isSaveEnabled
        binding.btnSaveAppManagerChanges.alpha = if (state.isSaveEnabled) 1.0f else 0.5f
        backPressedCallback.isEnabled = dirty && (state.isLocalMode || !state.isPolicyLoadFailed)

        val isGuardianLocked = state.isLocalMode && state.currentPolicy.isSupervised &&
            !state.currentPolicy.selfControlNewAppsAllowed && state.currentPolicy.isAnyNewInstallFreezeActive()
        val freezeEnabled = state.isLocalMode || !state.isPolicyLoadFailed
        binding.cardFreezeNewInstalls.isEnabled = freezeEnabled
        binding.cardFreezeNewInstalls.alpha = if (freezeEnabled) 1.0f else 0.5f
        binding.tvNewInstallsStatusSummary.text = freezeCoordinator.formatSummary(state.newInstallFreezeConfig)
        freezeCoordinator.bindNewInstallsLockPill(isGuardianLocked = isGuardianLocked)
        if (!state.isLocalMode && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
        RemoteAppManagerFilterChipsBinder.render(this, binding, state.selectedFilter, state.filterCounts, state.isLocalMode)
        adapter.submitList(state.displayedOverviews)
        if (!state.isLoading && freezeCoordinator.pendingPrefillFreezePackage != null) {
            freezeCoordinator.consumePendingPrefillFreezePackage(state)
        }
        if (!state.isLoading && pendingFocusPackage != null) {
            consumePendingFocusPackage(state)
        }
    }

    private fun consumePendingFocusPackage(state: RemoteAppManagerUiState) {
        val pkg = pendingFocusPackage ?: return
        if (isFinishing || isDestroyed || state.isPolicyLoadFailed) return
        pendingFocusPackage = null
        val match = state.allOverviews.firstOrNull { it.packageName == pkg }
        if (match != null) {
            supportFragmentManager.showSafely("${AppControlBottomSheet.TAG}_${match.packageName}") {
                AppControlBottomSheet.newInstance(match.packageName)
            }
        } else {
            // Graceful fallback if the app is not in the standard user-apps list (e.g. system package)
            binding.etSearch.setText(pkg)
        }
    }

    private fun handleEvent(event: RemoteAppManagerEvent) {
        val anchorBar = if (binding.cardBottomBarAppManager.isVisible) binding.cardBottomBarAppManager else null
        when (event) {
            is RemoteAppManagerEvent.ShowToastRes -> {
                val isOffline = !isLocalMode && event.allowOfflineFallback && event.resId == R.string.toast_app_manager_save_failed &&
                    (!NetworkConnectivityMonitor.isOnlineNow(this) || PolicyRepository.getInstance(this).lastRemotePushFailureWasOffline)
                HisnFeedback.show(binding.layoutRootAppManager, if (isOffline) R.string.toast_remote_save_offline_draft_kept else event.resId,
                    if (isOffline || event.isLong) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.INFO, anchorView = anchorBar)
            }
            is RemoteAppManagerEvent.ShowToastString -> HisnFeedback.show(binding.layoutRootAppManager, event.message,
                if (event.isLong) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.INFO, anchorView = anchorBar)
            is RemoteAppManagerEvent.ShowPluralToastRes -> HisnFeedback.show(binding.layoutRootAppManager,
                resources.getQuantityString(event.pluralResId, event.quantity, event.quantity), HisnFeedback.Severity.SUCCESS, anchorView = anchorBar)
            is RemoteAppManagerEvent.InstantSaveResult -> {
                if (supportFragmentManager.fragments.none { it is AppControlBottomSheet && it.isVisible }) {
                    HisnFeedback.show(binding.layoutRootAppManager,
                        if (event.success) R.string.app_control_saved_instant else event.errorResId ?: R.string.toast_app_manager_save_failed,
                        if (event.success) HisnFeedback.Severity.SUCCESS else HisnFeedback.Severity.ERROR, anchorView = anchorBar)
                }
            }
            is RemoteAppManagerEvent.PromptFreezeInstalledMatches -> freezeCoordinator.showInstalledMatchesDialog(event.matches)
            is RemoteAppManagerEvent.SaveSuccess -> {
                draftAuthTracker.clearAll(); lockStore.revokeVerifiedAccessWindow()
                backPressedCallback.isEnabled = false; setResult(RESULT_OK); finish()
            }
        }
    }

    private fun showDiscardConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISCARD_CHANGES,
                titleRes = R.string.dialog_unsaved_changes_title,
                messageRes = R.string.dialog_unsaved_changes_msg,
                positiveRes = R.string.btn_discard_changes,
                negativeRes = R.string.btn_keep_editing
            )
        }
    }

    companion object {
        const val EXTRA_WARD_ID = RemoteAppManagerIntentContract.EXTRA_WARD_ID
        const val EXTRA_WARD_NAME = RemoteAppManagerIntentContract.EXTRA_WARD_NAME
        const val EXTRA_IS_REMOTE = RemoteAppManagerIntentContract.EXTRA_IS_REMOTE
        @Deprecated("Use EXTRA_IS_REMOTE")
        const val EXTRA_IS_LOCAL = RemoteAppManagerIntentContract.EXTRA_IS_LOCAL
        internal fun resolveIsLocalMode(intent: Intent?, defaultLocal: Boolean = false): Boolean =
            RemoteAppManagerIntentContract.resolveIsLocalMode(intent, defaultLocal)
        const val EXTRA_FOCUS_PACKAGE = RemoteAppManagerIntentContract.EXTRA_FOCUS_PACKAGE
        const val EXTRA_PREFILL_FREEZE_PACKAGE = RemoteAppManagerIntentContract.EXTRA_PREFILL_FREEZE_PACKAGE
        private const val REQ_DISCARD_CHANGES = "req_ram_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_ram_discard_changes"
        private const val REQ_UNLOCK_APP_GROUPS = "req_ram_unlock_app_groups"
        private const val STATE_PENDING_APP_GROUPS_GUARD = "state_pending_app_groups_guard"
        private const val STATE_PENDING_FOCUS_PACKAGE = "state_pending_focus_package"
        private const val REQ_UNLOCK_SAVE = "req_ram_unlock_save"
    }
}
