package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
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
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.appmanager.domain.ManagedAppCounts
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.ActivityRemoteAppManagerBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.google.android.material.chip.Chip
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Unified App Manager hub supporting both Self-Control local mode (`EXTRA_IS_LOCAL = true`)
 * and Remote Guardian management (`EXTRA_IS_LOCAL = false`).
 */
class RemoteAppManagerActivity : AppCompatActivity() {

    private val viewModel: RemoteAppManagerViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var binding: ActivityRemoteAppManagerBinding
    private lateinit var adapter: RemoteAppsAdapter
    private var lastRenderedGuardianLocks: Map<String, String>? = null
    private var lastAttachedGuardianNewInstallsKey: Pair<String, String>? = null

    private var isLocalMode = false
    private lateinit var wardId: String
    private lateinit var wardName: String
    private val authorizedTargetsInDraft = mutableSetOf<String>()
    private val authorizedDailyLimits = mutableMapOf<String, Int?>()
    private val authorizedSessionLimits = mutableMapOf<String, Int?>()
    private val authorizedSchedules = mutableMapOf<String, List<AppScheduleWindow>>()
    private val authorizedCurfewStates = mutableMapOf<String, Pair<Boolean, Boolean>>()

    fun isTargetAuthorizedInDraft(targetId: String): Boolean = targetId in authorizedTargetsInDraft

    fun markTargetAuthorizedInDraft(targetId: String) {
        authorizedTargetsInDraft += targetId
    }

    fun clearTargetAuthorizedInDraft(targetId: String) {
        when {
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_DAILY_TIMER) -> {
                authorizedDailyLimits.remove(extractAppPackage(targetId, SUFFIX_DAILY_TIMER))
            }
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SESSION_LIMIT) -> {
                authorizedSessionLimits.remove(extractAppPackage(targetId, SUFFIX_SESSION_LIMIT))
            }
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SCHEDULE) -> {
                authorizedSchedules.remove(extractAppPackage(targetId, SUFFIX_SCHEDULE))
            }
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_CURFEW_ALLOW) -> {
                authorizedCurfewStates.remove(extractAppPackage(targetId, SUFFIX_CURFEW_ALLOW))
            }
            else -> authorizedTargetsInDraft.remove(targetId)
        }
    }

    fun isDailyLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedDailyLimits.containsKey(packageName)) return false
        val authorized = authorizedDailyLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
    }

    fun markDailyLimitAuthorized(packageName: String, minutes: Int?) {
        authorizedDailyLimits[packageName] = minutes
    }

    fun clearDailyLimitAuthorized(packageName: String) {
        authorizedDailyLimits.remove(packageName)
    }

    fun isSessionLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedSessionLimits.containsKey(packageName)) return false
        val authorized = authorizedSessionLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
    }

    fun markSessionLimitAuthorized(packageName: String, minutes: Int?) {
        authorizedSessionLimits[packageName] = minutes
    }

    fun clearSessionLimitAuthorized(packageName: String) {
        authorizedSessionLimits.remove(packageName)
    }

    fun isScheduleAuthorized(
        packageName: String,
        desiredWindows: List<AppScheduleWindow>,
        basePolicy: DevicePolicyBundle
    ): Boolean {
        val authorizedWindows = authorizedSchedules[packageName] ?: return false
        val authBundle = basePolicy.copy(
            appScheduleConfig = basePolicy.appScheduleConfig.copy(
                isEnabled = true,
                appSchedules = mapOf(packageName to authorizedWindows)
            )
        )
        val desiredBundle = basePolicy.copy(
            appScheduleConfig = basePolicy.appScheduleConfig.copy(
                isEnabled = true,
                appSchedules = if (desiredWindows.isEmpty()) emptyMap() else mapOf(packageName to desiredWindows)
            )
        )
        return LockTargetIds.appSchedule(packageName) !in
            PolicyWeakeningDiffEvaluator.evaluateAppControls(authBundle, desiredBundle)
    }

    fun markScheduleAuthorized(packageName: String, windows: List<AppScheduleWindow>) {
        authorizedSchedules[packageName] = windows.toList()
    }

    fun clearScheduleAuthorized(packageName: String) {
        authorizedSchedules.remove(packageName)
    }

    fun isCurfewStateAuthorized(
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean
    ): Boolean {
        val authorized = authorizedCurfewStates[packageName] ?: return false
        val whitelistCovered = !desiredWhitelist || authorized.first
        val bypassCovered = !desiredVpnBypass || authorized.second
        return whitelistCovered && bypassCovered
    }

    fun markCurfewStateAuthorized(
        packageName: String,
        isWhitelisted: Boolean,
        isVpnBypassed: Boolean
    ) {
        authorizedCurfewStates[packageName] = isWhitelisted to isVpnBypassed
    }

    private fun clearAllDraftAuthorizations() {
        authorizedTargetsInDraft.clear()
        authorizedDailyLimits.clear()
        authorizedSessionLimits.clear()
        authorizedSchedules.clear()
        authorizedCurfewStates.clear()
    }

    private fun extractAppPackage(targetId: String, suffix: String): String =
        targetId.removePrefix(PREFIX_APP_TARGET).removeSuffix(suffix)

    private val subScreenPolicyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val json = result.data?.getStringExtra(WaqfaSettingsActivity.EXTRA_POLICY_JSON)
            val updatedPolicy = json?.let { DevicePolicyBundle.fromJsonOrNull(it) }
            if (updatedPolicy != null) {
                viewModel.mergeSubScreenPolicyResult(updatedPolicy)
            }
        }
    }

    fun launchSubScreenForResult(intent: Intent) {
        subScreenPolicyLauncher.launch(intent)
    }

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (viewModel.uiState.value.hasUnsavedChanges) {
                showDiscardConfirmationDialog()
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteAppManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        isLocalMode = intent.getBooleanExtra(EXTRA_IS_LOCAL, false)
        wardId = intent.getStringExtra(EXTRA_WARD_ID) ?: ""
        wardName = intent.getStringExtra(EXTRA_WARD_NAME) ?: getString(R.string.status_ward_badge)

        if (!ensureLocalAccessPermitted(showToastOnDeny = true)) {
            finish()
            return
        }
        if (!isLocalMode && wardId.isBlank()) {
            finish()
            return
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        optionLockHelper = SelfControlOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        guardianOptionLockHelper = GuardianOptionLockHelper(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            currentModeProvider = { targetId ->
                com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode.fromWireValue(
                    viewModel.uiState.value.guardianLockedTargets[targetId]
                )
            },
            onModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        if (isLocalMode) {
            optionLockHelper.observeLockStoreUpdates()
            optionLockHelper.registerSaveChainHandler(REQ_UNLOCK_SAVE, SelfControlSection.APP_MANAGER) {
                viewModel.saveChanges()
            }
            optionLockHelper.registerSingleUnlockHandler(
                REQ_UNLOCK_NEW_INSTALLS,
                LockTargetIds.APP_NEW_INSTALLS
            ) {
                markTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
                viewModel.setLockNewInstalls(false)
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }

        setupFragmentResultListeners()
        initViews()
        setupSelfControlOptionLocks()
        setupListeners()
        observeViewModel()

        intent.getStringExtra(EXTRA_FOCUS_PACKAGE)?.takeIf { it.isNotBlank() }?.let { pkg ->
            binding.etSearch.setText(pkg)
        }

        viewModel.initialize(isLocalMode, wardId, wardName)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && isLocalMode) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || isDestroyed) return
        if (!ensureLocalAccessPermitted(showToastOnDeny = true)) {
            finish()
            return
        }
        if (isLocalMode && ::optionLockHelper.isInitialized) {
            optionLockHelper.refreshAllAttachedPills()
        } else if (!isLocalMode && ::guardianOptionLockHelper.isInitialized) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    private fun ensureLocalAccessPermitted(showToastOnDeny: Boolean): Boolean {
        if (!isLocalMode) return true
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.APP_MANAGER)
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            if (showToastOnDeny) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            }
            return false
        }
        return true
    }

    private fun applyWindowInsets() {
        val innerBottomBar = binding.layoutBottomBarAppManagerInner
        val baseL = innerBottomBar.paddingLeft
        val baseT = innerBottomBar.paddingTop
        val baseR = innerBottomBar.paddingRight
        val baseB = innerBottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootAppManager) { view, windowInsets ->
            val systemInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
            val isCompact = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE ||
                resources.configuration.screenHeightDp < 640 ||
                resources.configuration.fontScale >= 1.3f

            view.setPadding(systemInsets.left, systemInsets.top, systemInsets.right, 0)
            if (imeVisible && isCompact) {
                binding.cardBottomBarAppManager.visibility = android.view.View.GONE
                binding.rvAppsList.setPadding(
                    binding.rvAppsList.paddingLeft,
                    binding.rvAppsList.paddingTop,
                    binding.rvAppsList.paddingRight,
                    maxOf(systemInsets.bottom, imeInsets.bottom)
                )
            } else {
                binding.cardBottomBarAppManager.visibility = android.view.View.VISIBLE
                innerBottomBar.setPadding(baseL, baseT, baseR, baseB + maxOf(systemInsets.bottom, imeInsets.bottom))
                binding.rvAppsList.setPadding(
                    binding.rvAppsList.paddingLeft,
                    binding.rvAppsList.paddingTop,
                    binding.rvAppsList.paddingRight,
                    0
                )
            }
            windowInsets
        }
    }

    private fun setupSelfControlOptionLocks() {
        if (!isLocalMode) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbarAppManager,
                pageTargetId = LockTargetIds.PAGE_APP_MANAGER,
                pageTitle = getString(R.string.lock_target_page_app_manager)
            )
            bindNewInstallsLockPill(isGuardianLocked = false)
            return
        }
        optionLockHelper.bindToolbarPageLock(
            toolbar = binding.toolbarAppManager,
            pageTargetId = LockTargetIds.PAGE_APP_MANAGER,
            pageTitle = getString(R.string.lock_target_page_app_manager),
            section = SelfControlSection.APP_MANAGER
        )
        bindNewInstallsLockPill(isGuardianLocked = false)
    }

    private fun bindNewInstallsLockPill(isGuardianLocked: Boolean) {
        if (!isLocalMode) {
            val attachmentKey = wardId to LockTargetIds.APP_NEW_INSTALLS
            if (lastAttachedGuardianNewInstallsKey != attachmentKey) {
                lastAttachedGuardianNewInstallsKey = attachmentKey
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = binding.pillLockAppNewInstalls,
                    targetId = LockTargetIds.APP_NEW_INSTALLS,
                    title = LockTargetLabelResolver.resolveTargetLabel(this, LockTargetIds.APP_NEW_INSTALLS),
                    isCompactIconOnly = true
                )
            }
            return
        }
        binding.pillLockAppNewInstalls.isVisible = true
        optionLockHelper.attachTargetLockPill(
            pill = binding.pillLockAppNewInstalls,
            targetId = LockTargetIds.APP_NEW_INSTALLS,
            title = LockTargetLabelResolver.resolveTargetLabel(this, LockTargetIds.APP_NEW_INSTALLS),
            section = SelfControlSection.APP_MANAGER,
            isGuardianLocked = isGuardianLocked,
            isCompactIconOnly = true
        )
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(REQ_FREEZE_NEW_INSTALLS, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                clearTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
                viewModel.setLockNewInstalls(true)
            } else {
                bindLockNewInstallsSwitch(false)
                viewModel.setLockNewInstalls(false)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }
    }

    private fun initViews() {
        binding.toolbarAppManager.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        if (isLocalMode) {
            binding.toolbarAppManager.inflateMenu(R.menu.menu_remote_app_manager)
            binding.toolbarAppManager.setOnMenuItemClickListener { menuItem ->
                if (menuItem.itemId == R.id.action_repair_stuck_apps) {
                    viewModel.executeRepairStuckApps()
                    true
                } else {
                    false
                }
            }
        }

        binding.tvWardName.text = if (isLocalMode) {
            getString(R.string.self_control_local_app_manager_title)
        } else {
            getString(R.string.guardian_control_ward_name, wardName)
        }

        adapter = RemoteAppsAdapter(
            isLocalMode = isLocalMode,
            onAppClicked = { overview ->
                supportFragmentManager.showSafely("${AppControlBottomSheet.TAG}_${overview.packageName}") {
                    AppControlBottomSheet.newInstance(overview.packageName)
                }
            }
        )
        binding.rvAppsList.layoutManager = LinearLayoutManager(this)
        binding.rvAppsList.adapter = adapter
    }

    private fun setupListeners() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        bindLockNewInstallsSwitch(binding.switchLockNewInstalls.isChecked)

        binding.chipFilterAll.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.ALL) }
        binding.chipFilterFrozenNow.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.FROZEN_NOW) }
        binding.chipFilterDailyTimer.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.DAILY_TIMER) }
        binding.chipFilterScheduled.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.SCHEDULED) }
        binding.chipFilterFrozen247.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.FROZEN_247) }
        binding.chipFilterShields.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.PROTECTED_SHIELDS) }
        binding.chipFilterCurfewAllowed.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.CURFEW_ALLOWED) }
        binding.chipFilterPending.setOnClickListener { viewModel.selectFilter(ManagedAppFilter.NEW_PENDING) }

        binding.tvEmptyState.setOnClickListener {
            if (viewModel.uiState.value.allApps.isNotEmpty()) {
                binding.etSearch.setText("")
                viewModel.selectFilter(ManagedAppFilter.ALL)
            } else {
                viewModel.loadData()
            }
        }
        binding.btnSaveAppManagerChanges.setOnClickListener { handleSaveClicked() }
    }

    private fun handleSaveClicked() {
        if (!isLocalMode) {
            viewModel.saveChanges()
            return
        }
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        val state = viewModel.uiState.value
        if (!state.hasUnsavedChanges || state.isSaving || state.isLoading || state.isRepairing) return
        val weakened = computeUnverifiedWeakenedTargets(state)
        if (weakened.isEmpty()) {
            viewModel.saveChanges()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.APP_MANAGER,
            requestKey = REQ_UNLOCK_SAVE
        ) {
            viewModel.saveChanges()
        }
    }

    private fun computeUnverifiedWeakenedTargets(state: RemoteAppManagerUiState): Set<String> {
        val base = state.currentPolicy
        val initialBundle = base.copy(
            lockNewInstallsUntilApproved = state.initialLockNewInstalls,
            customBlacklistPackages = state.initialBlacklist,
            protectedAppPackages = state.initialProtectedApps,
            customCurfewWhitelistPackages = state.initialCurfewWhitelist,
            curfewVpnBypassPackages = state.initialCurfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.initialAppTimersMinutes,
                maxSessionMinutes = state.initialMaxSessionMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(
                appSchedules = state.initialAppSchedules
            )
        )
        val draftBundle = base.copy(
            lockNewInstallsUntilApproved = state.lockNewInstallsUntilApproved,
            customBlacklistPackages = state.customBlacklist,
            protectedAppPackages = state.protectedApps,
            customCurfewWhitelistPackages = state.customCurfewWhitelist,
            curfewVpnBypassPackages = state.curfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.appTimersMinutes,
                maxSessionMinutes = state.maxSessionMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(
                appSchedules = state.appSchedules
            )
        )
        val weakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initialBundle, draftBundle).toMutableSet()
        val addedCurfewAllow = (state.customCurfewWhitelist - state.initialCurfewWhitelist) +
            (state.curfewVpnBypass - state.initialCurfewVpnBypass)
        addedCurfewAllow.forEach { pkg ->
            if (pkg.isNotBlank()) weakened += LockTargetIds.appCurfewAllow(pkg)
        }
        weakened.removeAll { targetId ->
            when {
                targetId in authorizedTargetsInDraft -> true
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_DAILY_TIMER) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_DAILY_TIMER)
                    isDailyLimitAuthorized(pkg, state.appTimersMinutes[pkg])
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SESSION_LIMIT) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_SESSION_LIMIT)
                    isSessionLimitAuthorized(pkg, state.maxSessionMinutes[pkg])
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SCHEDULE) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_SCHEDULE)
                    isScheduleAuthorized(pkg, state.appSchedules[pkg].orEmpty(), base)
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_CURFEW_ALLOW) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_CURFEW_ALLOW)
                    isCurfewStateAuthorized(pkg, pkg in state.customCurfewWhitelist, pkg in state.curfewVpnBypass)
                }
                else -> false
            }
        }
        return weakened
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderUiState(state) }
                }
                launch {
                    viewModel.events.collect { event -> handleEvent(event) }
                }
                launch {
                    viewModel.localPolicyFlow.collect {
                        if (isFinishing || isDestroyed) return@collect
                        if (isLocalMode && !ensureLocalAccessPermitted(showToastOnDeny = true)) {
                            finish()
                        }
                    }
                }
            }
        }
    }

    private fun renderUiState(state: RemoteAppManagerUiState) {
        binding.progressBar.visibility = if (state.isLoading || state.isSaving || state.isRepairing) View.VISIBLE else View.GONE
        binding.tvEmptyState.visibility = if (state.isEmptyState) View.VISIBLE else View.GONE
        binding.rvAppsList.visibility = if (state.isEmptyState) View.GONE else View.VISIBLE

        if (state.isEmptyState) {
            binding.tvEmptyState.setText(
                if (state.allApps.isNotEmpty()) R.string.app_manager_empty_filtered else R.string.remote_app_manager_empty
            )
        }

        val dirty = state.hasUnsavedChanges
        binding.btnSaveAppManagerChanges.isEnabled = state.isSaveEnabled
        binding.btnSaveAppManagerChanges.alpha = if (state.isSaveEnabled) 1.0f else 0.5f
        backPressedCallback.isEnabled = dirty && (state.isLocalMode || !state.isPolicyLoadFailed)

        val isLockNewInstallsLockedByGuardian = state.isLocalMode &&
            state.currentPolicy.isSupervised &&
            !state.currentPolicy.selfControlNewAppsAllowed &&
            state.currentPolicy.lockNewInstallsUntilApproved
        binding.switchLockNewInstalls.isEnabled = state.isLocalMode || !state.isPolicyLoadFailed
        bindLockNewInstallsSwitch(state.lockNewInstallsUntilApproved, isLockNewInstallsLockedByGuardian)
        bindNewInstallsLockPill(isGuardianLocked = isLockNewInstallsLockedByGuardian)
        if (!state.isLocalMode && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            guardianOptionLockHelper.refreshAllAttachedPills()
        }

        renderFilterChips(state.selectedFilter, state.filterCounts, state.isLocalMode)
        adapter.submitList(state.displayedOverviews)
    }

    private fun renderFilterChips(
        selected: ManagedAppFilter,
        counts: ManagedAppCounts,
        localMode: Boolean
    ) {
        updateChip(binding.chipFilterAll, R.string.app_manager_filter_all, counts.all, selected == ManagedAppFilter.ALL)
        updateChip(binding.chipFilterFrozenNow, R.string.app_manager_filter_frozen_now, counts.frozenNow, selected == ManagedAppFilter.FROZEN_NOW)
        updateChip(binding.chipFilterDailyTimer, R.string.app_manager_filter_daily_timer, counts.dailyTimer, selected == ManagedAppFilter.DAILY_TIMER)
        updateChip(binding.chipFilterScheduled, R.string.app_manager_filter_scheduled, counts.scheduled, selected == ManagedAppFilter.SCHEDULED)
        updateChip(binding.chipFilterFrozen247, R.string.app_manager_filter_frozen_247, counts.frozen247, selected == ManagedAppFilter.FROZEN_247)
        updateChip(binding.chipFilterShields, R.string.app_manager_filter_shields, counts.protectedShields, selected == ManagedAppFilter.PROTECTED_SHIELDS)
        updateChip(binding.chipFilterCurfewAllowed, R.string.app_manager_filter_curfew, counts.curfewAllowed, selected == ManagedAppFilter.CURFEW_ALLOWED)

        val showPending = localMode && (counts.newPending > 0 || selected == ManagedAppFilter.NEW_PENDING)
        binding.chipFilterPending.visibility = if (showPending) View.VISIBLE else View.GONE
        if (showPending) {
            updateChip(binding.chipFilterPending, R.string.app_manager_filter_pending, counts.newPending, selected == ManagedAppFilter.NEW_PENDING)
        }
    }

    private fun updateChip(chip: Chip, labelRes: Int, count: Int, checked: Boolean) {
        val label = getString(R.string.app_manager_filter_count_format, getString(labelRes), count)
        if (chip.text?.toString() != label) {
            chip.text = label
        }
        if (chip.isChecked != checked) {
            chip.isChecked = checked
        }
    }

    private fun bindLockNewInstallsSwitch(
        checked: Boolean,
        isLockedByGuardian: Boolean = false
    ) {
        binding.switchLockNewInstalls.setOnCheckedChangeListener(null)
        if (binding.switchLockNewInstalls.isChecked != checked) {
            binding.switchLockNewInstalls.isChecked = checked
        }
        binding.switchLockNewInstalls.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                showFreezeNewInstallsConfirmationDialog()
            } else if (isLockedByGuardian) {
                bindLockNewInstallsSwitch(true, isLockedByGuardian = true)
                Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            } else if (isLocalMode &&
                !isTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS) &&
                lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_NEW_INSTALLS, viewModel.uiState.value.currentPolicy)
            ) {
                bindLockNewInstallsSwitch(true, isLockedByGuardian = false)
                optionLockHelper.interceptWeakeningAction(
                    targetId = LockTargetIds.APP_NEW_INSTALLS,
                    section = SelfControlSection.APP_MANAGER,
                    requestKey = REQ_UNLOCK_NEW_INSTALLS
                ) {
                    markTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
                    viewModel.setLockNewInstalls(false)
                }
            } else {
                viewModel.setLockNewInstalls(false)
            }
        }
    }

    private fun handleEvent(event: RemoteAppManagerEvent) {
        when (event) {
            is RemoteAppManagerEvent.ShowToastRes -> {
                val len = if (event.isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                Toast.makeText(this, event.resId, len).show()
            }
            is RemoteAppManagerEvent.ShowToastString -> {
                val len = if (event.isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                Toast.makeText(this, event.message, len).show()
            }
            is RemoteAppManagerEvent.SaveSuccess -> {
                clearAllDraftAuthorizations()
                lockStore.revokeVerifiedAccessWindow()
                backPressedCallback.isEnabled = false
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun showFreezeNewInstallsConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_FREEZE_NEW_INSTALLS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_FREEZE_NEW_INSTALLS,
                titleRes = R.string.dialog_freeze_new_installs_title,
                messageRes = R.string.dialog_freeze_new_installs_msg,
                positiveRes = R.string.btn_confirm_freeze_new_installs,
                negativeRes = android.R.string.cancel,
                cancelable = false
            )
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
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_WARD_NAME = "extra_ward_name"
        const val EXTRA_IS_LOCAL = "extra_is_local"
        const val EXTRA_FOCUS_PACKAGE = "extra_focus_package"
        private const val REQ_FREEZE_NEW_INSTALLS = "req_ram_freeze_new_installs"
        private const val TAG_FREEZE_NEW_INSTALLS = "tag_ram_freeze_new_installs"
        private const val REQ_DISCARD_CHANGES = "req_ram_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_ram_discard_changes"
        private const val REQ_UNLOCK_NEW_INSTALLS = "req_ram_unlock_new_installs"
        private const val REQ_UNLOCK_SAVE = "req_ram_unlock_save"
        private const val PREFIX_APP_TARGET = "opt:app:"
        private const val SUFFIX_DAILY_TIMER = ":daily_timer"
        private const val SUFFIX_SESSION_LIMIT = ":session_limit"
        private const val SUFFIX_SCHEDULE = ":schedule"
        private const val SUFFIX_CURFEW_ALLOW = ":curfew_allow"
    }
}
