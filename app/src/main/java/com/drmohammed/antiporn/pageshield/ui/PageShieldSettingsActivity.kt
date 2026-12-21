package com.drmohammed.antiporn.pageshield.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationUiHelper
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutPromptHelper
import com.drmohammed.antiporn.databinding.ActivityPageShieldSettingsBinding
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserSummaryCardBinder
import com.drmohammed.antiporn.pageshield.registry.PageShieldRegistry
import com.drmohammed.antiporn.pageshield.ui.adapter.PageShieldAppsAdapter
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * شاشة إعدادات «درع الصفحات».
 * تدعم وضع التحكم الذاتي المحلي ووضع المشرف عن بعد بتجانس بصري كامل وسلاسة مطلقة.
 * أصبحت ديناميكية بالكامل وتعتمد على [PageShieldRegistry] لعرض كافة التطبيقات المسجلة.
 */
class PageShieldSettingsActivity : AppCompatActivity() {

    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper

    private lateinit var binding: ActivityPageShieldSettingsBinding
    private val viewModel: PageShieldSettingsViewModel by viewModel()
    private lateinit var appsAdapter: PageShieldAppsAdapter
    private var isBindingUi = false
    private var awaitingA11yReturn = false
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()

    private val hiddenBrowserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val updatedPolicy = HiddenBrowserSummaryCardBinder.extractUpdatedPolicy(result.data)
            if (updatedPolicy != null && viewModel.uiState.value.isRemote) {
                viewModel.syncRemoteHiddenBrowserPolicy(updatedPolicy)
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
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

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
        if (!isRemote) {
            optionLockHelper.observeLockStoreUpdates()
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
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
                binding.btnSavePageShieldSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onSaveWithoutEnabling = {
                binding.btnSavePageShieldSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onCancelled = {
                binding.btnSavePageShieldSettings.isEnabled = !viewModel.uiState.value.isLoading
            }
        )

        viewModel.initialize(isRemote, wardId, policyJson)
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
        } else {
            optionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_PAGE_SHIELD,
                pageTitle = getString(R.string.lock_target_page_page_shield),
                section = SelfControlSection.PAGE_SHIELD
            )
        }
        binding.toolbar.setNavigationOnClickListener {
            finish()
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
            onFreezeDurationChanged = { packageName, minutes ->
                viewModel.setFreezeDurationMinutes(packageName, minutes)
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
                Toast.makeText(this, R.string.page_shield_engine_status_active_toast, Toast.LENGTH_SHORT).show()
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
            if (!viewModel.uiState.value.isRemote &&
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
                    isRemote = viewModel.uiState.value.isRemote
                )
                return@setOnClickListener
            }
            binding.btnSavePageShieldSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun handleSaveSucceeded(event: PageShieldSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        if (event.updatedPolicy != null) {
            setResult(
                Activity.RESULT_OK,
                Intent().putExtra(EXTRA_POLICY_JSON, event.updatedPolicy.toJson())
            )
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
                binding.btnSavePageShieldSettings.isEnabled = true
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
                            is PageShieldSettingsEvent.SaveFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    binding.btnSavePageShieldSettings.isEnabled = true
                                    Toast.makeText(
                                        this@PageShieldSettingsActivity,
                                        getString(R.string.page_shield_save_failed_toast),
                                        Toast.LENGTH_SHORT
                                    ).show()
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
            renderHiddenBrowserSummaryCard(state)

            appsAdapter.submitData(
                newApps = PageShieldRegistry.registeredApps,
                newExpanded = state.expandedPackages,
                newConfig = config
            )

            binding.btnSavePageShieldSettings.isEnabled = !state.isLoading
        } finally {
            isBindingUi = false
        }
    }

    private fun renderHiddenBrowserSummaryCard(state: PageShieldSettingsUiState) {
        val isLockedByGuardian = !state.isRemote &&
            !SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.HIDDEN_BROWSER_SHIELD)
        HiddenBrowserSummaryCardBinder.bind(
            binding = binding.includeHiddenBrowserSummary,
            config = state.hiddenBrowserConfig,
            isLockedByGuardian = isLockedByGuardian,
            onOpenSettings = {
                val intent = HiddenBrowserSummaryCardBinder.createLaunchIntent(
                    context = this,
                    isRemote = state.isRemote,
                    wardId = state.wardId,
                    policy = viewModel.getPolicyForRemoteHandoff()
                )
                hiddenBrowserLauncher.launch(intent)
            }
        )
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
                        textRes = R.string.page_shield_engine_status_remote_needs_manual,
                        tintColor = amberColor,
                        bgColor = amberBg
                    )
                }
            }
        } else {
            when {
                state.isAccessibilityActive -> {
                    applyEngineStatusStyle(
                        textRes = R.string.page_shield_engine_status_active,
                        tintColor = greenColor,
                        bgColor = greenBg
                    )
                }
                state.canWriteSecureSettings -> {
                    applyEngineStatusStyle(
                        textRes = R.string.page_shield_engine_status_auto_ready,
                        tintColor = onSecondaryContainer,
                        bgColor = secondaryBg
                    )
                }
                else -> {
                    applyEngineStatusStyle(
                        textRes = R.string.page_shield_engine_status_needs_manual,
                        tintColor = amberColor,
                        bgColor = amberBg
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
        val shouldWarn = state.isRemote &&
            state.config.isEnabled &&
            state.wardHasAccessibilityService == false &&
            state.wardCanWriteSecureSettings == false
        binding.cardPageShieldRemoteWarning.visibility = if (shouldWarn) View.VISIBLE else View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && !intent.getBooleanExtra(EXTRA_IS_REMOTE, false)) {
            optionLockHelper.exportPendingUnlocks(outState)
        }
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_page_shield_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_page_shield_inactive_save_guard"
    }
}
