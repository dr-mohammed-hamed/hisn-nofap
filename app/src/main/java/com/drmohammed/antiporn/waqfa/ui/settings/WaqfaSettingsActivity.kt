package com.drmohammed.antiporn.waqfa.ui.settings

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutPromptHelper
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.util.WeakHashMap
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * شاشة إعدادات وإدارة نظام «وَقْفَة».
 * تمكّن المستخدم في لوحة التحكم الذاتي أو المشرف عن بعد من تخصيص التطبيقات المعترضة وردود الفعل وشروط الدخول.
 */
class WaqfaSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWaqfaSettingsBinding
    private val viewModel: WaqfaSettingsViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var lockDelegate: WaqfaOptionLockDelegate
    private var isRemote = false
    private var isBindingUi = false
    private var skipNextResumeStatsRefresh = false
    private var lastRenderedMasterEnabled: Boolean? = null
    private var awaitingA11yReturn = false
    private var awaitingUsageReturn = false
    private var isFlexibleOptionsExpanded = false
    private var flexibleOptionsInitialized = false
    private val originalClickableState = WeakHashMap<View, Boolean>()
    private lateinit var dhikrSettingsBinder: WaqfaDhikrSettingsViewBinder
    private lateinit var targetAppsBinder: WaqfaTargetAppsPreviewViewBinder
    private lateinit var durationsReactionBinder: WaqfaDurationsAndReactionViewBinder

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        awaitingUsageReturn = savedInstanceState?.getBoolean(KEY_AWAITING_USAGE_RETURN, false) ?: false
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_FLEXIBLE_EXPANDED)) {
            isFlexibleOptionsExpanded = savedInstanceState.getBoolean(KEY_FLEXIBLE_EXPANDED, false)
            flexibleOptionsInitialized = true
        }
        binding = ActivityWaqfaSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val rootView = binding.layoutRootWaqfaSettings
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

        registerFragmentResultListeners()

        isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID)
        val resolvedPolicy = if (isRemote) {
            RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON)
        } else {
            null
        }

        lockDelegate = WaqfaOptionLockDelegate(
            activity = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard,
            isRemote = isRemote,
            guardianModeProvider = { targetId ->
                com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode.fromWireValue(
                    viewModel.uiState.value.guardianLockedTargets[targetId]
                )
            },
            onGuardianModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        if (!lockDelegate.ensureLocalAccessPermitted()) return
        if (!isRemote) {
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    LockTargetIds.PAGE_WAQFA,
                    LockTargetIds.WAQFA_MASTER,
                    LockTargetIds.WAQFA_APPS,
                    LockTargetIds.WAQFA_PAUSE_MODE,
                    LockTargetIds.WAQFA_PROGRESSIVE_DELAY,
                    LockTargetIds.WAQFA_REASON_REQUIRED,
                    LockTargetIds.WAQFA_CUSTOM_DURATION,
                    LockTargetIds.WAQFA_OPEN_SESSION,
                    LockTargetIds.WAQFA_REACTION_COOLDOWN
                )
            )
        }

        setupBackHandling()
        setupToolbar(isRemote)
        lockDelegate.bindOptionLocks(binding)
        targetAppsBinder = WaqfaTargetAppsPreviewViewBinder(binding)
        dhikrSettingsBinder = WaqfaDhikrSettingsViewBinder(
            binding = binding,
            chipColorsProvider = ::buildSelectableChipColors,
            isBindingUi = { isBindingUi },
            setBindingUi = { isBindingUi = it },
            viewModel = viewModel,
            applySwitchRowAccessibility = ::applySwitchRowAccessibility,
            onRequestEditCount = ::showEditDhikrCountDialog
        )
        dhikrSettingsBinder.setup()
        durationsReactionBinder = WaqfaDurationsAndReactionViewBinder(
            durationsBinding = binding.sectionWaqfaDurations,
            timeoutBinding = binding.sectionWaqfaTimeoutReaction,
            chipColorsProvider = ::buildSelectableChipColors,
            isBindingUi = { isBindingUi },
            setBindingUi = { isBindingUi = it },
            viewModel = viewModel,
            onRequestAddDuration = ::showAddDurationDialog,
            onRequestEditCooldown = ::showEditCooldownDialog
        )
        durationsReactionBinder.setup(
            durationsExpanded = savedInstanceState?.getBoolean(KEY_DURATIONS_EXPANDED, false) ?: false,
            timeoutExpanded = savedInstanceState?.getBoolean(KEY_TIMEOUT_EXPANDED, false) ?: false
        )
        setupListeners()
        observeUiState()
        lockDelegate.startObservingAndReattach(
            savedInstanceState = savedInstanceState,
            onSaveExitRequested = {
                finish()
            }
        ) {
            binding.btnSaveWaqfaSettings.isEnabled = false
            viewModel.saveSettings()
        }

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                lockDelegate.markStrengthened(LockTargetIds.WAQFA_MASTER)
                viewModel.setWaqfaEnabled(true)
                saveSettingsWithLockCheck()
            },
            onSaveWithoutEnabling = {
                saveSettingsWithLockCheck()
            },
            onCancelled = {
                renderSaveBar(viewModel.uiState.value)
            }
        )

        skipNextResumeStatsRefresh = true
        viewModel.initialize(isRemote, wardId, policyJson = null, preResolvedPolicy = resolvedPolicy)
    }

    private fun setSwitchSilently(toggle: MaterialSwitch, checked: Boolean) {
        isBindingUi = true
        try {
            toggle.isChecked = checked
        } finally {
            isBindingUi = false
        }
    }

    private fun saveSettingsWithLockCheck() {
        lockDelegate.interceptSaveIfWeakened(
            initialConfig = viewModel.getInitialConfig(),
            currentConfig = viewModel.uiState.value.config
        ) {
            binding.btnSaveWaqfaSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun registerFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            WaqfaAppPickerBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val targets = bundle.getStringArrayList(WaqfaAppPickerBottomSheet.RESULT_TARGETS)?.toSet() ?: emptySet()
            lockDelegate.interceptAppSelection(viewModel.getInitialConfig(), targets) {
                viewModel.setTargetPackages(targets)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_ADD_DURATION, this) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in MIN_MINUTES..MAX_MINUTES) {
                    viewModel.addQuickDuration(mins)
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_EDIT_COOLDOWN, this) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val mins = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (mins != null && mins in MIN_MINUTES..MAX_MINUTES) {
                    viewModel.setCooldownMinutes(mins)
                }
            } else if (bundle.getBoolean(TextInputDialogFragment.RESULT_CANCELLED, false)) {
                durationsReactionBinder.syncCooldownSelection(viewModel.uiState.value.config.cooldownMinutes)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_EDIT_DHIKR_COUNT, this) { _, bundle ->
            if (bundle.getBoolean(TextInputDialogFragment.RESULT_CONFIRMED, false)) {
                val count = bundle.getString(TextInputDialogFragment.RESULT_TEXT)?.toIntOrNull()
                if (count != null && count in WaqfaConfig.MIN_DHIKR_TARGET_COUNT..WaqfaConfig.MAX_DHIKR_TARGET_COUNT) {
                    viewModel.setDhikrTargetCount(count)
                }
            } else if (bundle.getBoolean(TextInputDialogFragment.RESULT_CANCELLED, false)) {
                dhikrSettingsBinder.syncCountSelection(viewModel.uiState.value.config.dhikrTargetCount)
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_USAGE_ACCESS_PROMPT, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                openUsageAccessSettings()
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::lockDelegate.isInitialized) {
            if (!lockDelegate.ensureLocalAccessPermitted()) return
            lockDelegate.refreshAllAttachedPills()
        }

        viewModel.refreshEngineStatus()
        if (skipNextResumeStatsRefresh) {
            skipNextResumeStatsRefresh = false
        } else {
            viewModel.refreshLocalStats()
        }
        val state = viewModel.uiState.value

        if (awaitingA11yReturn && state.isAccessibilityActive) {
            awaitingA11yReturn = false
            HisnFeedback.show(binding.root, R.string.a11y_onboarding_enabled_success_toast, HisnFeedback.Severity.SUCCESS)
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }

        if (awaitingUsageReturn && state.hasUsageStatsPermission) {
            awaitingUsageReturn = false
            HisnFeedback.show(binding.root, R.string.waqfa_usage_access_granted_toast, HisnFeedback.Severity.SUCCESS)
        }
    }

    override fun onDestroy() {
        if (::targetAppsBinder.isInitialized) {
            targetAppsBinder.cancelIconLoads()
        }
        if (::durationsReactionBinder.isInitialized) {
            durationsReactionBinder.cancelAnimations()
        }
        binding.layoutWaqfaConfigSections.animate().cancel()
        binding.ivWaqfaFlexibleChevron.animate().cancel()
        super.onDestroy()
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackPress()
                }
            }
        )
    }

    private fun handleBackPress() {
        if (viewModel.uiState.value.hasUnsavedChanges) {
            supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
                ConfirmActionDialogFragment.newInstance(
                    requestKey = REQ_DISCARD_CHANGES,
                    titleRes = R.string.waqfa_discard_dialog_title,
                    messageRes = R.string.waqfa_discard_dialog_msg,
                    positiveRes = R.string.waqfa_discard_dialog_positive,
                    negativeRes = R.string.waqfa_discard_dialog_negative
                )
            }
        } else {
            finish()
        }
    }

    private fun setupToolbar(isRemote: Boolean) {
        if (isRemote) {
            binding.toolbar.title = getString(R.string.waqfa_guardian_card_title)
        }
        binding.toolbar.setNavigationOnClickListener {
            handleBackPress()
        }
    }

    private fun buildSelectableChipColors(): WaqfaSelectableChipColors {
        val primaryContainer = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorPrimaryContainer
        )
        val onPrimaryContainer = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnPrimaryContainer
        )
        val primary = MaterialColors.getColor(
            binding.root,
            androidx.appcompat.R.attr.colorPrimary
        )
        val surfaceHigh = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )
        val onSurface = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurface
        )
        val outlineVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant
        )
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf()
        )
        return WaqfaSelectableChipColors(
            background = ColorStateList(states, intArrayOf(primaryContainer, surfaceHigh)),
            text = ColorStateList(states, intArrayOf(onPrimaryContainer, onSurface)),
            stroke = ColorStateList(states, intArrayOf(primary, outlineVariant))
        )
    }

    private fun setupListeners() {
        val durationsBinding = binding.sectionWaqfaDurations

        bindGuardedToggleRow(
            row = binding.rowWaqfaMaster,
            toggle = binding.swWaqfaMaster,
            weakeningWhenChecked = false,
            targetId = LockTargetIds.WAQFA_MASTER,
            reqKey = WaqfaOptionLockDelegate.REQ_UNLOCK_WAQFA_MASTER,
            onApply = viewModel::setWaqfaEnabled
        )

        binding.btnWaqfaHowItWorks.setOnClickListener {
            HisnHaptics.toggle(it)
            supportFragmentManager.showSafely(TAG_WAQFA_HOW_IT_WORKS_GUIDE) {
                FeatureGuideBottomSheet.newInstance(
                    guideId = FeatureGuideId.WAQFA_HOW_IT_WORKS,
                    mode = FeatureGuideMode.PREVIEW,
                    showCancel = false
                )
            }
        }

        binding.btnWaqfaPreviewGate.setOnClickListener {
            HisnHaptics.toggle(it)
            val previewIntent = Intent(this, WaqfaGateActivity::class.java).apply {
                putExtra(WaqfaGateActivity.EXTRA_PREVIEW_MODE, true)
                putExtra(WaqfaGateActivity.EXTRA_PREVIEW_CONFIG_JSON, viewModel.buildPreviewConfigJson())
            }
            startActivity(previewIntent)
        }

        binding.btnWaqfaStatusAction.setOnClickListener {
            HisnHaptics.toggle(it)
            awaitingUsageReturn = true
            openUsageAccessSettings()
        }

        binding.cardWaqfaTargetApps.setOnClickListener {
            HisnHaptics.toggle(it)
            val state = viewModel.uiState.value
            supportFragmentManager.showSafely(WaqfaAppPickerBottomSheet.TAG) {
                WaqfaAppPickerBottomSheet.newInstance(
                    isRemote = state.isRemote,
                    wardId = state.wardId.orEmpty(),
                    initialTargets = state.config.targetPackages
                )
            }
        }

        bindGuardedToggleRow(
            row = binding.rowProgressiveDelay,
            toggle = binding.swProgressiveDelay,
            weakeningWhenChecked = false,
            targetId = LockTargetIds.WAQFA_PROGRESSIVE_DELAY,
            reqKey = WaqfaOptionLockDelegate.REQ_UNLOCK_WAQFA_PROGRESSIVE,
            onApply = viewModel::setProgressiveDelayEnabled
        )
        bindGuardedToggleRow(
            row = binding.rowReasonRequired,
            toggle = binding.swReasonRequired,
            weakeningWhenChecked = false,
            targetId = LockTargetIds.WAQFA_REASON_REQUIRED,
            reqKey = WaqfaOptionLockDelegate.REQ_UNLOCK_WAQFA_REASON,
            onApply = viewModel::setReasonRequired
        )
        binding.rowShowGateStats.setOnClickListener {
            HisnHaptics.toggle(it)
            binding.swShowGateStats.toggle()
        }
        applySwitchRowAccessibility(binding.rowShowGateStats, binding.swShowGateStats)
        binding.swShowGateStats.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            viewModel.setShowGateStatsDuringPause(isChecked)
        }
        bindGuardedToggleRow(
            row = durationsBinding.rowAllowCustomDuration,
            toggle = durationsBinding.swAllowCustomDuration,
            weakeningWhenChecked = true,
            targetId = LockTargetIds.WAQFA_CUSTOM_DURATION,
            reqKey = WaqfaOptionLockDelegate.REQ_UNLOCK_WAQFA_CUSTOM_DUR,
            onApply = viewModel::setAllowCustomDuration
        )
        bindGuardedToggleRow(
            row = binding.rowAllowOpenSession,
            toggle = binding.swAllowOpenSession,
            weakeningWhenChecked = true,
            targetId = LockTargetIds.WAQFA_OPEN_SESSION,
            reqKey = WaqfaOptionLockDelegate.REQ_UNLOCK_WAQFA_OPEN_SESSION,
            onApply = viewModel::setAllowOpenSession
        )

        binding.rowToggleWaqfaFlexibleOptions.setOnClickListener {
            HisnHaptics.toggle(it)
            isFlexibleOptionsExpanded = !isFlexibleOptionsExpanded
            applyFlexibleOptionsExpanded(isFlexibleOptionsExpanded, animate = true)
        }
        applyFlexibleOptionsExpanded(isFlexibleOptionsExpanded, animate = false)

        binding.btnSaveWaqfaSettings.setOnClickListener {
            if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            HisnHaptics.confirm(binding.btnSaveWaqfaSettings)
            if (viewModel.shouldPromptMasterActivation()) {
                ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                    activity = this,
                    requestKey = REQ_INACTIVE_SAVE_GUARD,
                    dialogTag = TAG_INACTIVE_SAVE_GUARD,
                    shieldNameRes = R.string.shield_name_waqfa,
                    isRemote = viewModel.uiState.value.isRemote
                )
                return@setOnClickListener
            }
            saveSettingsWithLockCheck()
        }
    }

    private fun bindGuardedToggleRow(
        row: View,
        toggle: MaterialSwitch,
        weakeningWhenChecked: Boolean,
        targetId: String,
        reqKey: String,
        onApply: (Boolean) -> Unit
    ) {
        row.setOnClickListener {
            HisnHaptics.toggle(it)
            toggle.toggle()
        }
        applySwitchRowAccessibility(row, toggle)
        toggle.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            if (isChecked == weakeningWhenChecked) {
                lockDelegate.interceptSwitchWeakening(
                    toggle = toggle,
                    revertTo = !weakeningWhenChecked,
                    targetId = targetId,
                    reqKey = reqKey,
                    setSwitchSilently = ::setSwitchSilently
                ) { onApply(isChecked) }
            } else {
                lockDelegate.markStrengthened(targetId)
                onApply(isChecked)
            }
        }
    }

    private fun applySwitchRowAccessibility(row: View, toggle: MaterialSwitch) {
        ViewCompat.setAccessibilityDelegate(row, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Switch::class.java.name
                info.isCheckable = true
                info.setChecked(
                    if (toggle.isChecked) {
                        AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
                    } else {
                        AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
                    }
                )
            }
        })
    }

    private fun handleSaveSucceeded(event: WaqfaSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        lockDelegate.clearAllDraftAuthorizations()
        if (event.updatedPolicy != null) {
            val resultIntent = Intent().apply {
                RemotePolicyHandoffCache.writeToIntent(this, event.updatedPolicy, EXTRA_POLICY_JSON)
            }
            setResult(Activity.RESULT_OK, resultIntent)
        }
        val hasPendingEdits = viewModel.uiState.value.hasUnsavedChanges
        val reconcileResult = event.reconcileResult
        val willStayOpen = if (event.isRemote) {
            hasPendingEdits
        } else {
            reconcileResult is AccessibilityReconcileResult.NeedsManualActivation ||
                (event.pendingUsageAccessPrompt && !viewModel.uiState.value.hasUsageStatsPermission) ||
                hasPendingEdits
        }
        if (event.savedWhileDisabled) {
            ShieldSaveActivationGuard.showSavedWhileDisabledToast(
                context = this,
                shieldNameRes = R.string.shield_name_waqfa,
                isRemote = event.isRemote
            )
        } else if (willStayOpen) {
            HisnFeedback.show(binding.root, R.string.waqfa_settings_saved_toast, HisnFeedback.Severity.SUCCESS)
        } else {
            Toast.makeText(applicationContext, getString(R.string.waqfa_settings_saved_toast), Toast.LENGTH_SHORT).show()
        }

        if (event.isRemote) {
            if (!hasPendingEdits) {
                finish()
            } else {
                renderSaveBar(viewModel.uiState.value)
            }
            return
        }

        when {
            reconcileResult is AccessibilityReconcileResult.NeedsManualActivation -> {
                renderSaveBar(viewModel.uiState.value)
                awaitingA11yReturn = true
                val reason = AccessibilityOnboardingBottomSheet.reasonFromSet(reconcileResult.reasons)
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    fragmentManager = supportFragmentManager,
                    reason = reason
                )
                viewModel.clearPendingPrompts()
            }
            event.pendingUsageAccessPrompt && !viewModel.uiState.value.hasUsageStatsPermission -> {
                renderSaveBar(viewModel.uiState.value)
                awaitingUsageReturn = true
                showUsageAccessPromptDialog()
                viewModel.clearPendingPrompts()
            }
            hasPendingEdits -> {
                renderSaveBar(viewModel.uiState.value)
            }
            reconcileResult is AccessibilityReconcileResult.EnabledSilently -> {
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
                            is WaqfaSettingsEvent.SaveSucceeded -> handleSaveSucceeded(event)
                            is WaqfaSettingsEvent.SaveFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    renderSaveBar(viewModel.uiState.value)
                                    val isOfflineFail = isRemote && (
                                        !NetworkConnectivityMonitor.isOnlineNow(this@WaqfaSettingsActivity) ||
                                            PolicyRepository.getInstance(this@WaqfaSettingsActivity).lastRemotePushFailureWasOffline
                                        )
                                    HisnFeedback.show(
                                        binding.root,
                                        if (isOfflineFail) R.string.toast_remote_save_offline_draft_kept
                                        else R.string.waqfa_settings_save_failed_toast,
                                        if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                                    )
                                }
                            }
                            is WaqfaSettingsEvent.RemoteLoadFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        applicationContext,
                                        R.string.toast_guardian_policy_save_failed,
                                        Toast.LENGTH_LONG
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

    private fun renderUi(state: WaqfaSettingsUiState) {
        isBindingUi = true
        try {
            val config = state.config

            if (binding.swWaqfaMaster.isChecked != config.isEnabled) {
                binding.swWaqfaMaster.isChecked = config.isEnabled
            }

            if (!state.isRemote) {
                val parts = buildList {
                    if (state.weeklyRetreatCount > 0) {
                        add(getString(R.string.waqfa_stats_summary_retreats, state.weeklyRetreatCount))
                    }
                    if (state.dhikrStats.totalCount > 0 || state.dhikrStats.todayCount > 0) {
                        add(
                            getString(
                                R.string.waqfa_dhikr_stats_badge,
                                state.dhikrStats.todayCount,
                                state.dhikrStats.totalCount
                            )
                        )
                    }
                }
                if (parts.isNotEmpty()) {
                    binding.tvWaqfaStatsSummary.text = parts.joinToString(" · ")
                    binding.tvWaqfaStatsSummary.visibility = View.VISIBLE
                } else {
                    binding.tvWaqfaStatsSummary.visibility = View.GONE
                }
            } else {
                binding.tvWaqfaStatsSummary.visibility = View.GONE
            }

            renderStatusBanner(state)
            targetAppsBinder.render(state)
            dhikrSettingsBinder.render(state)

            if (binding.swProgressiveDelay.isChecked != config.isProgressiveDelayEnabled) {
                binding.swProgressiveDelay.isChecked = config.isProgressiveDelayEnabled
            }

            if (binding.swReasonRequired.isChecked != config.isReasonRequired) {
                binding.swReasonRequired.isChecked = config.isReasonRequired
            }

            if (binding.swShowGateStats.isChecked != config.showGateStatsDuringPause) {
                binding.swShowGateStats.isChecked = config.showGateStatsDuringPause
            }

            durationsReactionBinder.render(config)
            if (binding.swAllowOpenSession.isChecked != config.allowOpenSession) {
                binding.swAllowOpenSession.isChecked = config.allowOpenSession
            }
            if (!flexibleOptionsInitialized) {
                flexibleOptionsInitialized = true
                if (WaqfaSettingsViewModel.shouldAutoExpandFlexibleOptions(config)) {
                    isFlexibleOptionsExpanded = true
                    applyFlexibleOptionsExpanded(expanded = true, animate = false)
                }
            }
            renderSectionsDimming(config.isEnabled)
            if (state.isRemote && ::lockDelegate.isInitialized) {
                lockDelegate.refreshAllAttachedPills()
            }
            renderSaveBar(state)
        } finally {
            isBindingUi = false
        }
    }

    private fun renderStatusBanner(state: WaqfaSettingsUiState) {
        val config = state.config
        when {
            !config.isEnabled -> {
                binding.cardWaqfaStatusBanner.visibility = View.GONE
            }
            !state.isRemote && state.runtimeStatus == com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.SAVED_PENDING_PERMISSION -> {
                binding.tvWaqfaStatusMessage.setText(R.string.shield_status_saved_pending_perm)
                binding.btnWaqfaStatusAction.visibility = View.VISIBLE
                binding.cardWaqfaStatusBanner.visibility = View.VISIBLE
            }
            !state.isRemote && !state.hasUsageStatsPermission && !state.isAccessibilityActive -> {
                binding.tvWaqfaStatusMessage.setText(R.string.waqfa_local_warning_usage_access)
                binding.btnWaqfaStatusAction.visibility = View.VISIBLE
                binding.cardWaqfaStatusBanner.visibility = View.VISIBLE
            }
            state.isRemote && state.wardHasUsageStats == false && state.wardHasAccessibilityService != true -> {
                binding.tvWaqfaStatusMessage.setText(R.string.waqfa_remote_warning_usage_access)
                binding.btnWaqfaStatusAction.visibility = View.GONE
                binding.cardWaqfaStatusBanner.visibility = View.VISIBLE
            }
            else -> {
                binding.cardWaqfaStatusBanner.visibility = View.GONE
            }
        }
    }

    private fun applyFlexibleOptionsExpanded(expanded: Boolean, animate: Boolean) {
        binding.layoutWaqfaFlexibleOptions.isVisible = expanded
        val targetRotation = if (expanded) 180f else 0f
        binding.ivWaqfaFlexibleChevron.animate().cancel()
        if (animate) {
            binding.ivWaqfaFlexibleChevron.animate()
                .rotation(targetRotation)
                .setDuration(DIM_ANIMATION_DURATION_MS)
                .start()
        } else {
            binding.ivWaqfaFlexibleChevron.rotation = targetRotation
        }
    }

    private fun renderSectionsDimming(isEnabled: Boolean) {
        val targetAlpha = if (isEnabled) 1.0f else DISABLED_SECTION_ALPHA
        val previous = lastRenderedMasterEnabled
        lastRenderedMasterEnabled = isEnabled
        setSubtreeInteractive(binding.layoutWaqfaConfigSections, isEnabled)
        if (previous == null) {
            binding.layoutWaqfaConfigSections.alpha = targetAlpha
        } else if (previous != isEnabled) {
            binding.layoutWaqfaConfigSections.animate().cancel()
            binding.layoutWaqfaConfigSections.animate()
                .alpha(targetAlpha)
                .setDuration(DIM_ANIMATION_DURATION_MS)
                .start()
        }
    }

    private val originalEnabledState = java.util.WeakHashMap<View, Boolean>()

    private fun setSubtreeInteractive(view: View, enabled: Boolean) {
        if (view is com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView) return
        if (view.id == R.id.rowToggleWaqfaFlexibleOptions) return
        val isInteractive = view.isClickable ||
            view is CompoundButton ||
            view is EditText ||
            view is Slider ||
            view is Chip ||
            view is MaterialButton ||
            view is Spinner ||
            originalClickableState.containsKey(view) ||
            originalEnabledState.containsKey(view)
        if (isInteractive) {
            if (!enabled) {
                originalEnabledState.getOrPut(view) { view.isEnabled }
                originalClickableState.getOrPut(view) { view.isClickable }
                view.isEnabled = false
                view.isClickable = false
            } else {
                originalEnabledState.remove(view)?.let { view.isEnabled = it }
                originalClickableState.remove(view)?.let { view.isClickable = it }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setSubtreeInteractive(view.getChildAt(i), enabled)
            }
        }
    }

    private fun renderSaveBar(state: WaqfaSettingsUiState) {
        val showBar = WaqfaSettingsViewModel.shouldShowSaveBar(
            hasUnsavedChanges = state.hasUnsavedChanges,
            needsLegacyInstantModeMigration = state.needsLegacyInstantModeMigration
        )
        binding.cardWaqfaSaveBar.visibility = if (showBar) View.VISIBLE else View.GONE
        when {
            state.hasUnsavedChanges -> {
                binding.tvWaqfaSaveHint.setText(R.string.waqfa_unsaved_changes_hint)
                binding.tvWaqfaSaveHint.visibility = View.VISIBLE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_changes)
            }
            state.needsLegacyInstantModeMigration -> {
                binding.tvWaqfaSaveHint.setText(R.string.waqfa_legacy_migration_hint)
                binding.tvWaqfaSaveHint.visibility = View.VISIBLE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_changes)
            }
            else -> {
                binding.tvWaqfaSaveHint.visibility = View.GONE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_changes)
            }
        }
        val canSave = !state.isLoading && showBar
        binding.btnSaveWaqfaSettings.isEnabled = canSave
        binding.btnSaveWaqfaSettings.alpha = if (canSave) 1.0f else 0.45f
    }

    private fun showNumberInputDialog(
        tag: String,
        requestKey: String,
        titleRes: Int,
        hintRes: Int,
        positiveRes: Int,
        validationMode: Int,
        initialText: String = ""
    ) {
        supportFragmentManager.showSafely(tag) {
            TextInputDialogFragment.newInstance(
                requestKey = requestKey,
                titleRes = titleRes,
                hintRes = hintRes,
                initialText = initialText,
                positiveRes = positiveRes,
                negativeRes = R.string.waqfa_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = validationMode
            )
        }
    }

    private fun showAddDurationDialog() = showNumberInputDialog(
        tag = TAG_ADD_DURATION,
        requestKey = REQ_ADD_DURATION,
        titleRes = R.string.waqfa_dialog_add_duration_title,
        hintRes = R.string.waqfa_dialog_add_duration_hint,
        positiveRes = R.string.waqfa_btn_add,
        validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180
    )

    private fun showEditDhikrCountDialog() {
        val current = viewModel.uiState.value.config.dhikrTargetCount.coerceIn(
            WaqfaConfig.MIN_DHIKR_TARGET_COUNT,
            WaqfaConfig.MAX_DHIKR_TARGET_COUNT
        )
        showNumberInputDialog(
            tag = TAG_EDIT_DHIKR_COUNT,
            requestKey = REQ_EDIT_DHIKR_COUNT,
            titleRes = R.string.waqfa_dialog_edit_dhikr_count_title,
            hintRes = R.string.waqfa_dialog_edit_dhikr_count_hint,
            positiveRes = R.string.waqfa_btn_set,
            validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_10_100,
            initialText = current.toString()
        )
    }

    private fun showEditCooldownDialog() {
        val current = viewModel.uiState.value.config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        showNumberInputDialog(
            tag = TAG_EDIT_COOLDOWN,
            requestKey = REQ_EDIT_COOLDOWN,
            titleRes = R.string.waqfa_dialog_edit_cooldown_title,
            hintRes = R.string.waqfa_dialog_edit_cooldown_hint,
            positiveRes = R.string.waqfa_btn_set,
            validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180,
            initialText = current.toString()
        )
    }

    private fun showUsageAccessPromptDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_USAGE_ACCESS_PROMPT) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_USAGE_ACCESS_PROMPT,
                titleRes = R.string.waqfa_usage_access_dialog_title,
                messageRes = R.string.waqfa_usage_access_dialog_msg,
                positiveRes = R.string.waqfa_usage_access_dialog_open_btn,
                negativeRes = R.string.waqfa_permission_dialog_skip_btn
            )
        }
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        } catch (e: Exception) {
            Timber.w(e, "Unable to open Usage Access Settings")
            HisnFeedback.show(binding.root, R.string.waqfa_could_not_open_settings, HisnFeedback.Severity.ERROR)
        }
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        isBindingUi = true
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } finally {
            isBindingUi = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockDelegate.isInitialized) {
            lockDelegate.exportPendingUnlocks(outState)
        }
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
        outState.putBoolean(KEY_AWAITING_USAGE_RETURN, awaitingUsageReturn)
        outState.putBoolean(KEY_FLEXIBLE_EXPANDED, isFlexibleOptionsExpanded)
        if (::durationsReactionBinder.isInitialized) {
            outState.putBoolean(KEY_DURATIONS_EXPANDED, durationsReactionBinder.isDurationsExpanded())
            outState.putBoolean(KEY_TIMEOUT_EXPANDED, durationsReactionBinder.isTimeoutExpanded())
        }
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val MIN_MINUTES = 1
        private const val MAX_MINUTES = 180
        private const val DISABLED_SECTION_ALPHA = 0.45f
        private const val DIM_ANIMATION_DURATION_MS = 180L
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_AWAITING_USAGE_RETURN = "key_awaiting_usage_return"
        private const val KEY_FLEXIBLE_EXPANDED = "key_flexible_expanded"
        private const val KEY_DURATIONS_EXPANDED = "key_durations_expanded"
        private const val KEY_TIMEOUT_EXPANDED = "key_timeout_expanded"
        private const val REQ_ADD_DURATION = "req_waqfa_add_duration"
        private const val TAG_ADD_DURATION = "tag_waqfa_add_duration"
        private const val REQ_EDIT_COOLDOWN = "req_waqfa_edit_cooldown"
        private const val TAG_EDIT_COOLDOWN = "tag_waqfa_edit_cooldown"
        private const val REQ_EDIT_DHIKR_COUNT = "req_waqfa_edit_dhikr_count"
        private const val TAG_EDIT_DHIKR_COUNT = "tag_waqfa_edit_dhikr_count"
        private const val REQ_USAGE_ACCESS_PROMPT = "req_waqfa_usage_access"
        private const val TAG_USAGE_ACCESS_PROMPT = "tag_waqfa_usage_access"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_waqfa_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_waqfa_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_waqfa_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_waqfa_discard_changes"
        private const val TAG_WAQFA_HOW_IT_WORKS_GUIDE = "waqfa_how_it_works_guide"
    }
}
