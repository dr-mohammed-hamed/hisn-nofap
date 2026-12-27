package com.drmohammed.antiporn.hiddenbrowser.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationUiHelper
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutPromptHelper
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityHiddenBrowserShieldSettingsBinding
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.Locale

/**
 * Settings Activity for Hidden Browser Shield.
 * Supports both local Self-Control and remote Guardian Control modes.
 */
class HiddenBrowserShieldSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHiddenBrowserShieldSettingsBinding
    private val viewModel: HiddenBrowserShieldSettingsViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var appsAdapter: HiddenBrowserSelectedAppsAdapter
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    private var isRemote = false
    private val authorizedInDraft = mutableSetOf<String>()
    private var authorizedAppsSnapshot: Map<String, HiddenBrowserBlockMode>? = null
    private var isBindingUi = false
    private var isCustomFreezeSelected = false
    private var initializedFreezeChipSelection = false
    private var awaitingA11yReturn = false
    private var lastFortressIds: List<String> = emptyList()
    private var lastRenderedAppRules: Map<String, HiddenBrowserBlockMode>? = null
    private var lastRenderedDisplayInfo: Map<String, String>? = null
    private var lastRenderedEditableState: Pair<Boolean, Boolean>? = null
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val state = viewModel.uiState.value
            if (state.isLoading) return
            if (viewModel.hasUnsavedChanges()) {
                showDiscardConfirmationDialog()
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_CUSTOM_FREEZE_SELECTED)) {
            isCustomFreezeSelected = savedInstanceState.getBoolean(KEY_CUSTOM_FREEZE_SELECTED, false)
            initializedFreezeChipSelection = true
        }
        binding = ActivityHiddenBrowserShieldSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID)
        val handoffToken = intent.getStringExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN)
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

        if (!isRemote && !ensureLocalAccessPermitted()) {
            finish()
            return
        }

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
                GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[targetId])
            },
            onModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        if (!isRemote) {
            savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let {
                authorizedInDraft.addAll(it)
            }
            val savedSnapKeys = savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_APPS_SNAP_KEYS)
            val savedSnapModes = savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_APPS_SNAP_MODES)
            if (savedSnapKeys != null && savedSnapModes != null && savedSnapKeys.size == savedSnapModes.size) {
                val restored = LinkedHashMap<String, HiddenBrowserBlockMode>(savedSnapKeys.size)
                for (i in savedSnapKeys.indices) {
                    restored[savedSnapKeys[i]] = HiddenBrowserBlockMode.fromString(savedSnapModes[i])
                }
                authorizedAppsSnapshot = restored
            }
            optionLockHelper.observeLockStoreUpdates()
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    LockTargetIds.PAGE_HIDDEN_BROWSER,
                    LockTargetIds.HB_MASTER,
                    LockTargetIds.HB_APPS,
                    LockTargetIds.HB_REACTION
                )
            )
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_HB_SAVE,
                SelfControlSection.HIDDEN_BROWSER_SHIELD
            ) {
                binding.btnSaveHiddenBrowserSettings.isEnabled = false
                viewModel.saveSettings()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_HB_SAVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
            optionLockHelper.registerSingleUnlockHandler(
                REQ_UNLOCK_HB_MASTER,
                LockTargetIds.HB_MASTER
            ) {
                authorizedInDraft += LockTargetIds.HB_MASTER
                viewModel.setMasterEnabled(false)
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }

        setupToolbar(isRemote)
        setupSelfControlOptionLocks()
        setupRecyclerView()
        setupListeners()
        observeUiState()

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                authorizedInDraft.remove(LockTargetIds.HB_MASTER)
                viewModel.setMasterEnabled(true)
                saveSettingsWithLockCheck()
            },
            onSaveWithoutEnabling = {
                saveSettingsWithLockCheck()
            },
            onCancelled = {
                val dirty = viewModel.hasUnsavedChanges()
                binding.btnSaveHiddenBrowserSettings.isEnabled = dirty && !viewModel.uiState.value.isLoading
            }
        )

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        viewModel.initialize(isRemote, wardId, handoffToken, policyJson)
        if (isRemote && savedInstanceState != null) {
            restoreDraftGuardianLocks(savedInstanceState)
        }
    }

    private fun restoreDraftGuardianLocks(savedInstanceState: Bundle) {
        val raw = savedInstanceState.getString(KEY_DRAFT_GUARDIAN_LOCKS_JSON)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val restored = runCatching { GuardianTargetLocksCodec.fromJson(JSONObject(raw)) }
            .onFailure { Timber.tag(TAG).w(it, "Failed restoring draft guardian locks") }
            .getOrNull()
            ?: return
        val current = viewModel.uiState.value.guardianLockedTargets
        if (current == restored) return
        for (removedKey in current.keys - restored.keys) {
            viewModel.setGuardianTargetLockMode(removedKey, null)
        }
        for ((key, wireValue) in restored) {
            if (current[key] != wireValue) {
                viewModel.setGuardianTargetLockMode(key, GuardianTargetLockMode.fromWireValue(wireValue))
            }
        }
    }

    private fun readCurrentPolicyOrNull() = runCatching {
        PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
    }.onFailure {
        Timber.tag(TAG).e(it, "Failed reading current policy")
    }.getOrNull()

    override fun onResume() {
        super.onResume()
        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        if (!isRemote && !ensureLocalAccessPermitted()) {
            finish()
            return
        }
        if (!isRemote && ::optionLockHelper.isInitialized) {
            optionLockHelper.refreshAllAttachedPills()
        } else if (isRemote && ::guardianOptionLockHelper.isInitialized) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
        viewModel.refreshEngineStatus()
        consumeAwaitingA11yReturnIfActive(viewModel.uiState.value.isAccessibilityActive)
    }

    private fun consumeAwaitingA11yReturnIfActive(isAccessibilityActive: Boolean) {
        if (awaitingA11yReturn && isAccessibilityActive && !isFinishing && !isDestroyed) {
            awaitingA11yReturn = false
            Toast.makeText(this, R.string.a11y_onboarding_enabled_success_toast, Toast.LENGTH_SHORT).show()
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }
    }

    private fun ensureLocalAccessPermitted(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(
            this,
            SelfControlSection.HIDDEN_BROWSER_SHIELD
        )
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun applyWindowInsets() {
        val rootView = binding.layoutRootHiddenBrowserSettings
        val baseL = rootView.paddingLeft
        val baseT = rootView.paddingTop
        val baseR = rootView.paddingRight
        val baseB = rootView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(baseL + insets.left, baseT + insets.top, baseR + insets.right, baseB + insets.bottom)
            windowInsets
        }
    }

    private fun setupToolbar(isRemote: Boolean) {
        if (isRemote) {
            binding.toolbar.title = getString(R.string.hidden_browser_guardian_card_title)
        }
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    }

    private fun setupSelfControlOptionLocks() {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            binding.pillLockHbMaster to LockTargetIds.HB_MASTER,
            binding.pillLockHbApps to LockTargetIds.HB_APPS,
            binding.pillLockHbReaction to LockTargetIds.HB_REACTION
        )
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_HIDDEN_BROWSER,
                pageTitle = getString(R.string.lock_target_page_hidden_browser)
            )
            controlPills.forEach { (pill, targetId) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(this, targetId),
                    isCompactIconOnly = true
                )
            }
            return
        }
        optionLockHelper.bindToolbarPageLock(
            toolbar = binding.toolbar,
            pageTargetId = LockTargetIds.PAGE_HIDDEN_BROWSER,
            pageTitle = getString(R.string.lock_target_page_hidden_browser),
            section = SelfControlSection.HIDDEN_BROWSER_SHIELD
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(this, targetId),
                section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
                isCompactIconOnly = true
            )
        }
    }

    private fun saveSettingsWithLockCheck() {
        if (isRemote) {
            binding.btnSaveHiddenBrowserSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        val initial = viewModel.getInitialConfig()
        val current = viewModel.uiState.value.config.normalized()
        val rawWeakened = if (initial != null) {
            PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(initial, current)
        } else {
            emptySet()
        }
        val weakened = rawWeakened.toMutableSet()
        weakened.removeAll(authorizedInDraft)
        val appsSnapshot = authorizedAppsSnapshot
        if (LockTargetIds.HB_APPS in weakened &&
            initial != null &&
            appsSnapshot != null &&
            LockTargetIds.HB_APPS !in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(
                initial.copy(appRules = appsSnapshot),
                current
            )
        ) {
            weakened.remove(LockTargetIds.HB_APPS)
        }
        val strengthened = if (initial != null) {
            PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(current, initial) - rawWeakened
        } else {
            emptySet()
        }
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            binding.btnSaveHiddenBrowserSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
            requestKey = REQ_UNLOCK_HB_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            }
        ) {
            binding.btnSaveHiddenBrowserSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun setupRecyclerView() {
        appsAdapter = HiddenBrowserSelectedAppsAdapter(
            onModeChanged = { pkg, mode ->
                val initial = viewModel.getInitialConfig()
                val currentRules = viewModel.uiState.value.config.appRules
                val candidate = LinkedHashMap(currentRules).apply { put(pkg, mode) }
                val candidateConfig = viewModel.uiState.value.config.copy(appRules = candidate)
                val weakened = !isRemote && initial != null &&
                    LockTargetIds.HB_APPS in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(
                        initial,
                        candidateConfig
                    )
                val appsSnapshot = authorizedAppsSnapshot
                val coveredBySnapshot = initial != null &&
                    appsSnapshot != null &&
                    LockTargetIds.HB_APPS !in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(
                        initial.copy(appRules = appsSnapshot),
                        candidateConfig
                    )
                val currentPolicy = readCurrentPolicyOrNull()
                if (weakened && !coveredBySnapshot &&
                    lockStore.isTargetEffectivelyLocked(LockTargetIds.HB_APPS, currentPolicy)
                ) {
                    lastRenderedAppRules = null
                    renderAppsCard(viewModel.uiState.value)
                    optionLockHelper.interceptWeakeningAction(
                        targetId = LockTargetIds.HB_APPS,
                        section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
                        requestKey = "req_hb_mode_$pkg"
                    ) {
                        viewModel.setAppBlockMode(pkg, mode)
                        authorizedAppsSnapshot = viewModel.uiState.value.config.appRules.toMap()
                    }
                } else {
                    viewModel.setAppBlockMode(pkg, mode)
                    if (!weakened) {
                        val updated = viewModel.uiState.value.config
                        if (initial == null ||
                            LockTargetIds.HB_APPS !in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(initial, updated)
                        ) {
                            authorizedAppsSnapshot = null
                        }
                    }
                }
            },
            onRemoveApp = { pkg ->
                val initial = viewModel.getInitialConfig()
                val currentRules = viewModel.uiState.value.config.appRules
                val candidateConfig = viewModel.uiState.value.config.copy(appRules = currentRules - pkg)
                val isInitialApp = initial?.appRules?.containsKey(pkg) == true
                val appsSnapshot = authorizedAppsSnapshot
                val coveredBySnapshot = initial != null &&
                    appsSnapshot != null &&
                    LockTargetIds.HB_APPS !in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(
                        initial.copy(appRules = appsSnapshot),
                        candidateConfig
                    )
                val currentPolicy = readCurrentPolicyOrNull()
                if (!isRemote && isInitialApp && !coveredBySnapshot &&
                    lockStore.isTargetEffectivelyLocked(LockTargetIds.HB_APPS, currentPolicy)
                ) {
                    optionLockHelper.interceptWeakeningAction(
                        targetId = LockTargetIds.HB_APPS,
                        section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
                        requestKey = "req_hb_remove_$pkg"
                    ) {
                        viewModel.removeApp(pkg)
                        authorizedAppsSnapshot = viewModel.uiState.value.config.appRules.toMap()
                    }
                } else {
                    viewModel.removeApp(pkg)
                }
            }
        )
        binding.rvSelectedApps.layoutManager = LinearLayoutManager(this)
        binding.rvSelectedApps.adapter = appsAdapter
    }

    private fun setupListeners() {
        binding.swHiddenBrowserMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val currentPolicy = readCurrentPolicyOrNull()
            if (!isChecked &&
                !isRemote &&
                LockTargetIds.HB_MASTER !in authorizedInDraft &&
                lockStore.isTargetEffectivelyLocked(LockTargetIds.HB_MASTER, currentPolicy)
            ) {
                isBindingUi = true
                try {
                    binding.swHiddenBrowserMaster.isChecked = true
                } finally {
                    isBindingUi = false
                }
                optionLockHelper.interceptWeakeningAction(
                    targetId = LockTargetIds.HB_MASTER,
                    section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
                    requestKey = REQ_UNLOCK_HB_MASTER
                ) {
                    authorizedInDraft += LockTargetIds.HB_MASTER
                    viewModel.setMasterEnabled(false)
                }
            } else {
                if (isChecked) authorizedInDraft.remove(LockTargetIds.HB_MASTER)
                viewModel.setMasterEnabled(isChecked)
            }
        }

        binding.cardHiddenBrowserEngineStatus.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isRemote) return@setOnClickListener
            if (state.isAccessibilityActive) {
                Toast.makeText(this, R.string.hidden_browser_engine_status_active_toast, Toast.LENGTH_SHORT).show()
            } else {
                a11yActivationUiHelper.requestActivationOrShowSheet(
                    this, AccessibilityOnboardingBottomSheet.REASON_HIDDEN_BROWSER_SHIELD,
                    "hidden_browser_engine_card", { viewModel.refreshEngineStatus() }, { awaitingA11yReturn = true }
                )
            }
        }

        supportFragmentManager.setFragmentResultListener(HiddenBrowserAppPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val selected = bundle.getStringArrayList(HiddenBrowserAppPickerBottomSheet.RESULT_SELECTED_PACKAGES)?.toSet()
            if (selected != null) {
                val initial = viewModel.getInitialConfig()
                val removedInitial = !isRemote && initial != null && initial.appRules.keys.any { it !in selected }
                val currentPolicy = readCurrentPolicyOrNull()
                if (removedInitial &&
                    lockStore.isTargetEffectivelyLocked(LockTargetIds.HB_APPS, currentPolicy)
                ) {
                    optionLockHelper.interceptWeakeningAction(
                        targetId = LockTargetIds.HB_APPS,
                        section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
                        requestKey = REQ_UNLOCK_HB_APPS_PICKER
                    ) {
                        viewModel.applyPickedPackages(selected)
                        authorizedAppsSnapshot = viewModel.uiState.value.config.appRules.toMap()
                    }
                } else {
                    viewModel.applyPickedPackages(selected)
                    if (!removedInitial) {
                        val updated = viewModel.uiState.value.config
                        if (initial == null ||
                            LockTargetIds.HB_APPS !in PolicyWeakeningDiffEvaluator.evaluateHiddenBrowser(initial, updated)
                        ) {
                            authorizedAppsSnapshot = null
                        }
                    }
                }
            }
        }

        binding.btnSelectApps.setOnClickListener {
            val state = viewModel.uiState.value
            supportFragmentManager.showSafely(HiddenBrowserAppPickerBottomSheet.TAG) {
                HiddenBrowserAppPickerBottomSheet.newInstance(
                    state.isRemote, state.wardId.orEmpty(), state.config.appRules.keys
                )
            }
        }

        binding.rgHiddenBrowserReaction.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val reaction = when (checkedId) {
                R.id.rbReactionExitAndFreeze -> HiddenBrowserReaction.EXIT_AND_FREEZE
                R.id.rbReactionApplyFortress -> HiddenBrowserReaction.APPLY_FORTRESS
                else -> HiddenBrowserReaction.CLOSE_ONLY
            }
            viewModel.setReaction(reaction)
        }

        binding.chipGroupFreezePresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            when (checkedId) {
                R.id.chipFreeze5m -> selectPresetFreezeMinutes(5)
                R.id.chipFreeze15m -> selectPresetFreezeMinutes(15)
                R.id.chipFreeze30m -> selectPresetFreezeMinutes(30)
                R.id.chipFreeze1h -> selectPresetFreezeMinutes(60)
                R.id.chipFreezeCustom -> {
                    isCustomFreezeSelected = true
                    updateFreezeDurationVisibility()
                }
            }
        }

        binding.etFreezeDuration.doAfterTextChanged { text ->
            if (isBindingUi) return@doAfterTextChanged
            val raw = text?.toString().orEmpty()
            val valid = viewModel.onCustomFreezeInputChanged(raw)
            if (valid) {
                binding.tilFreezeDuration.error = null
            } else if (isCustomFreezeSelected) {
                binding.tilFreezeDuration.error = getString(R.string.word_shield_freeze_range_error)
            }
            updateFreezeDurationVisibility()
        }

        binding.actvTargetFortress.setOnItemClickListener { _, _, position, _ ->
            if (isBindingUi) return@setOnItemClickListener
            val selected = viewModel.uiState.value.availableFortresses.getOrNull(position)
                ?: return@setOnItemClickListener
            viewModel.setTargetFortressId(selected.id)
        }

        binding.btnSaveHiddenBrowserSettings.setOnClickListener {
            if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (!validateInputs()) return@setOnClickListener
            if (viewModel.shouldPromptMasterActivation()) {
                ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                    this, REQ_INACTIVE_SAVE_GUARD, TAG_INACTIVE_SAVE_GUARD,
                    R.string.shield_name_hidden_browser, viewModel.uiState.value.isRemote
                )
                return@setOnClickListener
            }
            saveSettingsWithLockCheck()
        }
    }

    private fun validateInputs(): Boolean {
        val state = viewModel.uiState.value
        if (state.config.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE && isCustomFreezeSelected) {
            val rawMinutes = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
            if (rawMinutes == null ||
                rawMinutes !in HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
            ) {
                binding.tilFreezeDuration.error = getString(R.string.word_shield_freeze_range_error)
                HisnFeedback.show(
                    binding.layoutRootHiddenBrowserSettings,
                    R.string.word_shield_freeze_range_error,
                    HisnFeedback.Severity.WARNING
                )
                return false
            }
            binding.tilFreezeDuration.error = null
            viewModel.setFreezeDurationMinutes(rawMinutes)
        }
        return true
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderUi(it) } }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is HiddenBrowserShieldSettingsEvent.SaveSucceeded -> handleSaveSucceeded(event)
                            is HiddenBrowserShieldSettingsEvent.SaveFailed -> if (!isFinishing && !isDestroyed) {
                                val dirty = viewModel.hasUnsavedChanges()
                                binding.btnSaveHiddenBrowserSettings.isEnabled = dirty && !viewModel.uiState.value.isLoading
                                val isOfflineFail = isRemote && (
                                    !NetworkConnectivityMonitor.isOnlineNow(this@HiddenBrowserShieldSettingsActivity) ||
                                        PolicyRepository.getInstance(this@HiddenBrowserShieldSettingsActivity).lastRemotePushFailureWasOffline
                                    )
                                HisnFeedback.show(
                                    binding.root,
                                    if (isOfflineFail) R.string.toast_remote_save_offline_draft_kept
                                    else R.string.hidden_browser_save_failed_toast,
                                    if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                                )
                            }
                            is HiddenBrowserShieldSettingsEvent.RemoteLoadFailed -> if (!isFinishing && !isDestroyed) {
                                Toast.makeText(this@HiddenBrowserShieldSettingsActivity, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_SHORT).show()
                                finish()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleSaveSucceeded(event: HiddenBrowserShieldSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        authorizedInDraft.clear()
        authorizedAppsSnapshot = null
        event.updatedPolicy?.let { updated ->
            val resultIntent = Intent().apply {
                RemotePolicyHandoffCache.writeToIntent(this, updated, EXTRA_UPDATED_POLICY_JSON)
            }
            setResult(Activity.RESULT_OK, resultIntent)
        }

        if (event.savedWhileDisabled) {
            ShieldSaveActivationGuard.showSavedWhileDisabledToast(this, R.string.shield_name_hidden_browser, event.isRemote)
        } else {
            Toast.makeText(this, R.string.hidden_browser_saved_toast, Toast.LENGTH_SHORT).show()
        }
        if (event.isRemote) { finish(); return }
        when (event.reconcileResult) {
            is AccessibilityReconcileResult.NeedsManualActivation -> {
                val dirty = viewModel.hasUnsavedChanges()
                binding.btnSaveHiddenBrowserSettings.isEnabled = dirty && !viewModel.uiState.value.isLoading
                awaitingA11yReturn = true
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    supportFragmentManager, AccessibilityOnboardingBottomSheet.REASON_HIDDEN_BROWSER_SHIELD
                )
            }
            is AccessibilityReconcileResult.EnabledSilently -> {
                val shown = BankingShortcutPromptHelper.maybePrompt(this, finishHostOnDismiss = true) { if (!isFinishing && !isDestroyed) finish() }
                if (!shown) finish()
            }
            else -> finish()
        }
    }

    private fun renderUi(state: HiddenBrowserShieldUiState) {
        consumeAwaitingA11yReturnIfActive(state.isAccessibilityActive)
        isBindingUi = true
        try {
            val config = state.config
            if (binding.swHiddenBrowserMaster.isChecked != config.isEnabled) {
                binding.swHiddenBrowserMaster.isChecked = config.isEnabled
            }
            renderEngineStatus(state)
            renderRemoteWarning(state)
            renderAppsCard(state)
            renderReactionCard(config, state.availableFortresses)
            if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
                lastRenderedGuardianLocks = state.guardianLockedTargets
                guardianOptionLockHelper.refreshAllAttachedPills()
            }
            val dirty = viewModel.hasUnsavedChanges()
            val controlsEnabled = !state.isLoading
            binding.swHiddenBrowserMaster.isEnabled = controlsEnabled
            for (i in 0 until binding.rgHiddenBrowserReaction.childCount) {
                binding.rgHiddenBrowserReaction.getChildAt(i).isEnabled = controlsEnabled
            }
            for (i in 0 until binding.chipGroupFreezePresets.childCount) {
                binding.chipGroupFreezePresets.getChildAt(i).isEnabled = controlsEnabled
            }
            binding.etFreezeDuration.isEnabled = controlsEnabled
            binding.actvTargetFortress.isEnabled = controlsEnabled
            binding.tilTargetFortress.isEnabled = controlsEnabled
            binding.cardBottomBarHiddenBrowser.isVisible = dirty
            backPressedCallback.isEnabled = dirty || state.isLoading
            binding.btnSelectApps.isEnabled = controlsEnabled
            binding.btnSaveHiddenBrowserSettings.isEnabled = dirty && controlsEnabled
        } finally {
            isBindingUi = false
        }
    }

    private fun renderAppsCard(state: HiddenBrowserShieldUiState) {
        val rules = state.config.appRules
        val editableState = !state.isRemote to !state.isLoading
        if (rules == lastRenderedAppRules &&
            state.appDisplayInfo == lastRenderedDisplayInfo &&
            editableState == lastRenderedEditableState
        ) {
            return
        }
        lastRenderedAppRules = rules.toMap()
        lastRenderedDisplayInfo = state.appDisplayInfo
        lastRenderedEditableState = editableState

        binding.tvSelectedAppsCount.text = getString(R.string.hidden_browser_apps_count, rules.size)
        val isEmpty = rules.isEmpty()
        binding.tvEmptyApps.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvSelectedApps.visibility = if (isEmpty) View.GONE else View.VISIBLE

        val items = rules.entries.map { (pkg, mode) ->
            SelectedHiddenBrowserAppItem(
                pkg, state.appDisplayInfo[pkg] ?: pkg, mode, editableState.first, editableState.second
            )
        }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        appsAdapter.submitList(items)
    }

    private fun renderReactionCard(config: HiddenBrowserShieldConfig, fortresses: List<FortressProfile>) {
        val targetRadioId = when (config.reaction) {
            HiddenBrowserReaction.CLOSE_ONLY -> R.id.rbReactionCloseOnly
            HiddenBrowserReaction.EXIT_AND_FREEZE -> R.id.rbReactionExitAndFreeze
            HiddenBrowserReaction.APPLY_FORTRESS -> R.id.rbReactionApplyFortress
        }
        if (binding.rgHiddenBrowserReaction.checkedRadioButtonId != targetRadioId) {
            binding.rgHiddenBrowserReaction.check(targetRadioId)
        }

        val showFreeze = config.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE
        if (!initializedFreezeChipSelection) {
            isCustomFreezeSelected = config.freezeDurationMinutes !in PRESET_FREEZE_MINUTES
            initializedFreezeChipSelection = true
        }
        val targetChipId = if (isCustomFreezeSelected) {
            R.id.chipFreezeCustom
        } else {
            when (config.freezeDurationMinutes) {
                5 -> R.id.chipFreeze5m
                15 -> R.id.chipFreeze15m
                30 -> R.id.chipFreeze30m
                60 -> R.id.chipFreeze1h
                else -> {
                    isCustomFreezeSelected = true
                    R.id.chipFreezeCustom
                }
            }
        }
        if (binding.chipGroupFreezePresets.checkedChipId != targetChipId) {
            binding.chipGroupFreezePresets.check(targetChipId)
        }
        val desiredMinutes = config.freezeDurationMinutes.toString()
        val currentText = binding.etFreezeDuration.text?.toString()
        val invalidDraft = viewModel.uiState.value.invalidCustomFreezeInput
        val hasInvalidCustomDraftText = isCustomFreezeSelected && (
            invalidDraft != null ||
                currentText.isNullOrBlank() ||
                currentText.trim().toIntOrNull() !in HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
            )
        if (invalidDraft != null && isCustomFreezeSelected && currentText != invalidDraft && !binding.etFreezeDuration.hasFocus()) {
            binding.etFreezeDuration.setText(invalidDraft)
        } else if (currentText != desiredMinutes && !binding.etFreezeDuration.hasFocus() && !hasInvalidCustomDraftText) {
            binding.etFreezeDuration.setText(desiredMinutes)
        }
        binding.tilFreezeDuration.error = if (isCustomFreezeSelected && showFreeze && hasInvalidCustomDraftText) {
            getString(R.string.word_shield_freeze_range_error)
        } else {
            null
        }
        updateFreezeDurationVisibility(config)

        val showFortress = config.reaction == HiddenBrowserReaction.APPLY_FORTRESS
        binding.tilTargetFortress.visibility = if (showFortress) View.VISIBLE else View.GONE

        val fortressIds = fortresses.map { it.id }
        if (fortressIds != lastFortressIds) {
            lastFortressIds = fortressIds
            val labels = fortresses.map { resolveFortressLabel(it) }
            val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, labels)
            binding.actvTargetFortress.setAdapter(adapter)
        }
        val selectedProfile = fortresses.firstOrNull { it.id == config.targetFortressId }
            ?: fortresses.firstOrNull()
        val selectedLabel = selectedProfile?.let { resolveFortressLabel(it) }.orEmpty()
        if (binding.actvTargetFortress.text?.toString() != selectedLabel) {
            binding.actvTargetFortress.setText(selectedLabel, false)
        }
    }

    private fun selectPresetFreezeMinutes(minutes: Int) {
        isCustomFreezeSelected = false
        binding.tilFreezeDuration.error = null
        updateFreezeDurationVisibility(viewModel.uiState.value.config.copy(freezeDurationMinutes = minutes))
        viewModel.setFreezeDurationMinutes(minutes)
    }

    private fun updateFreezeDurationVisibility(config: HiddenBrowserShieldConfig = viewModel.uiState.value.config) {
        val showFreeze = config.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE
        binding.layoutFreezeDurationSection.isVisible = showFreeze
        binding.tilFreezeDuration.isVisible = showFreeze && isCustomFreezeSelected
        val showLongCaution = if (!showFreeze) {
            false
        } else if (isCustomFreezeSelected) {
            val liveMinutes = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
            liveMinutes != null &&
                liveMinutes in (LONG_FREEZE_CAUTION_MINUTES + 1)..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
        } else {
            config.freezeDurationMinutes > LONG_FREEZE_CAUTION_MINUTES
        }
        binding.cardFreezeLongCaution.isVisible = showLongCaution
    }

    private fun resolveFortressLabel(profile: FortressProfile): String {
        return if (profile.isEmergency || profile.id == FortressProfile.EMERGENCY_FORTRESS_ID) {
            getString(R.string.word_shield_fortress_emergency_label)
        } else {
            profile.name.ifBlank { profile.id }
        }
    }

    private fun renderEngineStatus(state: HiddenBrowserShieldUiState) = HiddenBrowserSummaryCardBinder.bindEngineStatus(
        binding.cardHiddenBrowserEngineStatus, binding.tvHiddenBrowserEngineStatus, binding.ivHiddenBrowserEngineStatus, state
    )

    private fun renderRemoteWarning(state: HiddenBrowserShieldUiState) {
        // Unified into cardHiddenBrowserEngineStatus so remote mode shows a single clear alert without assuming QR.
        binding.cardHiddenBrowserRemoteWarning.visibility = View.GONE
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && !isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
            authorizedAppsSnapshot?.let { snapshot ->
                outState.putStringArrayList(KEY_AUTHORIZED_APPS_SNAP_KEYS, ArrayList(snapshot.keys))
                outState.putStringArrayList(
                    KEY_AUTHORIZED_APPS_SNAP_MODES,
                    ArrayList(snapshot.values.map { it.name })
                )
            }
        }
        if (isRemote && ::guardianOptionLockHelper.isInitialized) {
            outState.putString(
                KEY_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(viewModel.uiState.value.guardianLockedTargets).toString()
            )
        }
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
        outState.putBoolean(KEY_CUSTOM_FREEZE_SELECTED, isCustomFreezeSelected)
    }

    companion object {
        private const val TAG = "HiddenBrowserSettings"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_CUSTOM_FREEZE_SELECTED = "key_custom_freeze_selected"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_hb_authorized_in_draft"
        private const val KEY_AUTHORIZED_APPS_SNAP_KEYS = "key_hb_authorized_apps_snap_keys"
        private const val KEY_AUTHORIZED_APPS_SNAP_MODES = "key_hb_authorized_apps_snap_modes"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_hidden_browser_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_hidden_browser_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_hb_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_hb_discard_changes"
        private const val REQ_UNLOCK_HB_MASTER = "req_hb_unlock_master"
        private const val REQ_UNLOCK_HB_APPS_PICKER = "req_hb_unlock_apps_picker"
        private const val REQ_UNLOCK_HB_SAVE = "req_hb_unlock_save"
        private const val LONG_FREEZE_CAUTION_MINUTES = 120
        private val PRESET_FREEZE_MINUTES = setOf(5, 15, 30, 60)
    }
}
