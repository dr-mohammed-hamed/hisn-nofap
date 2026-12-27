package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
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
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.analytics.ui.AppGroupsActivity
import com.drmohammed.antiporn.appmanager.domain.ManagedAppCounts
import com.drmohammed.antiporn.appmanager.domain.ManagedAppFilter
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityRemoteAppManagerBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnChipBarMath
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.common.smoothScrollChipIntoCenter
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
import org.json.JSONObject
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Unified App Manager hub supporting both Self-Control local mode (`EXTRA_IS_REMOTE = false`)
 * and Remote Guardian management (`EXTRA_IS_REMOTE = true`).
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
    private var pendingNewInstallFreezeConfigJson: String? = null
    private var authorizedNewInstallFreezeConfigJson: String? = null
    private var pendingPrefillFreezePackage: String? = null
    private var isImeCompactHidden: Boolean = false

    fun isTargetAuthorizedInDraft(targetId: String): Boolean = targetId in authorizedTargetsInDraft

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
            targetId == LockTargetIds.APP_NEW_INSTALLS -> {
                authorizedNewInstallFreezeConfigJson = null
                authorizedTargetsInDraft.remove(targetId)
            }
            else -> authorizedTargetsInDraft.remove(targetId)
        }
    }

    fun isDailyLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedDailyLimits.containsKey(packageName)) return false
        val authorized = authorizedDailyLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
    }

    fun isSessionLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedSessionLimits.containsKey(packageName)) return false
        val authorized = authorizedSessionLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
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

    private fun parseFreezeConfigJson(raw: String?, contextLabel: String): com.drmohammed.antiporn.core.model.NewInstallFreezeConfig? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            com.drmohammed.antiporn.core.model.NewInstallFreezeConfig.fromJson(JSONObject(raw))
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed parsing NewInstallFreezeConfig JSON (%s)", contextLabel)
        }.getOrNull()
    }

    private fun isNewInstallFreezeConfigAuthorized(
        desired: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
    ): Boolean {
        val authorized = parseFreezeConfigJson(authorizedNewInstallFreezeConfigJson, "authorized") ?: return false
        return !com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(authorized, desired)
    }

    private fun clearAllDraftAuthorizations() {
        authorizedTargetsInDraft.clear()
        authorizedDailyLimits.clear()
        authorizedSessionLimits.clear()
        authorizedSchedules.clear()
        authorizedCurfewStates.clear()
        pendingNewInstallFreezeConfigJson = null
        authorizedNewInstallFreezeConfigJson = null
    }

    private fun extractAppPackage(targetId: String, suffix: String): String =
        targetId.removePrefix(PREFIX_APP_TARGET).removeSuffix(suffix)

    private val subScreenPolicyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val updatedPolicy = RemotePolicyHandoffCache.resolveFromIntent(
                result.data,
                WaqfaSettingsActivity.EXTRA_POLICY_JSON
            )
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

        isLocalMode = resolveIsLocalMode(intent, defaultLocal = false)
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
        pendingNewInstallFreezeConfigJson = savedInstanceState?.getString(STATE_PENDING_NEW_INSTALL_FREEZE)
        authorizedNewInstallFreezeConfigJson = savedInstanceState?.getString(STATE_AUTHORIZED_NEW_INSTALL_FREEZE)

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
            binding.bannerLockStatus?.let { bannerBinding ->
                com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                    context = this,
                    binding = bannerBinding,
                    lockStore = lockStore,
                    lifecycleOwner = this
                ).bindProvider {
                    val dynamicAppIds = lockStore.getAllLockedTargetIds()
                        .filter { it.startsWith("opt:app:") && !it.startsWith("opt:app_group:") }
                    listOf(
                        LockTargetIds.PAGE_APP_MANAGER,
                        LockTargetIds.APP_NEW_INSTALLS,
                        LockTargetIds.APP_SESSION_COOLDOWN
                    ) + dynamicAppIds
                }
            }
            optionLockHelper.registerSaveChainHandler(REQ_UNLOCK_SAVE, SelfControlSection.APP_MANAGER) {
                viewModel.saveChanges()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_SAVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
            optionLockHelper.registerSingleUnlockHandler(
                REQ_UNLOCK_NEW_INSTALLS,
                LockTargetIds.APP_NEW_INSTALLS
            ) {
                val pending = parseFreezeConfigJson(pendingNewInstallFreezeConfigJson, "pending_unlock")
                pendingNewInstallFreezeConfigJson = null
                val targetCfg = pending ?: return@registerSingleUnlockHandler
                viewModel.commitLocalNewInstallFreezeConfig(targetCfg)
            }
            selfControlGuard.reattachPendingUnlock(
                activity = this,
                fragmentManager = supportFragmentManager,
                lifecycleOwner = this,
                requestKey = REQ_UNLOCK_APP_GROUPS,
                savedPendingBundle = savedInstanceState?.getBundle(STATE_PENDING_APP_GROUPS_GUARD)
            ) { result ->
                if (result.granted && !isFinishing && !isDestroyed) {
                    startActivity(Intent(this, AppGroupsActivity::class.java))
                }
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
        if (savedInstanceState == null) {
            pendingPrefillFreezePackage = intent.getStringExtra(EXTRA_PREFILL_FREEZE_PACKAGE)
                ?.takeIf { it.isNotBlank() }
        }

        viewModel.initialize(isLocalMode, wardId, wardName)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val incomingIsLocal = resolveIsLocalMode(intent, defaultLocal = false)
        if (incomingIsLocal != isLocalMode) {
            val relaunch = Intent(intent).apply {
                flags = intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP.inv()
            }
            startActivity(relaunch)
            finish()
            return
        }
        setIntent(intent)
        intent.getStringExtra(EXTRA_PREFILL_FREEZE_PACKAGE)?.takeIf { it.isNotBlank() }?.let { pkg ->
            pendingPrefillFreezePackage = pkg
            if (!viewModel.uiState.value.isLoading) {
                consumePendingPrefillFreezePackage(viewModel.uiState.value)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && isLocalMode) {
            optionLockHelper.exportPendingUnlocks(outState)
            selfControlGuard.exportPendingFlow(REQ_UNLOCK_APP_GROUPS)?.let {
                outState.putBundle(STATE_PENDING_APP_GROUPS_GUARD, it)
            }
        }
        outState.putString(STATE_PENDING_NEW_INSTALL_FREEZE, pendingNewInstallFreezeConfigJson)
        outState.putString(STATE_AUTHORIZED_NEW_INSTALL_FREEZE, authorizedNewInstallFreezeConfigJson)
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
            isImeCompactHidden = imeVisible && isCompact
            if (isImeCompactHidden) {
                binding.cardBottomBarAppManager.visibility = View.GONE
                binding.rvAppsList.setPadding(
                    binding.rvAppsList.paddingLeft,
                    binding.rvAppsList.paddingTop,
                    binding.rvAppsList.paddingRight,
                    maxOf(systemInsets.bottom, imeInsets.bottom)
                )
            } else {
                val s = viewModel.uiState.value
                binding.cardBottomBarAppManager.visibility =
                    if (s.hasUnsavedChanges && !s.isSaving) View.VISIBLE else View.GONE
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
            isCompactIconOnly = true,
            hideWhenUnlocked = false
        )
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            NewInstallFreezeConfigBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val raw = bundle.getString(NewInstallFreezeConfigBottomSheet.RESULT_CONFIG_JSON)
                ?: return@setFragmentResultListener
            val draftConfig = parseFreezeConfigJson(raw, "sheet_result") ?: return@setFragmentResultListener
            handleNewInstallFreezeConfigSelected(draftConfig)
        }

        supportFragmentManager.setFragmentResultListener(
            MatchedInstalledAppsDialogFragment.REQUEST_KEY,
            this
        ) { _, bundle ->
            val selected = bundle.getStringArrayList(MatchedInstalledAppsDialogFragment.RESULT_SELECTED_PACKAGES)
                .orEmpty()
            if (selected.isNotEmpty()) {
                viewModel.freezeMatchedInstalledAppsToPending(selected)
            }
        }

        supportFragmentManager.setFragmentResultListener(
            REQ_CONFIRM_FREEZE_ALL,
            this
        ) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                clearTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
                val allConfig = com.drmohammed.antiporn.core.model.NewInstallFreezeConfig(
                    mode = com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
                )
                if (isLocalMode) {
                    viewModel.commitLocalNewInstallFreezeConfig(allConfig)
                } else {
                    viewModel.setNewInstallFreezeConfig(allConfig)
                }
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
                when (menuItem.itemId) {
                    R.id.action_repair_stuck_apps -> {
                        viewModel.executeRepairStuckApps()
                        true
                    }
                    R.id.action_system_apps_manager -> {
                        openSystemAppsManager()
                        true
                    }
                    else -> false
                }
            }
        }

        binding.cardAppGroupsEntry.isVisible = isLocalMode
        if (isLocalMode) {
            binding.toolbarAppManager.title = getString(R.string.local_app_manager_toolbar_title)
            binding.tvWardName.isVisible = false
        } else {
            binding.toolbarAppManager.title = if (wardName.isNotBlank()) {
                getString(R.string.remote_app_manager_toolbar_title_format, wardName)
            } else {
                getString(R.string.remote_app_manager_title)
            }
            binding.tvWardName.isVisible = true
            binding.tvWardName.text = getString(R.string.guardian_control_ward_name, wardName)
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

    private fun openAppGroupsWithGate() {
        if (!isLocalMode || isFinishing || isDestroyed) return
        if (!SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.APP_GROUPS)) {
            HisnFeedback.show(
                anchorContainer = binding.layoutRootAppManager,
                messageRes = R.string.self_control_section_locked_by_guardian,
                severity = HisnFeedback.Severity.WARNING
            )
            return
        }
        selfControlGuard.requireUnlockForTarget(
            activity = this,
            fragmentManager = supportFragmentManager,
            lifecycleOwner = this,
            requestKey = REQ_UNLOCK_APP_GROUPS,
            targetId = LockTargetIds.PAGE_APP_GROUPS,
            section = SelfControlSection.APP_GROUPS
        ) { result ->
            if (result.granted && !isFinishing && !isDestroyed) {
                startActivity(Intent(this, AppGroupsActivity::class.java))
            }
        }
    }

    private fun openSystemAppsManager() {
        if (!com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
            return
        }
        val policy = viewModel.uiState.value.currentPolicy
        val isReadOnly = policy.isSupervised && !policy.selfControlAppsAllowed
        val intent = Intent(
            this,
            com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity::class.java
        ).apply {
            putExtra(
                com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity.EXTRA_FROM_APP_MANAGER,
                true
            )
            putExtra(
                com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity.EXTRA_READ_ONLY,
                isReadOnly
            )
        }
        startActivity(intent)
    }

    private fun setupListeners() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.cardFreezeNewInstalls.setOnClickListener {
            openNewInstallFreezeConfigSheet()
        }
        binding.cardAppGroupsEntry.setOnClickListener {
            openAppGroupsWithGate()
        }

        val filterChips = listOf(
            binding.chipFilterAll to ManagedAppFilter.ALL,
            binding.chipFilterFrozenNow to ManagedAppFilter.FROZEN_NOW,
            binding.chipFilterDailyTimer to ManagedAppFilter.DAILY_TIMER,
            binding.chipFilterScheduled to ManagedAppFilter.SCHEDULED,
            binding.chipFilterFrozen247 to ManagedAppFilter.FROZEN_247,
            binding.chipFilterShields to ManagedAppFilter.PROTECTED_SHIELDS,
            binding.chipFilterCurfewAllowed to ManagedAppFilter.CURFEW_ALLOWED,
            binding.chipFilterPending to ManagedAppFilter.NEW_PENDING
        )
        filterChips.forEach { (chip, filter) ->
            chip.setOnClickListener {
                viewModel.selectFilter(filter)
                binding.hsvFilterChips.smoothScrollChipIntoCenter(it)
            }
        }

        binding.btnEmptyStateReset.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.allApps.isEmpty()) {
                viewModel.loadData()
            } else if (state.searchQuery.isNotBlank()) {
                binding.etSearch.setText("")
            } else {
                viewModel.selectFilter(ManagedAppFilter.ALL)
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
        val (weakened, strengthened) = computeUnverifiedWeakenedAndStrengthenedTargets(state)
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            viewModel.saveChanges()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.APP_MANAGER,
            requestKey = REQ_UNLOCK_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            }
        ) {
            viewModel.saveChanges()
        }
    }

    private fun computeUnverifiedWeakenedAndStrengthenedTargets(
        state: RemoteAppManagerUiState
    ): Pair<Set<String>, Set<String>> {
        val base = state.currentPolicy
        val initialBundle = base.copy(
            lockNewInstallsUntilApproved = state.initialLockNewInstalls,
            newInstallFreezeConfig = state.initialNewInstallFreezeConfig,
            customBlacklistPackages = state.initialBlacklist,
            protectedAppPackages = state.initialProtectedApps,
            customCurfewWhitelistPackages = state.initialCurfewWhitelist,
            curfewVpnBypassPackages = state.initialCurfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.initialAppTimersMinutes,
                maxSessionMinutes = state.initialMaxSessionMinutes,
                sessionCooldownMinutes = state.initialSessionCooldownMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(
                appSchedules = state.initialAppSchedules
            )
        )
        val draftBundle = base.copy(
            lockNewInstallsUntilApproved = state.lockNewInstallsUntilApproved,
            newInstallFreezeConfig = state.newInstallFreezeConfig,
            customBlacklistPackages = state.customBlacklist,
            protectedAppPackages = state.protectedApps,
            customCurfewWhitelistPackages = state.customCurfewWhitelist,
            curfewVpnBypassPackages = state.curfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.appTimersMinutes,
                maxSessionMinutes = state.maxSessionMinutes,
                sessionCooldownMinutes = state.sessionCooldownMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(
                appSchedules = state.appSchedules
            )
        )
        val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initialBundle, draftBundle)
        val weakened = rawWeakened.toMutableSet()
        val addedCurfewAllow = (state.customCurfewWhitelist - state.initialCurfewWhitelist) +
            (state.curfewVpnBypass - state.initialCurfewVpnBypass)
        addedCurfewAllow.forEach { pkg ->
            if (pkg.isNotBlank()) weakened += LockTargetIds.appCurfewAllow(pkg)
        }
        weakened.removeAll { targetId ->
            when {
                targetId == LockTargetIds.APP_NEW_INSTALLS -> {
                    isNewInstallFreezeConfigAuthorized(state.newInstallFreezeConfig)
                }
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
        val strengthened = PolicyWeakeningDiffEvaluator.evaluateAppControls(draftBundle, initialBundle) - rawWeakened
        return weakened to strengthened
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
        val showEmpty = !state.isLoading && state.isEmptyState
        binding.layoutEmptyState.isVisible = showEmpty
        binding.rvAppsList.visibility = if (showEmpty) View.GONE else View.VISIBLE

        if (!state.isLocalMode && state.wardName.isNotBlank()) {
            val expectedTitle = getString(R.string.remote_app_manager_toolbar_title_format, state.wardName)
            if (binding.toolbarAppManager.title?.toString() != expectedTitle) {
                binding.toolbarAppManager.title = expectedTitle
            }
        }

        if (showEmpty) {
            if (state.allApps.isNotEmpty()) {
                binding.tvEmptyState.setText(R.string.app_manager_empty_search_title)
                if (state.selectedFilter != ManagedAppFilter.ALL) {
                    val activeFilterLabel = getString(resolveFilterLabelRes(state.selectedFilter))
                    binding.tvEmptyStateFilterHint.text = getString(
                        R.string.app_manager_empty_active_filter_hint,
                        activeFilterLabel
                    )
                    binding.tvEmptyStateFilterHint.isVisible = true
                } else {
                    binding.tvEmptyStateFilterHint.isVisible = false
                }
                binding.btnEmptyStateReset.setText(
                    if (state.searchQuery.isNotBlank()) R.string.btn_clear_search else R.string.btn_reset_filters
                )
                binding.btnEmptyStateReset.isVisible = true
            } else {
                binding.tvEmptyState.setText(R.string.remote_app_manager_empty)
                binding.tvEmptyStateFilterHint.isVisible = false
                binding.btnEmptyStateReset.setText(R.string.btn_retry)
                binding.btnEmptyStateReset.isVisible = true
            }
        }

        val dirty = state.hasUnsavedChanges
        binding.cardBottomBarAppManager.isVisible = dirty && !state.isSaving && !isImeCompactHidden
        binding.btnSaveAppManagerChanges.isEnabled = state.isSaveEnabled
        binding.btnSaveAppManagerChanges.alpha = if (state.isSaveEnabled) 1.0f else 0.5f
        backPressedCallback.isEnabled = dirty && (state.isLocalMode || !state.isPolicyLoadFailed)

        val isLockNewInstallsLockedByGuardian = state.isLocalMode &&
            state.currentPolicy.isSupervised &&
            !state.currentPolicy.selfControlNewAppsAllowed &&
            state.currentPolicy.isAnyNewInstallFreezeActive()
        val freezeCardEnabled = state.isLocalMode || !state.isPolicyLoadFailed
        binding.cardFreezeNewInstalls.isEnabled = freezeCardEnabled
        binding.cardFreezeNewInstalls.alpha = if (freezeCardEnabled) 1.0f else 0.5f
        binding.tvNewInstallsStatusSummary.text = formatNewInstallFreezeSummary(state.newInstallFreezeConfig)
        bindNewInstallsLockPill(isGuardianLocked = isLockNewInstallsLockedByGuardian)
        if (!state.isLocalMode && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            guardianOptionLockHelper.refreshAllAttachedPills()
        }

        renderFilterChips(state.selectedFilter, state.filterCounts, state.isLocalMode)
        adapter.submitList(state.displayedOverviews)

        if (!state.isLoading && pendingPrefillFreezePackage != null) {
            consumePendingPrefillFreezePackage(state)
        }
    }

    private fun consumePendingPrefillFreezePackage(state: RemoteAppManagerUiState) {
        val pkg = pendingPrefillFreezePackage ?: return
        pendingPrefillFreezePackage = null
        if (state.isLocalMode && !SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.NEW_APPS)) {
            HisnFeedback.show(
                anchorContainer = binding.layoutRootAppManager,
                messageRes = R.string.self_control_section_locked_by_guardian,
                severity = HisnFeedback.Severity.WARNING
            )
            return
        }
        openNewInstallFreezeConfigSheet(prefillPackage = pkg)
    }

    private fun resolveFilterLabelRes(filter: ManagedAppFilter): Int = when (filter) {
        ManagedAppFilter.ALL -> R.string.app_manager_filter_all
        ManagedAppFilter.FROZEN_NOW -> R.string.app_manager_filter_frozen_now
        ManagedAppFilter.DAILY_TIMER -> R.string.app_manager_filter_daily_timer
        ManagedAppFilter.SCHEDULED -> R.string.app_manager_filter_scheduled
        ManagedAppFilter.FROZEN_247 -> R.string.app_manager_filter_frozen_247
        ManagedAppFilter.PROTECTED_SHIELDS -> R.string.app_manager_filter_shields
        ManagedAppFilter.CURFEW_ALLOWED -> R.string.app_manager_filter_curfew
        ManagedAppFilter.NEW_PENDING -> R.string.app_manager_filter_pending
    }

    private fun renderFilterChips(
        selected: ManagedAppFilter,
        counts: ManagedAppCounts,
        localMode: Boolean
    ) {
        updateChip(binding.chipFilterAll, R.string.app_manager_filter_all, counts.all, selected == ManagedAppFilter.ALL, isAllFilter = true)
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

    private fun updateChip(
        chip: Chip,
        labelRes: Int,
        count: Int,
        checked: Boolean,
        isAllFilter: Boolean = false
    ) {
        val baseLabel = getString(labelRes)
        val label = if (count > 0 || isAllFilter) {
            getString(R.string.app_manager_filter_count_format, baseLabel, count)
        } else {
            baseLabel
        }
        if (chip.text?.toString() != label) {
            chip.text = label
        }
        if (chip.isChecked != checked) {
            chip.isChecked = checked
        }
        chip.alpha = HisnChipBarMath.filterChipAlpha(count = count, isChecked = checked, isAllFilter = isAllFilter)
    }

    private fun openNewInstallFreezeConfigSheet(prefillPackage: String? = null) {
        if (isFinishing || isDestroyed) return
        val state = viewModel.uiState.value
        val installedArgs = ArrayList(
            state.allApps.map { "${it.appName}|${it.packageName}" }
        )
        supportFragmentManager.showSafely(NewInstallFreezeConfigBottomSheet.TAG) {
            NewInstallFreezeConfigBottomSheet.newInstance(
                initialConfig = state.newInstallFreezeConfig,
                installedApps = installedArgs,
                prefillPackage = prefillPackage,
                isRemote = !isLocalMode
            )
        }
    }

    private fun handleNewInstallFreezeConfigSelected(
        draftConfig: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
    ) {
        if (isFinishing || isDestroyed) return
        val state = viewModel.uiState.value
        val normDraft = draftConfig.normalized()
        val isSwitchingToAll = normDraft.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL &&
            state.newInstallFreezeConfig.normalized().mode != com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL
        if (isSwitchingToAll) {
            supportFragmentManager.showSafely(TAG_CONFIRM_FREEZE_ALL) {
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

        val applyConfig: (com.drmohammed.antiporn.core.model.NewInstallFreezeConfig) -> Unit = { cfg ->
            if (isLocalMode) {
                viewModel.commitLocalNewInstallFreezeConfig(cfg)
            } else {
                viewModel.setNewInstallFreezeConfig(cfg)
            }
        }

        val isWeakening = com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator.isWeakening(
            initial = state.initialNewInstallFreezeConfig,
            draft = normDraft
        )
        if (!isWeakening) {
            clearTargetAuthorizedInDraft(LockTargetIds.APP_NEW_INSTALLS)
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
        if (isLocalMode &&
            lockStore.isTargetEffectivelyLocked(LockTargetIds.APP_NEW_INSTALLS, state.currentPolicy)
        ) {
            pendingNewInstallFreezeConfigJson = normDraft.toJson().toString()
            optionLockHelper.interceptWeakeningAction(
                targetId = LockTargetIds.APP_NEW_INSTALLS,
                section = SelfControlSection.APP_MANAGER,
                requestKey = REQ_UNLOCK_NEW_INSTALLS
            ) {
                pendingNewInstallFreezeConfigJson = null
                applyConfig(normDraft)
            }
        } else {
            applyConfig(normDraft)
        }
    }

    private fun formatNewInstallFreezeSummary(
        config: com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
    ): String {
        val norm = config.normalized()
        return when (norm.mode) {
            com.drmohammed.antiporn.core.model.NewInstallFreezeMode.OFF ->
                getString(R.string.freeze_summary_off)
            com.drmohammed.antiporn.core.model.NewInstallFreezeMode.ALL ->
                getString(R.string.freeze_summary_all)
            com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM -> {
                val rulesCount = norm.frozenCategories.size +
                    (if (norm.freezeUnmanagedBrowsers) 1 else 0) +
                    (if (norm.freezeVpnApps) 1 else 0)
                val appsCount = norm.customPackages.size
                val rulesText = resources.getQuantityString(R.plurals.freeze_rules_count, rulesCount, rulesCount)
                val appsText = resources.getQuantityString(R.plurals.freeze_apps_count, appsCount, appsCount)
                getString(R.string.freeze_summary_custom, rulesText, appsText)
            }
        }
    }

    private fun showFreezeInstalledMatchesDialog(
        matches: List<com.drmohammed.antiporn.core.policy.MatchedInstalledApp>
    ) {
        if (isFinishing || isDestroyed || matches.isEmpty()) return
        supportFragmentManager.showSafely(MatchedInstalledAppsDialogFragment.TAG) {
            MatchedInstalledAppsDialogFragment.newInstance(matches)
        }
    }

    private fun handleEvent(event: RemoteAppManagerEvent) {
        val anchorBar = if (binding.cardBottomBarAppManager.isVisible) binding.cardBottomBarAppManager else null
        when (event) {
            is RemoteAppManagerEvent.ShowToastRes -> {
                val isOfflineSaveFail = !isLocalMode &&
                    event.allowOfflineFallback &&
                    event.resId == R.string.toast_app_manager_save_failed && (
                        !NetworkConnectivityMonitor.isOnlineNow(this) ||
                            PolicyRepository.getInstance(this).lastRemotePushFailureWasOffline
                        )
                HisnFeedback.show(
                    anchorContainer = binding.layoutRootAppManager,
                    messageRes = if (isOfflineSaveFail) R.string.toast_remote_save_offline_draft_kept else event.resId,
                    severity = if (isOfflineSaveFail || event.isLong) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.INFO,
                    anchorView = anchorBar
                )
            }
            is RemoteAppManagerEvent.ShowToastString -> {
                HisnFeedback.show(
                    anchorContainer = binding.layoutRootAppManager,
                    message = event.message,
                    severity = if (event.isLong) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.INFO,
                    anchorView = anchorBar
                )
            }
            is RemoteAppManagerEvent.ShowPluralToastRes -> {
                val msg = resources.getQuantityString(event.pluralResId, event.quantity, event.quantity)
                HisnFeedback.show(
                    anchorContainer = binding.layoutRootAppManager,
                    message = msg,
                    severity = HisnFeedback.Severity.SUCCESS,
                    anchorView = anchorBar
                )
            }
            is RemoteAppManagerEvent.InstantSaveResult -> {
                val isSheetShowing = supportFragmentManager.fragments.any {
                    it is AppControlBottomSheet && it.isVisible
                }
                if (!isSheetShowing) {
                    if (event.success) {
                        HisnFeedback.show(
                            anchorContainer = binding.layoutRootAppManager,
                            messageRes = R.string.app_control_saved_instant,
                            severity = HisnFeedback.Severity.SUCCESS,
                            anchorView = anchorBar
                        )
                    } else {
                        HisnFeedback.show(
                            anchorContainer = binding.layoutRootAppManager,
                            messageRes = event.errorResId ?: R.string.toast_app_manager_save_failed,
                            severity = HisnFeedback.Severity.ERROR,
                            anchorView = anchorBar
                        )
                    }
                }
            }
            is RemoteAppManagerEvent.PromptFreezeInstalledMatches -> {
                showFreezeInstalledMatchesDialog(event.matches)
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
        private const val REQ_CONFIRM_FREEZE_ALL = "req_ram_confirm_freeze_all"
        private const val TAG_CONFIRM_FREEZE_ALL = "tag_ram_confirm_freeze_all"
        private const val REQ_UNLOCK_NEW_INSTALLS = "req_ram_unlock_new_installs"
        private const val REQ_UNLOCK_APP_GROUPS = "req_ram_unlock_app_groups"
        private const val STATE_PENDING_APP_GROUPS_GUARD = "state_pending_app_groups_guard"
        private const val REQ_UNLOCK_SAVE = "req_ram_unlock_save"
        private const val STATE_PENDING_NEW_INSTALL_FREEZE = "state_pending_new_install_freeze"
        private const val STATE_AUTHORIZED_NEW_INSTALL_FREEZE = "state_authorized_new_install_freeze"
        private const val TAG = "Hisn_RemoteAppMgrAct"
        private const val PREFIX_APP_TARGET = "opt:app:"
        private const val SUFFIX_DAILY_TIMER = ":daily_timer"
        private const val SUFFIX_SESSION_LIMIT = ":session_limit"
        private const val SUFFIX_SCHEDULE = ":schedule"
        private const val SUFFIX_CURFEW_ALLOW = ":curfew_allow"
    }
}
