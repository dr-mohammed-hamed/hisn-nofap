package com.drmohammed.antiporn.waqfa.ui.settings

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutPromptHelper
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.TextInputDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.LocalAccessResult
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.drmohammed.antiporn.ui.guide.FeatureGuideId
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.drmohammed.antiporn.waqfa.model.WaqfaTimeoutReactionType
import com.drmohammed.antiporn.waqfa.ui.gate.WaqfaGateActivity
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.Locale

/**
 * شاشة إعدادات وإدارة نظام «وَقْفَة».
 * تمكّن المستخدم في لوحة التحكم الذاتي أو المشرف عن بعد من تخصيص التطبيقات المعترضة وردود الفعل وشروط الدخول.
 */
class WaqfaSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWaqfaSettingsBinding
    private val viewModel: WaqfaSettingsViewModel by viewModel()
    private var isBindingUi = false
    private var lastRenderedDurationsSignature: String = ""
    private var lastRenderedAppsSignature: String = ""
    private var lastRenderedMasterEnabled: Boolean? = null
    private var awaitingA11yReturn = false
    private var awaitingUsageReturn = false
    private val renderedIconViews = mutableListOf<ImageView>()
    private val cooldownPresetChips = linkedMapOf<Int, Chip>()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        awaitingUsageReturn = savedInstanceState?.getBoolean(KEY_AWAITING_USAGE_RETURN, false) ?: false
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

        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID)
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WAQFA)
            if (accessResult != LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
        }

        setupBackHandling()
        setupToolbar(isRemote)
        setupCooldownPresets()
        setupListeners()
        observeUiState()

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                viewModel.setWaqfaEnabled(true)
                binding.btnSaveWaqfaSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onSaveWithoutEnabling = {
                binding.btnSaveWaqfaSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onCancelled = {
                binding.btnSaveWaqfaSettings.isEnabled = !viewModel.uiState.value.isLoading
            }
        )

        viewModel.initialize(isRemote, wardId, policyJson)
    }

    private fun registerFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            WaqfaAppPickerBottomSheet.REQUEST_KEY,
            this
        ) { _, bundle ->
            val targets = bundle.getStringArrayList(WaqfaAppPickerBottomSheet.RESULT_TARGETS)?.toSet() ?: emptySet()
            viewModel.setTargetPackages(targets)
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
        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        if (!isRemote) {
            val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WAQFA)
            if (accessResult != LocalAccessResult.ALLOWED) {
                SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, accessResult)
                finish()
                return
            }
        }

        viewModel.refreshEngineStatus()
        val state = viewModel.uiState.value

        if (awaitingA11yReturn && state.isAccessibilityActive) {
            awaitingA11yReturn = false
            Toast.makeText(this, R.string.a11y_onboarding_enabled_success_toast, Toast.LENGTH_SHORT).show()
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }

        if (awaitingUsageReturn && state.hasUsageStatsPermission) {
            awaitingUsageReturn = false
            Toast.makeText(this, R.string.waqfa_usage_access_granted_toast, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        cancelTargetAppIconLoads()
        binding.layoutWaqfaConfigSections.animate().cancel()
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

    private fun setupCooldownPresets() {
        binding.cgCooldownPresets.removeAllViews()
        cooldownPresetChips.clear()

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
        val bgColors = ColorStateList(states, intArrayOf(primaryContainer, surfaceHigh))
        val textColors = ColorStateList(states, intArrayOf(onPrimaryContainer, onSurface))
        val strokeColors = ColorStateList(states, intArrayOf(primary, outlineVariant))

        for (preset in COOLDOWN_PRESETS) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                tag = preset
                text = resources.getQuantityString(R.plurals.waqfa_minutes_plural, preset, preset)
                isCheckable = true
                isCheckedIconVisible = false
                setEnsureMinTouchTargetSize(true)
                chipBackgroundColor = bgColors
                setTextColor(textColors)
                chipStrokeColor = strokeColors
                chipStrokeWidth = dpToPx(1f)
                setOnClickListener {
                    if (isBindingUi) return@setOnClickListener
                    HisnHaptics.toggle(this)
                    viewModel.setCooldownMinutes(preset)
                    isBindingUi = true
                    try {
                        renderCooldownPresetSelection(viewModel.uiState.value.config.cooldownMinutes)
                    } finally {
                        isBindingUi = false
                    }
                }
            }
            cooldownPresetChips[preset] = chip
            binding.cgCooldownPresets.addView(chip)
        }
    }

    private fun setupListeners() {
        binding.rowWaqfaMaster.setOnClickListener {
            HisnHaptics.toggle(it)
            binding.swWaqfaMaster.toggle()
        }
        applySwitchRowAccessibility(binding.rowWaqfaMaster, binding.swWaqfaMaster)

        binding.swWaqfaMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            viewModel.setWaqfaEnabled(isChecked)
        }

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

        bindToggleRow(binding.rowProgressiveDelay, binding.swProgressiveDelay) { isChecked ->
            viewModel.setProgressiveDelayEnabled(isChecked)
        }
        bindToggleRow(binding.rowReasonRequired, binding.swReasonRequired) { isChecked ->
            viewModel.setReasonRequired(isChecked)
        }
        bindToggleRow(binding.rowAllowCustomDuration, binding.swAllowCustomDuration) { isChecked ->
            viewModel.setAllowCustomDuration(isChecked)
        }
        bindToggleRow(binding.rowAllowOpenSession, binding.swAllowOpenSession) { isChecked ->
            viewModel.setAllowOpenSession(isChecked)
        }

        binding.rgTimeoutReaction.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            when (checkedId) {
                R.id.rbExitOnly -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.EXIT_ONLY)
                    binding.cardCooldownDuration.visibility = View.GONE
                }
                R.id.rbExitAndFreeze -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.EXIT_AND_FREEZE)
                    binding.cardCooldownDuration.visibility = View.VISIBLE
                }
                R.id.rbNotifyOnly -> {
                    viewModel.setTimeoutReactionType(WaqfaTimeoutReactionType.NOTIFY_ONLY)
                    binding.cardCooldownDuration.visibility = View.GONE
                }
            }
        }

        binding.btnCooldownMinus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.decrementCooldownMinutes()
        }

        binding.btnCooldownPlus.setOnClickListener {
            HisnHaptics.toggle(it)
            viewModel.incrementCooldownMinutes()
        }

        binding.cardCooldownValue.setOnClickListener {
            HisnHaptics.toggle(it)
            showEditCooldownDialog()
        }

        binding.btnAddDuration.setOnClickListener {
            HisnHaptics.toggle(it)
            showAddDurationDialog()
        }

        binding.btnSaveWaqfaSettings.setOnClickListener {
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
            binding.btnSaveWaqfaSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun bindToggleRow(
        row: View,
        toggle: MaterialSwitch,
        onChanged: (Boolean) -> Unit
    ) {
        row.setOnClickListener {
            HisnHaptics.toggle(it)
            toggle.toggle()
        }
        applySwitchRowAccessibility(row, toggle)
        toggle.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            onChanged(isChecked)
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
        if (event.updatedPolicy != null) {
            setResult(
                Activity.RESULT_OK,
                Intent().putExtra(EXTRA_POLICY_JSON, event.updatedPolicy.toJson())
            )
        }
        if (event.savedWhileDisabled) {
            ShieldSaveActivationGuard.showSavedWhileDisabledToast(
                context = this,
                shieldNameRes = R.string.shield_name_waqfa,
                isRemote = event.isRemote
            )
        } else {
            Toast.makeText(this, getString(R.string.waqfa_settings_saved_toast), Toast.LENGTH_SHORT).show()
        }

        if (event.isRemote) {
            if (!viewModel.uiState.value.hasUnsavedChanges) {
                finish()
            } else {
                binding.btnSaveWaqfaSettings.isEnabled = !viewModel.uiState.value.isLoading
            }
            return
        }

        val hasPendingEdits = viewModel.uiState.value.hasUnsavedChanges
        val reconcileResult = event.reconcileResult
        when {
            reconcileResult is AccessibilityReconcileResult.NeedsManualActivation -> {
                binding.btnSaveWaqfaSettings.isEnabled = true
                awaitingA11yReturn = true
                val reason = AccessibilityOnboardingBottomSheet.reasonFromSet(reconcileResult.reasons)
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    fragmentManager = supportFragmentManager,
                    reason = reason
                )
                viewModel.clearPendingPrompts()
            }
            event.pendingUsageAccessPrompt && !viewModel.uiState.value.hasUsageStatsPermission -> {
                binding.btnSaveWaqfaSettings.isEnabled = true
                awaitingUsageReturn = true
                showUsageAccessPromptDialog()
                viewModel.clearPendingPrompts()
            }
            hasPendingEdits -> {
                binding.btnSaveWaqfaSettings.isEnabled = !viewModel.uiState.value.isLoading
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
                                    binding.btnSaveWaqfaSettings.isEnabled = true
                                    Toast.makeText(
                                        this@WaqfaSettingsActivity,
                                        getString(R.string.waqfa_settings_save_failed_toast),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                            is WaqfaSettingsEvent.RemoteLoadFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        this@WaqfaSettingsActivity,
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

    private fun renderUi(state: WaqfaSettingsUiState) {
        isBindingUi = true
        try {
            val config = state.config

            if (binding.swWaqfaMaster.isChecked != config.isEnabled) {
                binding.swWaqfaMaster.isChecked = config.isEnabled
            }

            if (!state.isRemote && state.weeklyRetreatCount > 0) {
                binding.tvWaqfaWeeklyRetreat.text = getString(
                    R.string.waqfa_weekly_retreat_badge,
                    state.weeklyRetreatCount
                )
                binding.tvWaqfaWeeklyRetreat.visibility = View.VISIBLE
            } else {
                binding.tvWaqfaWeeklyRetreat.visibility = View.GONE
            }

            renderStatusBanner(state)
            renderSectionsDimming(config.isEnabled)
            renderTargetAppsCard(state)

            if (binding.swProgressiveDelay.isChecked != config.isProgressiveDelayEnabled) {
                binding.swProgressiveDelay.isChecked = config.isProgressiveDelayEnabled
            }

            if (binding.swReasonRequired.isChecked != config.isReasonRequired) {
                binding.swReasonRequired.isChecked = config.isReasonRequired
            }

            if (binding.swAllowCustomDuration.isChecked != config.allowCustomDuration) {
                binding.swAllowCustomDuration.isChecked = config.allowCustomDuration
            }

            if (binding.swAllowOpenSession.isChecked != config.allowOpenSession) {
                binding.swAllowOpenSession.isChecked = config.allowOpenSession
            }

            when (config.timeoutReactionType) {
                WaqfaTimeoutReactionType.EXIT_ONLY -> {
                    binding.rbExitOnly.isChecked = true
                    binding.cardCooldownDuration.visibility = View.GONE
                }
                WaqfaTimeoutReactionType.EXIT_AND_FREEZE -> {
                    binding.rbExitAndFreeze.isChecked = true
                    binding.cardCooldownDuration.visibility = View.VISIBLE
                }
                WaqfaTimeoutReactionType.NOTIFY_ONLY -> {
                    binding.rbNotifyOnly.isChecked = true
                    binding.cardCooldownDuration.visibility = View.GONE
                }
            }

            val cooldown = config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
            val cooldownText = resources.getQuantityString(R.plurals.waqfa_minutes_plural, cooldown, cooldown)
            binding.tvCooldownValue.text = cooldownText
            binding.cardCooldownValue.contentDescription =
                "${getString(R.string.waqfa_dialog_edit_cooldown_title)}, $cooldownText"
            binding.btnCooldownMinus.isEnabled = cooldown > MIN_MINUTES
            binding.btnCooldownPlus.isEnabled = cooldown < MAX_MINUTES
            renderCooldownPresetSelection(cooldown)

            val durationsSig = config.quickDurationsMinutes.joinToString(",")
            if (durationsSig != lastRenderedDurationsSignature) {
                lastRenderedDurationsSignature = durationsSig
                renderQuickDurationChips(config.quickDurationsMinutes)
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

    private fun renderSectionsDimming(isEnabled: Boolean) {
        val targetAlpha = if (isEnabled) 1.0f else DISABLED_SECTION_ALPHA
        val previous = lastRenderedMasterEnabled
        lastRenderedMasterEnabled = isEnabled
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

    private fun renderTargetAppsCard(state: WaqfaSettingsUiState) {
        val count = state.config.targetPackages.size
        val previewByPkg = state.selectedAppPreviews.associateBy { it.packageName }
        val previews = if (count == 0) {
            emptyList()
        } else {
            state.config.targetPackages.map { pkg ->
                previewByPkg[pkg] ?: WaqfaSelectedAppPreview(
                    packageName = pkg,
                    appName = pkg.substringAfterLast('.')
                )
            }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        }

        binding.tvTargetAppsTitle.text = if (count == 0) {
            getString(R.string.waqfa_target_apps_empty_title)
        } else {
            resources.getQuantityString(R.plurals.waqfa_target_apps_count, count, count)
        }

        val locales = resources.configuration.locales
        val activeLang = if (!locales.isEmpty) locales[0].language else Locale.getDefault().language
        val separator = if (activeLang == "ar") "، " else ", "
        binding.tvTargetAppsSummary.text = when {
            count == 0 -> getString(R.string.waqfa_target_apps_empty_desc)
            count <= 2 -> previews.joinToString(separator) { it.appName }
            else -> {
                val head = previews.take(2).joinToString(separator) { it.appName }
                val remaining = count - 2
                resources.getQuantityString(
                    R.plurals.waqfa_target_apps_summary_more,
                    remaining,
                    head,
                    remaining
                )
            }
        }

        val signature = buildString {
            append(state.isRemote)
            append('|')
            append(count)
            append('|')
            previews.take(MAX_PREVIEW_ICONS).forEach {
                append(it.packageName)
                append(':')
                append(it.appName)
                append(',')
            }
        }

        if (signature == lastRenderedAppsSignature) return
        lastRenderedAppsSignature = signature

        cancelTargetAppIconLoads()
        binding.layoutTargetAppIcons.removeAllViews()

        if (count == 0) {
            val circleSize = dpToPx(40f).toInt()
            val iconSize = dpToPx(22f).toInt()
            val container = android.widget.FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(circleSize, circleSize)
                setBackgroundResource(R.drawable.bg_shield_icon_circle)
            }
            val iconView = ImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                setImageResource(R.drawable.ic_apps)
                imageTintList = ColorStateList.valueOf(
                    MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)
                )
                contentDescription = null
            }
            container.addView(iconView)
            binding.layoutTargetAppIcons.addView(container)
            return
        }

        val tileSize = dpToPx(32f).toInt()
        val overlapMargin = -dpToPx(8f).toInt()
        val ringColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainer
        )
        val tileBgColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )

        val visibleItems = previews.take(MAX_PREVIEW_ICONS)
        visibleItems.forEachIndexed { index, item ->
            val lp = LinearLayout.LayoutParams(tileSize, tileSize).apply {
                if (index > 0) marginStart = overlapMargin
            }
            val tile = MaterialCardView(this).apply {
                layoutParams = lp
                radius = dpToPx(10f)
                cardElevation = 0f
                setCardBackgroundColor(tileBgColor)
                strokeColor = ringColor
                strokeWidth = dpToPx(1.5f).toInt()
            }
            val iv = ImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = item.appName
            }
            tile.addView(iv)
            renderedIconViews.add(iv)
            binding.layoutTargetAppIcons.addView(tile)
            AppIconResolver.loadIcon(
                imageView = iv,
                packageName = item.packageName,
                appName = item.appName,
                isLocalMode = !state.isRemote
            )
        }

        val overflow = count - MAX_PREVIEW_ICONS
        if (overflow > 0) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                tileSize
            ).apply {
                marginStart = overlapMargin
            }
            val badge = TextView(this).apply {
                layoutParams = lp
                minWidth = tileSize
                setPadding(dpToPx(6f).toInt(), 0, dpToPx(6f).toInt(), 0)
                setBackgroundResource(R.drawable.bg_waqfa_app_icon_ring)
                gravity = Gravity.CENTER
                text = getString(R.string.waqfa_target_apps_overflow_badge, overflow)
                setTextAppearance(R.style.TextAppearance_Hisn_LabelSmall)
                setTextColor(
                    MaterialColors.getColor(
                        binding.root,
                        com.google.android.material.R.attr.colorOnSurfaceVariant
                    )
                )
                maxLines = 1
            }
            binding.layoutTargetAppIcons.addView(badge)
        }
    }

    private fun cancelTargetAppIconLoads() {
        renderedIconViews.forEach { AppIconResolver.cancelLoad(it) }
        renderedIconViews.clear()
    }

    private fun renderCooldownPresetSelection(cooldownMinutes: Int) {
        val matchingChip = cooldownPresetChips[cooldownMinutes]
        if (matchingChip != null) {
            if (!matchingChip.isChecked) {
                binding.cgCooldownPresets.check(matchingChip.id)
            }
        } else {
            binding.cgCooldownPresets.clearCheck()
        }
    }

    private fun renderSaveBar(state: WaqfaSettingsUiState) {
        when {
            state.hasUnsavedChanges -> {
                binding.tvWaqfaSaveHint.setText(R.string.waqfa_unsaved_changes_hint)
                binding.tvWaqfaSaveHint.visibility = View.VISIBLE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_changes)
            }
            state.needsLegacyInstantModeMigration -> {
                binding.tvWaqfaSaveHint.setText(R.string.waqfa_legacy_migration_hint)
                binding.tvWaqfaSaveHint.visibility = View.VISIBLE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_settings)
            }
            else -> {
                binding.tvWaqfaSaveHint.visibility = View.GONE
                binding.btnSaveWaqfaSettings.setText(R.string.waqfa_btn_save_settings)
            }
        }
        binding.btnSaveWaqfaSettings.isEnabled = !state.isLoading
    }

    private fun renderQuickDurationChips(durations: List<Int>) {
        binding.cgQuickDurations.removeAllViews()
        val surfaceContainer = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh
        )
        val defaultBorder = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant
        )
        val onSurfaceColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurface
        )
        val onSurfaceVariant = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSurfaceVariant
        )

        for (duration in durations) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = resources.getQuantityString(R.plurals.waqfa_minutes_plural, duration, duration)
                isCloseIconVisible = true
                isCheckable = false
                setEnsureMinTouchTargetSize(true)
                setTextColor(onSurfaceColor)
                closeIconTint = ColorStateList.valueOf(onSurfaceVariant)
                chipBackgroundColor = ColorStateList.valueOf(surfaceContainer)
                chipStrokeColor = ColorStateList.valueOf(defaultBorder)
                chipStrokeWidth = dpToPx(1f)
                setOnCloseIconClickListener {
                    HisnHaptics.toggle(this)
                    val success = viewModel.removeQuickDuration(duration)
                    if (!success) {
                        Toast.makeText(
                            this@WaqfaSettingsActivity,
                            getString(R.string.waqfa_error_min_one_duration),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            binding.cgQuickDurations.addView(chip)
        }
    }

    private fun showAddDurationDialog() {
        supportFragmentManager.showSafely(TAG_ADD_DURATION) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_ADD_DURATION,
                titleRes = R.string.waqfa_dialog_add_duration_title,
                hintRes = R.string.waqfa_dialog_add_duration_hint,
                positiveRes = R.string.waqfa_btn_add,
                negativeRes = R.string.waqfa_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180
            )
        }
    }

    private fun showEditCooldownDialog() {
        val current = viewModel.uiState.value.config.cooldownMinutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        supportFragmentManager.showSafely(TAG_EDIT_COOLDOWN) {
            TextInputDialogFragment.newInstance(
                requestKey = REQ_EDIT_COOLDOWN,
                titleRes = R.string.waqfa_dialog_edit_cooldown_title,
                hintRes = R.string.waqfa_dialog_edit_cooldown_hint,
                initialText = current.toString(),
                positiveRes = R.string.waqfa_btn_set,
                negativeRes = R.string.waqfa_btn_cancel,
                inputType = InputType.TYPE_CLASS_NUMBER,
                singleLine = true,
                validationMode = TextInputDialogFragment.VALIDATION_INT_RANGE_1_180
            )
        }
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
            Toast.makeText(this, getString(R.string.waqfa_could_not_open_settings), Toast.LENGTH_SHORT).show()
        }
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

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
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
        outState.putBoolean(KEY_AWAITING_USAGE_RETURN, awaitingUsageReturn)
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val MIN_MINUTES = 1
        private const val MAX_MINUTES = 180
        private const val MAX_PREVIEW_ICONS = 4
        private const val DISABLED_SECTION_ALPHA = 0.72f
        private const val DIM_ANIMATION_DURATION_MS = 180L
        private val COOLDOWN_PRESETS = listOf(1, 3, 5, 10, 15)
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_AWAITING_USAGE_RETURN = "key_awaiting_usage_return"
        private const val REQ_ADD_DURATION = "req_waqfa_add_duration"
        private const val TAG_ADD_DURATION = "tag_waqfa_add_duration"
        private const val REQ_EDIT_COOLDOWN = "req_waqfa_edit_cooldown"
        private const val TAG_EDIT_COOLDOWN = "tag_waqfa_edit_cooldown"
        private const val REQ_USAGE_ACCESS_PROMPT = "req_waqfa_usage_access"
        private const val TAG_USAGE_ACCESS_PROMPT = "tag_waqfa_usage_access"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_waqfa_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_waqfa_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_waqfa_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_waqfa_discard_changes"
        private const val TAG_WAQFA_HOW_IT_WORKS_GUIDE = "waqfa_how_it_works_guide"
    }
}
