package com.drmohammed.antiporn.wordshield.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationUiHelper
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutPromptHelper
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.ShieldSaveActivationGuard
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.LocalAccessResult
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Lean coordinator Activity for Word Shield settings.
 * Delegates section UI to [WordShieldScopeViewBinder], [WordShieldWordsViewBinder],
 * and [WordShieldReactionViewBinder], and lock orchestration to [WordShieldLockCoordinator].
 */
class WordShieldSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWordShieldSettingsBinding
    private val viewModel: WordShieldSettingsViewModel by viewModel()
    private val policyRepository: PolicyRepository by inject()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()

    private lateinit var lockCoordinator: WordShieldLockCoordinator
    private lateinit var scopeViewBinder: WordShieldScopeViewBinder
    private lateinit var wordsViewBinder: WordShieldWordsViewBinder
    private lateinit var reactionViewBinder: WordShieldReactionViewBinder

    private var isRemote = false
    private var isBindingUi = false
    private var awaitingA11yReturn = false
    private var pendingAutoAddedOnSave = false
    private var pendingAutoAddedCount = 0
    private var pendingAutoSkippedCount = 0
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()
    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = handleBackPress()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        pendingAutoAddedOnSave = savedInstanceState?.getBoolean(KEY_PENDING_AUTO_ADDED_ON_SAVE, false) ?: false
        pendingAutoAddedCount = savedInstanceState?.getInt(KEY_PENDING_AUTO_ADDED_COUNT, 0) ?: 0
        pendingAutoSkippedCount = savedInstanceState?.getInt(KEY_PENDING_AUTO_SKIPPED_COUNT, 0) ?: 0
        val restoredCustomFreeze = savedInstanceState?.getBoolean(KEY_CUSTOM_FREEZE_SELECTED, false) ?: false
        val restoredCustomFreezeText = savedInstanceState?.getString(KEY_CUSTOM_FREEZE_DRAFT_TEXT)

        binding = ActivityWordShieldSettingsBinding.inflate(layoutInflater)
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

        lockCoordinator = WordShieldLockCoordinator(
            activity = this,
            binding = binding,
            isRemote = isRemote,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard,
            viewModel = viewModel,
            policyProvider = { readCurrentPolicyOrNull() },
            onProceedSave = {
                binding.btnSaveWordShield.isEnabled = false
                viewModel.saveSettings()
            },
            onSaveDenied = {
                resetPendingAutoAdd()
                updateSaveButtonEnabled(viewModel.uiState.value)
            },
            onSaveExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            }
        ).also { it.setup(savedInstanceState) }

        if (isRemote) binding.toolbar.title = getString(R.string.word_shield_guardian_card_title)
        if (!isRemote) {
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.PAGE_WORD_SHIELD,
                    com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.WS_MASTER,
                    com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.WS_WORDS,
                    com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.WS_REACTION,
                    com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.WS_SCOPE
                )
            )
        }
        binding.toolbar.setNavigationOnClickListener { handleBackPress() }

        setupViewBinders(restoredCustomFreeze, restoredCustomFreezeText)
        setupListeners()
        registerDialogListeners()
        observeUiState()

        viewModel.initialize(isRemote, wardId, handoffToken, policyJson)
        if (viewModel.getInitialConfig() != null) {
            lockCoordinator.restoreDraftGuardianLocks(savedInstanceState)
        }
    }

    private fun setupViewBinders(restoredCustomFreeze: Boolean, restoredCustomFreezeText: String?) {
        scopeViewBinder = WordShieldScopeViewBinder(
            binding, { isBindingUi }, { viewModel.setScopeMode(it) }, { openAppPicker() }
        ).also { it.setup() }
        wordsViewBinder = WordShieldWordsViewBinder(
            binding, { viewModel.toggleWordsExpanded() }, { viewModel.setWordsExpanded(true) },
            { viewModel.toggleWordsVisibility() }, { raw -> viewModel.addWords(raw).also { lockCoordinator.onWordsAdded() } },
            { word -> handleRemoveWordRequested(word) }, { viewModel.setWordSearchQuery(it) }, { viewModel.setHasPendingWordInput(it) }
        ).also { it.setup() }
        reactionViewBinder = WordShieldReactionViewBinder(
            binding, { isBindingUi }, { viewModel.toggleReactionExpanded() }, { viewModel.setReaction(it) },
            { viewModel.setFreezeDurationMinutes(it) }, { viewModel.setTargetFortressId(it) },
            { updateSaveButtonEnabled(viewModel.uiState.value) }, { viewModel.uiState.value.availableFortresses }
        ).also { it.setup(restoredCustomFreeze, restoredCustomFreezeText) }
    }

    private fun setupListeners() {
        binding.swWordShieldMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            if (!isChecked && lockCoordinator.shouldInterceptMasterDisable()) {
                isBindingUi = true
                try { binding.swWordShieldMaster.isChecked = true } finally { isBindingUi = false }
                lockCoordinator.requestMasterDisableUnlock()
            } else {
                if (isChecked) lockCoordinator.onMasterEnabledByUser()
                viewModel.setMasterEnabled(isChecked)
            }
        }
        binding.cardWordShieldEngineStatus.setOnClickListener {
            if (viewModel.uiState.value.isRemote) return@setOnClickListener
            a11yActivationUiHelper.requestActivationOrShowSheet(
                activity = this,
                reason = AccessibilityOnboardingBottomSheet.REASON_WORD_SHIELD,
                source = "word_shield_engine_card",
                onRefreshStatus = { viewModel.refreshEngineStatus() },
                onSheetShown = { awaitingA11yReturn = true }
            )
        }
        binding.btnSaveWordShield.setOnClickListener { onSaveClicked() }
    }

    private fun registerDialogListeners() {
        ShieldSaveActivationGuard.attachResultListener(
            activity = this,
            requestKey = REQ_INACTIVE_SAVE_GUARD,
            onEnableAndSave = {
                lockCoordinator.onMasterEnabledByUser()
                viewModel.setMasterEnabled(true)
                lockCoordinator.interceptSave()
            },
            onSaveWithoutEnabling = { lockCoordinator.interceptSave() },
            onCancelled = {
                resetPendingAutoAdd()
                updateSaveButtonEnabled(viewModel.uiState.value)
            }
        )
        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }
        supportFragmentManager.setFragmentResultListener(WordShieldAppPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val selected = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_TARGETS)?.toSet() ?: return@setFragmentResultListener
            val visible = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_VISIBLE_PACKAGES)?.toSet()
            val browsers = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_RESOLVED_BROWSERS)?.toSet()
            val isExclusionMode = bundle.getBoolean(WordShieldAppPickerBottomSheet.RESULT_IS_EXCLUSION_MODE, false)
            if (isExclusionMode) viewModel.updateExcludedApps(selected, visible, browsers)
            else viewModel.updateSelectedApps(selected, visible, browsers)
        }
    }

    private fun onSaveClicked() {
        val currentState = viewModel.uiState.value
        if (currentState.isLoading || currentState.isMissingRemoteHandoff) return
        if (!isRemote && !DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) return
        if (!reactionViewBinder.validateCustomFreezeDuration(currentState.config)) {
            viewModel.setReactionExpanded(true)
            updateSaveButtonEnabled(currentState)
            return
        }
        val hasPending = wordsViewBinder.hasPendingInput()
        val pendingResult = if (hasPending) wordsViewBinder.submitPendingWords(showFeedback = false) else null
        if (pendingResult != null && pendingResult.addedCount == 0 &&
            (pendingResult.rejectedCount > 0 || !viewModel.uiState.value.hasUnsavedChanges)
        ) {
            resetPendingAutoAdd()
            HisnFeedback.show(binding.root, R.string.word_shield_add_result_none, HisnFeedback.Severity.WARNING)
            return
        }
        if ((pendingResult?.addedCount ?: 0) > 0) {
            pendingAutoAddedOnSave = true
            pendingAutoAddedCount = pendingResult?.addedCount ?: 0
            pendingAutoSkippedCount = (pendingResult?.duplicateCount ?: 0) + (pendingResult?.rejectedCount ?: 0)
        }
        if (viewModel.shouldPromptMasterActivation()) {
            ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                this, REQ_INACTIVE_SAVE_GUARD, TAG_INACTIVE_SAVE_GUARD, R.string.shield_name_word, isRemote
            )
            return
        }
        lockCoordinator.interceptSave()
    }

    private fun handleRemoveWordRequested(word: String) {
        val removedIndex = viewModel.uiState.value.config.blockedWords.indexOf(word).coerceAtLeast(0)
        if (lockCoordinator.tryInterceptWordRemoval(word)) return
        viewModel.removeWord(word)
        HisnFeedback.show(
            binding.root, R.string.word_shield_word_removed_undo, HisnFeedback.Severity.INFO,
            actionTextRes = R.string.word_shield_undo_action,
            onAction = {
                viewModel.restoreWord(word, removedIndex)
                lockCoordinator.onWordsAdded()
            }
        )
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderUi(it) } }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is WordShieldSettingsEvent.SaveSucceeded -> handleSaveSucceeded(event)
                            is WordShieldSettingsEvent.SaveFailed -> handleSaveFailed()
                            is WordShieldSettingsEvent.MissingRemoteHandoff -> handleMissingRemoteHandoff()
                            is WordShieldSettingsEvent.LegacyWordsPruned -> HisnFeedback.show(
                                binding.root, getString(R.string.word_shield_legacy_words_pruned_notice, event.count), HisnFeedback.Severity.INFO
                            )
                        }
                    }
                }
            }
        }
    }

    private fun renderUi(state: WordShieldSettingsUiState) {
        isBindingUi = true
        try {
            if (binding.swWordShieldMaster.isChecked != state.config.isEnabled) {
                binding.swWordShieldMaster.isChecked = state.config.isEnabled
            }
            val showBanner = shouldShowEngineStatusBanner(
                state.isRemote, state.runtimeStatus, state.config,
                state.wardHasAccessibilityService, state.wardCanWriteSecureSettings
            )
            binding.cardWordShieldEngineStatus.isVisible = showBanner
            binding.cardWordShieldEngineStatus.isClickable = !state.isRemote
            binding.cardWordShieldEngineStatus.isFocusable = !state.isRemote
            if (showBanner) {
                binding.tvWordShieldEngineStatus.setText(
                    if (state.isRemote) R.string.guardian_alert_a11y_pending_title else R.string.shield_status_saved_pending_a11y
                )
            }
            scopeViewBinder.render(state); wordsViewBinder.render(state); reactionViewBinder.render(state)
            lockCoordinator.onRender(state)
            binding.cardBottomBarWordShield.isVisible = !state.isMissingRemoteHandoff && (state.hasUnsavedChanges || state.hasPendingWordInput)
            backPressedCallback.isEnabled = !state.isMissingRemoteHandoff && (state.hasUnsavedChanges || state.hasPendingWordInput)
            updateSaveButtonEnabled(state)
        } finally {
            isBindingUi = false
        }
    }

    private fun updateSaveButtonEnabled(state: WordShieldSettingsUiState) {
        val hasError = ::reactionViewBinder.isInitialized && reactionViewBinder.hasValidationError()
        binding.btnSaveWordShield.isEnabled = !state.isLoading && !state.isMissingRemoteHandoff &&
            (state.hasUnsavedChanges || state.hasPendingWordInput) && !hasError
    }

    private fun handleSaveSucceeded(event: WordShieldSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        val autoAdded = pendingAutoAddedOnSave
        val autoAddedCount = pendingAutoAddedCount
        val autoSkippedCount = pendingAutoSkippedCount
        resetPendingAutoAdd()
        event.updatedPolicy?.let { updated ->
            setResult(Activity.RESULT_OK, Intent().apply { RemotePolicyHandoffCache.writeToIntent(this, updated, EXTRA_POLICY_JSON) })
        }
        val latestState = viewModel.uiState.value
        val hasInFlightEdits = latestState.hasUnsavedChanges || latestState.hasPendingWordInput
        if (hasInFlightEdits && event.savedConfig != null) {
            lockCoordinator.clearSatisfiedDraftAuth(event.savedConfig, latestState.config)
        } else {
            lockCoordinator.clearDraftAuth()
        }
        val needsManualA11y = !event.isRemote && event.reconcileResult is AccessibilityReconcileResult.NeedsManualActivation
        val bankingPromptShown = !hasInFlightEdits && !event.isRemote &&
            event.reconcileResult is AccessibilityReconcileResult.EnabledSilently &&
            BankingShortcutPromptHelper.maybePrompt(this, finishHostOnDismiss = true) { if (!isFinishing && !isDestroyed) finish() }
        val willStayOpen = hasInFlightEdits || needsManualA11y || bankingPromptShown
        val messageText = when {
            autoAdded && autoSkippedCount > 0 ->
                getString(R.string.word_shield_pending_input_mixed_saved_hint, autoAddedCount, autoSkippedCount)
            autoAdded -> getString(R.string.word_shield_pending_input_unsaved_hint)
            else -> getString(R.string.word_shield_saved_toast)
        }
        when {
            event.savedWhileDisabled && autoAdded ->
                ShieldSaveActivationGuard.showLongToast(this, messageText)
            event.savedWhileDisabled ->
                ShieldSaveActivationGuard.showSavedWhileDisabledToast(this, R.string.shield_name_word, event.isRemote)
            willStayOpen ->
                HisnFeedback.show(binding.root, messageText, HisnFeedback.Severity.SUCCESS)
            autoAdded ->
                ShieldSaveActivationGuard.showLongToast(this, messageText)
            else ->
                ShieldSaveActivationGuard.showShortToast(this, R.string.word_shield_saved_toast)
        }
        if (needsManualA11y) {
            awaitingA11yReturn = true
            AccessibilityOnboardingBottomSheet.showIfNotShowing(supportFragmentManager, AccessibilityOnboardingBottomSheet.REASON_WORD_SHIELD)
        }
        if (hasInFlightEdits) {
            updateSaveButtonEnabled(latestState)
            return
        }
        if (event.isRemote) { finish(); return }
        if (!needsManualA11y && !bankingPromptShown) finish()
    }

    private fun handleSaveFailed() {
        resetPendingAutoAdd()
        if (isFinishing || isDestroyed) return
        updateSaveButtonEnabled(viewModel.uiState.value)
        val offline = isRemote && (!NetworkConnectivityMonitor.isOnlineNow(this) || policyRepository.lastRemotePushFailureWasOffline)
        HisnFeedback.show(binding.root, if (offline) R.string.toast_remote_save_offline_draft_kept else R.string.word_shield_save_failed_toast, if (offline) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR)
    }

    private fun handleMissingRemoteHandoff() {
        resetPendingAutoAdd()
        if (isFinishing || isDestroyed) return
        updateSaveButtonEnabled(viewModel.uiState.value)
        HisnFeedback.show(binding.root, R.string.word_shield_save_failed_toast, HisnFeedback.Severity.ERROR)
    }

    private fun resetPendingAutoAdd() {
        pendingAutoAddedOnSave = false
        pendingAutoAddedCount = 0
        pendingAutoSkippedCount = 0
    }

    private fun openAppPicker() {
        val state = viewModel.uiState.value
        val isExclusionMode = state.config.scopeMode == WordShieldScopeMode.ALL_APPS
        if (isExclusionMode) {
            showAppPickerSheet(state, state.config.excludedPackages.toSet())
        } else {
            viewModel.resolveEffectiveSelectedPackagesAsync { selected ->
                if (!isFinishing && !isDestroyed) {
                    showAppPickerSheet(viewModel.uiState.value, selected)
                }
            }
        }
    }

    private fun showAppPickerSheet(state: WordShieldSettingsUiState, initialSelected: Set<String>) {
        val isExclusionMode = state.config.scopeMode == WordShieldScopeMode.ALL_APPS
        supportFragmentManager.showSafely(WordShieldAppPickerBottomSheet.TAG) {
            WordShieldAppPickerBottomSheet.newInstance(
                isRemote, state.wardId.orEmpty(), initialSelected,
                state.config.targetPackages.toSet(), state.config.excludedPackages.toSet(), isExclusionMode
            )
        }
    }

    private fun handleBackPress() {
        if (viewModel.uiState.value.hasUnsavedChanges || viewModel.uiState.value.hasPendingWordInput) {
            supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
                ConfirmActionDialogFragment.newInstance(requestKey = REQ_DISCARD_CHANGES, titleRes = R.string.dialog_unsaved_changes_title, messageRes = R.string.dialog_unsaved_changes_msg, positiveRes = R.string.btn_discard_changes, negativeRes = R.string.btn_keep_editing)
            }
        } else {
            backPressedCallback.isEnabled = false; finish()
        }
    }

    private fun ensureLocalAccessPermitted(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WORD_SHIELD)
        if (result == LocalAccessResult.ALLOWED) return true
        SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
        return false
    }

    private fun readCurrentPolicyOrNull() = runCatching { policyRepository.getCurrentPolicy() }
        .onFailure { Timber.tag(TAG).e(it, "Failed reading current policy") }.getOrNull()

    private fun applyWindowInsets() {
        val root = binding.layoutRootWordShieldSettings
        val (baseL, baseT, baseR, baseB) = listOf(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(baseL + insets.left, baseT + insets.top, baseR + insets.right, baseB + insets.bottom)
            windowInsets
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isRemote && !ensureLocalAccessPermitted()) { finish(); return }
        if (::lockCoordinator.isInitialized) lockCoordinator.refreshOnResume()
        viewModel.refreshEngineStatus()
        if (awaitingA11yReturn && viewModel.uiState.value.isAccessibilityActive) {
            awaitingA11yReturn = false
            HisnFeedback.show(binding.root, R.string.a11y_onboarding_enabled_success_toast, HisnFeedback.Severity.SUCCESS)
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockCoordinator.isInitialized) lockCoordinator.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AWAITING_A11Y_RETURN, awaitingA11yReturn)
        outState.putBoolean(KEY_PENDING_AUTO_ADDED_ON_SAVE, pendingAutoAddedOnSave)
        outState.putInt(KEY_PENDING_AUTO_ADDED_COUNT, pendingAutoAddedCount)
        outState.putInt(KEY_PENDING_AUTO_SKIPPED_COUNT, pendingAutoSkippedCount)
        if (::reactionViewBinder.isInitialized) {
            outState.putBoolean(KEY_CUSTOM_FREEZE_SELECTED, reactionViewBinder.isCustomFreezeSelected)
            outState.putString(KEY_CUSTOM_FREEZE_DRAFT_TEXT, reactionViewBinder.currentCustomFreezeTextOrNull())
        }
    }

    override fun onDestroy() {
        if (::scopeViewBinder.isInitialized) scopeViewBinder.cancelIconLoads()
        if (::wordsViewBinder.isInitialized) wordsViewBinder.cancelAnimations()
        if (::reactionViewBinder.isInitialized) reactionViewBinder.cancelAnimations()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WordShieldSettings"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_PENDING_AUTO_ADDED_ON_SAVE = "key_pending_auto_added_on_save"
        private const val KEY_PENDING_AUTO_ADDED_COUNT = "key_pending_auto_added_count"
        private const val KEY_PENDING_AUTO_SKIPPED_COUNT = "key_pending_auto_skipped_count"
        private const val KEY_CUSTOM_FREEZE_SELECTED = "key_custom_freeze_selected"
        private const val KEY_CUSTOM_FREEZE_DRAFT_TEXT = "key_custom_freeze_draft_text"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_word_shield_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_word_shield_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_word_shield_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_word_shield_discard_changes"

        internal enum class FreezeDurationPreset(val minutes: Int?) { M5(5), M15(15), M30(30), H1(60), CUSTOM(null) }
        internal fun resolveFreezeDurationPreset(minutes: Int): FreezeDurationPreset = when (minutes) {
            5 -> FreezeDurationPreset.M5; 15 -> FreezeDurationPreset.M15; 30 -> FreezeDurationPreset.M30; 60 -> FreezeDurationPreset.H1; else -> FreezeDurationPreset.CUSTOM
        }
        internal fun shouldShowHighImpactCaution(reaction: WordShieldReaction, freezeDurationMinutes: Int): Boolean =
            reaction == WordShieldReaction.APPLY_FORTRESS || (reaction == WordShieldReaction.EXIT_AND_FREEZE && freezeDurationMinutes > 120)
        internal fun shouldShowEngineStatusBanner(
            isRemote: Boolean, runtimeStatus: ShieldRuntimeStatus, config: WordShieldConfig,
            wardHasAccessibilityService: Boolean?, wardCanWriteSecureSettings: Boolean?
        ): Boolean = if (isRemote) {
            config.isEffectivelyActive() && wardHasAccessibilityService != true && wardCanWriteSecureSettings != true
        } else {
            runtimeStatus == ShieldRuntimeStatus.SAVED_PENDING_PERMISSION
        }
        internal fun normalizedWordSet(words: List<String>): Set<String> =
            words.map { WordShieldConfig.canonicalWordKey(it) }.filter { it.length >= WordShieldConfig.MIN_NORMALIZED_WORD_LENGTH }.toSet()
    }
}
