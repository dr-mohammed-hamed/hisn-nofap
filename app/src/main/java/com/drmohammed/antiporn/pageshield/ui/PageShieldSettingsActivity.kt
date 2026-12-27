package com.drmohammed.antiporn.pageshield.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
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
import com.drmohammed.antiporn.databinding.ActivityPageShieldSettingsBinding
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import com.drmohammed.antiporn.pageshield.model.PageShieldReaction
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.ui.adapter.PageShieldAppsAdapter
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * شاشة إعدادات «درع الصفحات».
 * تدعم وضع التحكم الذاتي المحلي ووضع المشرف عن بعد بتجانس بصري كامل وسلاسة مطلقة.
 * أصبحت ديناميكية بالكامل وتعتمد على [PageShieldRegistry] لعرض كافة التطبيقات المسجلة.
 */
class PageShieldSettingsActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    private lateinit var binding: ActivityPageShieldSettingsBinding
    private val viewModel: PageShieldSettingsViewModel by viewModel()
    private lateinit var appsAdapter: PageShieldAppsAdapter
    private var isBindingUi = false
    private var awaitingA11yReturn = false
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (viewModel.uiState.value.isLoading) return
            if (viewModel.uiState.value.hasUnsavedChanges) {
                supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_DISCARD_CHANGES,
                        titleRes = R.string.dialog_unsaved_changes_title,
                        messageRes = R.string.dialog_unsaved_changes_msg,
                        positiveRes = R.string.btn_discard_changes,
                        negativeRes = R.string.btn_keep_editing
                    )
                }
            } else {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        binding = ActivityPageShieldSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val rootView = binding.layoutRootPageShieldSettings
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

        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID)
        val resolvedPolicy = if (isRemote) {
            RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)
        } else {
            null
        }

        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.PAGE_SHIELD)
            if (accessResult != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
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
            optionLockHelper.observeLockStoreUpdates()
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(LockTargetIds.PAGE_PAGE_SHIELD)
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_PAGE_SHIELD_SAVE,
                SelfControlSection.PAGE_SHIELD
            ) {
                binding.btnSavePageShieldSettings.isEnabled = false
                viewModel.saveSettings()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_PAGE_SHIELD_SAVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }

        setupToolbar(isRemote)
        setupRecyclerView(isLocalMode = !isRemote)
        setupListeners()
        observeUiState()

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                viewModel.setMasterEnabled(true)
                saveSettingsWithLockCheck()
            },
            onSaveWithoutEnabling = {
                saveSettingsWithLockCheck()
            },
            onCancelled = {
                val current = viewModel.uiState.value
                binding.btnSavePageShieldSettings.isEnabled = !current.isLoading && current.hasUnsavedChanges
            }
        )

        viewModel.initialize(isRemote, wardId, policyJson = null, preResolvedPolicy = resolvedPolicy)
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

    override fun onResume() {
        super.onResume()
        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.PAGE_SHIELD)
            if (accessResult != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
            if (::optionLockHelper.isInitialized) {
                optionLockHelper.refreshAllAttachedPills()
            }
        } else if (::guardianOptionLockHelper.isInitialized) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
        viewModel.refreshEngineStatus()
        val state = viewModel.uiState.value
        if (awaitingA11yReturn && state.isAccessibilityActive) {
            awaitingA11yReturn = false
            Toast.makeText(this, R.string.a11y_onboarding_enabled_success_toast, Toast.LENGTH_SHORT).show()
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }
    }

    private fun setupToolbar(isRemote: Boolean) {
        if (isRemote) {
            binding.toolbar.title = getString(R.string.page_shield_guardian_card_title)
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_PAGE_SHIELD,
                pageTitle = getString(R.string.lock_target_page_page_shield)
            )
        } else {
            optionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_PAGE_SHIELD,
                pageTitle = getString(R.string.lock_target_page_page_shield),
                section = SelfControlSection.PAGE_SHIELD
            )
        }
        binding.toolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun setupRecyclerView(isLocalMode: Boolean) {
        appsAdapter = PageShieldAppsAdapter(
            onToggleExpand = { packageName ->
                viewModel.toggleAppExpanded(packageName)
            },
            onPageToggled = { packageName, pageId, isChecked ->
                viewModel.setPageEnabled(packageName, pageId, isChecked)
            },
            onReactionChanged = { packageName, reaction ->
                viewModel.setReaction(packageName, reaction)
            },
            onFreezeDurationInputChanged = { packageName, rawText ->
                viewModel.onFreezeDurationInputChanged(packageName, rawText)
            },
            isLocalMode = isLocalMode
        )
        binding.rvProtectedApps.layoutManager = LinearLayoutManager(this)
        binding.rvProtectedApps.adapter = appsAdapter
    }

    private fun setupListeners() {
        binding.swPageShieldMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            viewModel.setMasterEnabled(isChecked)
        }

        binding.cardPageShieldEngineStatus.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isRemote) return@setOnClickListener
            if (state.isAccessibilityActive) {
                HisnFeedback.show(binding.root, R.string.page_shield_engine_status_active_toast, HisnFeedback.Severity.INFO)
            } else {
                a11yActivationUiHelper.requestActivationOrShowSheet(
                    activity = this,
                    reason = AccessibilityOnboardingBottomSheet.REASON_PAGE_SHIELD,
                    source = "page_shield_engine_card",
                    onRefreshStatus = { viewModel.refreshEngineStatus() },
                    onSheetShown = { awaitingA11yReturn = true }
                )
            }
        }

        binding.btnSavePageShieldSettings.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.hasValidationErrors) {
                HisnFeedback.show(binding.root, R.string.page_shield_freeze_range_error, HisnFeedback.Severity.WARNING)
                return@setOnClickListener
            }
            if (!state.isRemote &&
                !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)
            ) {
                return@setOnClickListener
            }
            if (viewModel.shouldPromptMasterActivation()) {
                ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                    activity = this,
                    requestKey = REQ_INACTIVE_SAVE_GUARD,
                    dialogTag = TAG_INACTIVE_SAVE_GUARD,
                    shieldNameRes = R.string.shield_name_page,
                    isRemote = state.isRemote
                )
                return@setOnClickListener
            }
            saveSettingsWithLockCheck()
        }
    }

    private fun saveSettingsWithLockCheck() {
        val state = viewModel.uiState.value
        if (state.isRemote) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        val initialConfig = runCatching {
            PolicyRepository.getInstance(applicationContext).getCurrentPolicy()
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed reading current policy")
        }.getOrNull()?.pageShieldConfig ?: viewModel.getPolicyForRemoteHandoff()?.pageShieldConfig
        val weakened = if (initialConfig != null && isPageShieldWeakened(initialConfig, state.config)) {
            setOf(LockTargetIds.PAGE_PAGE_SHIELD)
        } else {
            emptySet()
        }
        val strengthened = if (initialConfig != null &&
            isPageShieldWeakened(state.config, initialConfig) &&
            weakened.isEmpty()
        ) {
            setOf(LockTargetIds.PAGE_PAGE_SHIELD)
        } else {
            emptySet()
        }
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.PAGE_SHIELD,
            requestKey = REQ_UNLOCK_PAGE_SHIELD_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            }
        ) {
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun isPageShieldWeakened(initial: PageShieldConfig, draft: PageShieldConfig): Boolean {
        if (initial.isEnabled && !draft.isEnabled) return true
        for ((pkg, initPolicy) in initial.appPolicies) {
            if (initPolicy.enabledPageIds.isEmpty()) continue
            val draftPolicy = draft.appPolicies[pkg] ?: return true
            if (!draftPolicy.enabledPageIds.containsAll(initPolicy.enabledPageIds)) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_ONLY
            ) return true
            if (initPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.reaction == PageShieldReaction.EXIT_AND_FREEZE &&
                draftPolicy.freezeDurationMinutes < initPolicy.freezeDurationMinutes
            ) return true
        }
        return false
    }

    private fun handleSaveSucceeded(event: PageShieldSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        if (event.updatedPolicy != null) {
            val resultIntent = Intent().apply {
                RemotePolicyHandoffCache.writeToIntent(this, event.updatedPolicy, EXTRA_POLICY_JSON)
            }
            setResult(Activity.RESULT_OK, resultIntent)
        }
        if (event.savedWhileDisabled) {
            ShieldSaveActivationGuard.showSavedWhileDisabledToast(
                context = this,
                shieldNameRes = R.string.shield_name_page,
                isRemote = event.isRemote
            )
        } else {
            Toast.makeText(this, getString(R.string.page_shield_saved_toast), Toast.LENGTH_SHORT).show()
        }

        if (event.isRemote) {
            finish()
            return
        }

        when (event.reconcileResult) {
            is AccessibilityReconcileResult.NeedsManualActivation -> {
                val current = viewModel.uiState.value
                binding.btnSavePageShieldSettings.isEnabled = !current.isLoading && current.hasUnsavedChanges
                awaitingA11yReturn = true
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    fragmentManager = supportFragmentManager,
                    reason = AccessibilityOnboardingBottomSheet.REASON_PAGE_SHIELD
                )
            }
            is AccessibilityReconcileResult.EnabledSilently -> {
                val shown = BankingShortcutPromptHelper.maybePrompt(this, finishHostOnDismiss = true) {
                    if (!isFinishing && !isDestroyed) finish()
                }
                if (!shown) {
                    finish()
                }
            }
            else -> {
                finish()
            }
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUi(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is PageShieldSettingsEvent.SaveSucceeded -> handleSaveSucceeded(event)
                            is PageShieldSettingsEvent.ValidationFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    val current = viewModel.uiState.value
                                    binding.btnSavePageShieldSettings.isEnabled = !current.isLoading && current.hasUnsavedChanges
                                    HisnFeedback.show(binding.root, event.messageRes, HisnFeedback.Severity.WARNING)
                                }
                            }
                            is PageShieldSettingsEvent.SaveFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    val current = viewModel.uiState.value
                                    binding.btnSavePageShieldSettings.isEnabled = !current.isLoading && current.hasUnsavedChanges
                                    val isOfflineFail = current.isRemote && (
                                        !NetworkConnectivityMonitor.isOnlineNow(this@PageShieldSettingsActivity) ||
                                            PolicyRepository.getInstance(this@PageShieldSettingsActivity).lastRemotePushFailureWasOffline
                                        )
                                    HisnFeedback.show(
                                        binding.root,
                                        if (isOfflineFail) R.string.toast_remote_save_offline_draft_kept
                                        else R.string.page_shield_save_failed_toast,
                                        if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                                    )
                                }
                            }
                            is PageShieldSettingsEvent.RemoteLoadFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        this@PageShieldSettingsActivity,
                                        R.string.toast_guardian_policy_save_failed,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    finish()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderUi(state: PageShieldSettingsUiState) {
        isBindingUi = true
        try {
            val config = state.config

            if (binding.swPageShieldMaster.isChecked != config.isEnabled) {
                binding.swPageShieldMaster.isChecked = config.isEnabled
            }

            renderEngineStatus(state)
            renderRemoteWarning(state)
            if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
                lastRenderedGuardianLocks = state.guardianLockedTargets
                guardianOptionLockHelper.refreshAllAttachedPills()
            }

            appsAdapter.submitData(
                newApps = PageShieldRegistry.registeredApps,
                newExpanded = state.expandedPackages,
                newConfig = config,
                newInvalidFreezeDurationInputs = state.invalidFreezeDurationInputs
            )

            binding.swPageShieldMaster.isEnabled = !state.isLoading
            binding.cardBottomBarPageShield.isVisible = state.hasUnsavedChanges
            binding.btnSavePageShieldSettings.isEnabled = !state.isLoading && state.hasUnsavedChanges
            backPressedCallback.isEnabled = state.isLoading || state.hasUnsavedChanges
        } finally {
            isBindingUi = false
        }
    }

    private fun renderEngineStatus(state: PageShieldSettingsUiState) {
        val greenColor = ContextCompat.getColor(this, R.color.status_green)
        val greenBg = ContextCompat.getColor(this, R.color.status_green_bg)
        val amberColor = ContextCompat.getColor(this, R.color.status_orange)
        val amberBg = ContextCompat.getColor(this, R.color.status_orange_bg)
        val onSecondaryContainer = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val secondaryBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondaryContainer)

        if (state.isRemote) {
            when {
                state.wardHasAccessibilityService == true -> {
                    applyEngineStatusStyle(
                        textRes = R.string.page_shield_engine_status_remote_active,
                        tintColor = greenColor,
                        bgColor = greenBg
                    )
                }
                state.wardCanWriteSecureSettings == true -> {
                    applyEngineStatusStyle(
                        textRes = R.string.page_shield_engine_status_remote_auto_ready,
                        tintColor = onSecondaryContainer,
                        bgColor = secondaryBg
                    )
                }
                else -> {
                    applyEngineStatusStyle(
                        textRes = R.string.guardian_alert_a11y_pending_title,
                        tintColor = amberColor,
                        bgColor = amberBg
                    )
                }
            }
        } else {
            val runtimeStatus = com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus(
                isEnabledInPolicy = state.config.isEnabled,
                hasRules = state.config.appPolicies.values.any { it.enabledPageIds.isNotEmpty() },
                isServiceBoundNow = state.isServiceBoundNow,
                isEnabledInSystemSettings = state.isEnabledInSystemSettings,
                isStandbyHealthy = state.isStandbyHealthy,
                canWriteSecureSettings = state.canWriteSecureSettings
            )
            when (runtimeStatus) {
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.ACTIVE -> {
                    applyEngineStatusStyle(
                        textRes = R.string.shield_status_running_now,
                        tintColor = greenColor,
                        bgColor = greenBg
                    )
                }
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.READY_ON_DEMAND -> {
                    applyEngineStatusStyle(
                        textRes = R.string.shield_status_ready_on_demand,
                        tintColor = onSecondaryContainer,
                        bgColor = secondaryBg
                    )
                }
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> {
                    applyEngineStatusStyle(
                        textRes = R.string.shield_status_saved_pending_a11y,
                        tintColor = amberColor,
                        bgColor = amberBg
                    )
                }
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.OFF -> {
                    val neutralTint = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    val neutralBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
                    applyEngineStatusStyle(
                        textRes = R.string.shield_status_off,
                        tintColor = neutralTint,
                        bgColor = neutralBg
                    )
                }
            }
        }
    }

    private fun applyEngineStatusStyle(textRes: Int, tintColor: Int, bgColor: Int) {
        binding.tvPageShieldEngineStatus.setText(textRes)
        binding.tvPageShieldEngineStatus.setTextColor(tintColor)
        binding.ivPageShieldEngineStatus.imageTintList = android.content.res.ColorStateList.valueOf(tintColor)
        binding.cardPageShieldEngineStatus.setCardBackgroundColor(bgColor)
        binding.cardPageShieldEngineStatus.strokeColor = tintColor
    }

    private fun renderRemoteWarning(state: PageShieldSettingsUiState) {
        // Unified into cardPageShieldEngineStatus so remote mode shows a single clear alert without assuming QR.
        binding.cardPageShieldRemoteWarning.visibility = View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        if (::optionLockHelper.isInitialized && !isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
        if (isRemote && ::guardianOptionLockHelper.isInitialized) {
            outState.putString(
                KEY_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(viewModel.uiState.value.guardianLockedTargets).toString()
            )
        }
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
    }

    companion object {
        private const val TAG = "PageShieldSettings"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_page_shield_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_page_shield_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_page_shield_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_page_shield_discard_changes"
        private const val REQ_UNLOCK_PAGE_SHIELD_SAVE = "req_page_shield_unlock_save"
    }
}
