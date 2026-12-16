package com.drmohammed.antiporn.hiddenbrowser.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityHiddenBrowserShieldSettingsBinding
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserBlockMode
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserReaction
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.Locale

/**
 * Settings Activity for Hidden Browser Shield.
 * Supports both local Self-Control and remote Guardian Control modes.
 */
class HiddenBrowserShieldSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHiddenBrowserShieldSettingsBinding
    private val viewModel: HiddenBrowserShieldSettingsViewModel by viewModel()
    private lateinit var appsAdapter: HiddenBrowserSelectedAppsAdapter

    private var isBindingUi = false
    private var awaitingA11yReturn = false
    private var lastFortressIds: List<String> = emptyList()
    private var lastRenderedAppRules: Map<String, HiddenBrowserBlockMode>? = null
    private var lastRenderedDisplayInfo: Map<String, String>? = null
    private var lastRenderedEditableState: Pair<Boolean, Boolean>? = null
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        binding = ActivityHiddenBrowserShieldSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID)
        val handoffToken = intent.getStringExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN)
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)

        if (!isRemote && !isLocalAccessPermitted()) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupToolbar(isRemote)
        setupRecyclerView()
        setupListeners()
        observeUiState()

        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                viewModel.setMasterEnabled(true)
                binding.btnSaveHiddenBrowserSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onSaveWithoutEnabling = {
                binding.btnSaveHiddenBrowserSettings.isEnabled = false
                viewModel.saveSettings()
            },
            onCancelled = {
                binding.btnSaveHiddenBrowserSettings.isEnabled = !viewModel.uiState.value.isLoading
            }
        )

        viewModel.initialize(isRemote, wardId, handoffToken, policyJson)
    }

    override fun onResume() {
        super.onResume()
        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        if (!isRemote && !isLocalAccessPermitted()) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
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

    private fun isLocalAccessPermitted(): Boolean =
        SelfControlAccessGateRegistry.getActiveGate().canAccess(this) &&
            SelfControlAccessGateRegistry.isSelfControlPermitted(this) &&
            SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.HIDDEN_BROWSER_SHIELD)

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
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    private fun setupRecyclerView() {
        appsAdapter = HiddenBrowserSelectedAppsAdapter(
            onModeChanged = { pkg, mode -> viewModel.setAppBlockMode(pkg, mode) },
            onRemoveApp = { pkg -> viewModel.removeApp(pkg) }
        )
        binding.rvSelectedApps.layoutManager = LinearLayoutManager(this)
        binding.rvSelectedApps.adapter = appsAdapter
    }

    private fun setupListeners() {
        binding.swHiddenBrowserMaster.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) viewModel.setMasterEnabled(isChecked)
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
            if (selected != null) viewModel.applyPickedPackages(selected)
        }

        binding.btnSelectApps.setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(HiddenBrowserAppPickerBottomSheet.TAG) != null) return@setOnClickListener
            val state = viewModel.uiState.value
            HiddenBrowserAppPickerBottomSheet.newInstance(
                state.isRemote, state.wardId.orEmpty(), state.config.appRules.keys
            ).show(supportFragmentManager, HiddenBrowserAppPickerBottomSheet.TAG)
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

        binding.etFreezeDuration.doAfterTextChanged { text ->
            if (isBindingUi) return@doAfterTextChanged
            val parsed = text?.toString()?.trim()?.toIntOrNull()
            if (parsed != null &&
                parsed in HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
            ) {
                binding.tilFreezeDuration.error = null
                viewModel.setFreezeDurationMinutes(parsed)
            }
        }

        binding.actvTargetFortress.setOnItemClickListener { _, _, position, _ ->
            if (isBindingUi) return@setOnItemClickListener
            val selected = viewModel.uiState.value.availableFortresses.getOrNull(position)
                ?: return@setOnItemClickListener
            viewModel.setTargetFortressId(selected.id)
        }

        binding.btnSaveHiddenBrowserSettings.setOnClickListener {
            if (!validateInputs()) return@setOnClickListener
            if (viewModel.shouldPromptMasterActivation()) {
                ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                    this, REQ_INACTIVE_SAVE_GUARD, TAG_INACTIVE_SAVE_GUARD,
                    R.string.shield_name_hidden_browser, viewModel.uiState.value.isRemote
                )
                return@setOnClickListener
            }
            binding.btnSaveHiddenBrowserSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun validateInputs(): Boolean {
        val state = viewModel.uiState.value
        if (state.config.reaction == HiddenBrowserReaction.EXIT_AND_FREEZE) {
            val rawMinutes = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
            if (rawMinutes == null ||
                rawMinutes !in HiddenBrowserShieldConfig.MIN_FREEZE_MINUTES..HiddenBrowserShieldConfig.MAX_FREEZE_MINUTES
            ) {
                binding.tilFreezeDuration.error = getString(R.string.word_shield_freeze_range_error)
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
                                binding.btnSaveHiddenBrowserSettings.isEnabled = true
                                Toast.makeText(this@HiddenBrowserShieldSettingsActivity, R.string.hidden_browser_save_failed_toast, Toast.LENGTH_SHORT).show()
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
        event.updatedPolicy?.let { updated ->
            val resultIntent = Intent().apply {
                putExtra(RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN, RemotePolicyHandoffCache.put(updated))
                val json = updated.toJson()
                if (json.length <= MAX_BINDER_JSON_CHARS) {
                    putExtra(EXTRA_UPDATED_POLICY_JSON, json)
                }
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
                binding.btnSaveHiddenBrowserSettings.isEnabled = true
                awaitingA11yReturn = true
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    supportFragmentManager, AccessibilityOnboardingBottomSheet.REASON_HIDDEN_BROWSER_SHIELD
                )
            }
            is AccessibilityReconcileResult.EnabledSilently -> {
                val shown = BankingShortcutPromptHelper.maybePrompt(this) { if (!isFinishing && !isDestroyed) finish() }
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
            binding.btnSelectApps.isEnabled = !state.isLoading
            binding.btnSaveHiddenBrowserSettings.isEnabled = !state.isLoading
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
        binding.tilFreezeDuration.visibility = if (showFreeze) View.VISIBLE else View.GONE
        val desiredMinutes = config.freezeDurationMinutes.toString()
        if (binding.etFreezeDuration.text?.toString() != desiredMinutes && !binding.etFreezeDuration.hasFocus()) {
            binding.etFreezeDuration.setText(desiredMinutes)
        }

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
        val shouldWarn = state.isRemote &&
            state.config.isEnabled &&
            state.wardHasAccessibilityService == false &&
            state.wardCanWriteSecureSettings == false
        binding.cardHiddenBrowserRemoteWarning.visibility = if (shouldWarn) View.VISIBLE else View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_hidden_browser_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_hidden_browser_inactive_save_guard"
        private const val MAX_BINDER_JSON_CHARS = 100_000
    }
}
