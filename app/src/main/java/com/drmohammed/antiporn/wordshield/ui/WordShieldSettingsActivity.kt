package com.drmohammed.antiporn.wordshield.ui

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.fortress.model.FortressProfile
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
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldReaction
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.Locale

/**
 * Minimalist 3-card settings Activity for Word Shield.
 * Supports both local Self-Control and remote Guardian Control modes.
 */
class WordShieldSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWordShieldSettingsBinding
    private val viewModel: WordShieldSettingsViewModel by viewModel()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper
    private lateinit var wordAdapter: WordChipAdapter
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    private var isRemote = false
    private val authorizedInDraft = mutableSetOf<String>()
    private var authorizedWordsSnapshot: Set<String>? = null
    private var isBindingUi = false
    private var awaitingA11yReturn = false
    private var isCustomFreezeSelected = false
    private var lastFortressIds: List<String> = emptyList()
    private val a11yActivationUiHelper = AccessibilityActivationUiHelper()

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            handleBackPress()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        awaitingA11yReturn = savedInstanceState?.getBoolean(KEY_AWAITING_A11Y_RETURN, false) ?: false
        isCustomFreezeSelected = savedInstanceState?.getBoolean(KEY_CUSTOM_FREEZE_SELECTED, false) ?: false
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
            savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_WORDS_SNAPSHOT)?.let {
                authorizedWordsSnapshot = it.toSet()
            }
            optionLockHelper.observeLockStoreUpdates()
            optionLockHelper.registerSaveChainHandler(
                REQ_UNLOCK_WS_SAVE,
                SelfControlSection.WORD_SHIELD
            ) {
                binding.btnSaveWordShieldSettings.isEnabled = false
                viewModel.saveSettings()
            }
            optionLockHelper.registerSingleUnlockHandler(
                REQ_UNLOCK_WS_MASTER,
                LockTargetIds.WS_MASTER
            ) {
                authorizedInDraft += LockTargetIds.WS_MASTER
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
                authorizedInDraft.remove(LockTargetIds.WS_MASTER)
                viewModel.setMasterEnabled(true)
                saveSettingsWithLockCheck()
            },
            onSaveWithoutEnabling = {
                saveSettingsWithLockCheck()
            },
            onCancelled = {
                binding.btnSaveWordShieldSettings.isEnabled = !viewModel.uiState.value.isLoading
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
        val state = viewModel.uiState.value
        if (awaitingA11yReturn && state.isAccessibilityActive) {
            awaitingA11yReturn = false
            HisnFeedback.show(binding.root, R.string.a11y_onboarding_enabled_success_toast, HisnFeedback.Severity.SUCCESS)
            BankingShortcutPromptHelper.maybePrompt(this) {}
        }
    }

    private fun ensureLocalAccessPermitted(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WORD_SHIELD)
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun applyWindowInsets() {
        val rootView = binding.layoutRootWordShieldSettings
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
            binding.toolbar.title = getString(R.string.word_shield_guardian_card_title)
        }
        binding.toolbar.setNavigationOnClickListener { handleBackPress() }
    }

    private fun handleBackPress() {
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
            backPressedCallback.isEnabled = false
            finish()
        }
    }

    private fun setupSelfControlOptionLocks() {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            binding.pillLockWsMaster to LockTargetIds.WS_MASTER,
            binding.pillLockWsWords to LockTargetIds.WS_WORDS,
            binding.pillLockWsReaction to LockTargetIds.WS_REACTION,
            binding.pillLockWsScope to LockTargetIds.WS_SCOPE
        )
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_WORD_SHIELD,
                pageTitle = getString(R.string.lock_target_page_word_shield)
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
            pageTargetId = LockTargetIds.PAGE_WORD_SHIELD,
            pageTitle = getString(R.string.lock_target_page_word_shield),
            section = SelfControlSection.WORD_SHIELD
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(this, targetId),
                section = SelfControlSection.WORD_SHIELD,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
    }

    private fun saveSettingsWithLockCheck() {
        if (isRemote) {
            binding.btnSaveWordShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        val initial = viewModel.getInitialConfig()
        val current = viewModel.uiState.value.config.normalized()
        val weakened = if (initial != null) {
            PolicyWeakeningDiffEvaluator.evaluateWordShield(initial, current).toMutableSet()
        } else {
            mutableSetOf()
        }
        weakened.removeAll(authorizedInDraft)
        val currentNormalizedWords = normalizedWordSet(current.blockedWords)
        val wordsSnapshot = authorizedWordsSnapshot
        if (LockTargetIds.WS_WORDS in weakened &&
            wordsSnapshot != null &&
            currentNormalizedWords.containsAll(wordsSnapshot)
        ) {
            weakened.remove(LockTargetIds.WS_WORDS)
        }
        if (weakened.isEmpty()) {
            binding.btnSaveWordShieldSettings.isEnabled = false
            viewModel.saveSettings()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.WORD_SHIELD,
            requestKey = REQ_UNLOCK_WS_SAVE
        ) {
            binding.btnSaveWordShieldSettings.isEnabled = false
            viewModel.saveSettings()
        }
    }

    private fun normalizedWordSet(words: List<String>): Set<String> =
        words.mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf { w -> w.isNotEmpty() } }.toSet()

    private fun setupRecyclerView() {
        wordAdapter = WordChipAdapter { word ->
            val initial = viewModel.getInitialConfig()
            val normWord = word.trim().lowercase(Locale.ROOT)
            val isInitialWord = initial?.blockedWords?.any { it.trim().lowercase(Locale.ROOT) == normWord } == true
            val candidateWords = normalizedWordSet(viewModel.uiState.value.config.blockedWords) - normWord
            val wordsSnapshot = authorizedWordsSnapshot
            val coveredBySnapshot = wordsSnapshot != null &&
                candidateWords.containsAll(wordsSnapshot)
            val currentPolicy = readCurrentPolicyOrNull()
            if (!isRemote &&
                isInitialWord &&
                !coveredBySnapshot &&
                lockStore.isTargetEffectivelyLocked(LockTargetIds.WS_WORDS, currentPolicy)
            ) {
                optionLockHelper.interceptWeakeningAction(
                    targetId = LockTargetIds.WS_WORDS,
                    section = SelfControlSection.WORD_SHIELD,
                    requestKey = "req_ws_remove_word_${normWord.hashCode()}"
                ) {
                    viewModel.removeWord(word)
                    authorizedWordsSnapshot = normalizedWordSet(viewModel.uiState.value.config.blockedWords)
                }
            } else {
                viewModel.removeWord(word)
            }
        }
        binding.rvBlockedWords.layoutManager = LinearLayoutManager(this)
        binding.rvBlockedWords.adapter = wordAdapter
    }

    private fun setupListeners() {
        binding.swWordShieldMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val currentPolicy = readCurrentPolicyOrNull()
            if (!isChecked &&
                !isRemote &&
                LockTargetIds.WS_MASTER !in authorizedInDraft &&
                lockStore.isTargetEffectivelyLocked(LockTargetIds.WS_MASTER, currentPolicy)
            ) {
                isBindingUi = true
                try {
                    binding.swWordShieldMaster.isChecked = true
                } finally {
                    isBindingUi = false
                }
                optionLockHelper.interceptWeakeningAction(
                    targetId = LockTargetIds.WS_MASTER,
                    section = SelfControlSection.WORD_SHIELD,
                    requestKey = REQ_UNLOCK_WS_MASTER
                ) {
                    authorizedInDraft += LockTargetIds.WS_MASTER
                    viewModel.setMasterEnabled(false)
                }
            } else {
                if (isChecked) authorizedInDraft.remove(LockTargetIds.WS_MASTER)
                viewModel.setMasterEnabled(isChecked)
            }
        }

        binding.cardWordShieldEngineStatus.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isRemote) return@setOnClickListener
            if (state.isAccessibilityActive) {
                HisnFeedback.show(binding.root, R.string.word_shield_engine_status_active_toast, HisnFeedback.Severity.SUCCESS)
            } else {
                a11yActivationUiHelper.requestActivationOrShowSheet(
                    activity = this,
                    reason = AccessibilityOnboardingBottomSheet.REASON_WORD_SHIELD,
                    source = "word_shield_engine_card",
                    onRefreshStatus = { viewModel.refreshEngineStatus() },
                    onSheetShown = { awaitingA11yReturn = true }
                )
            }
        }

        binding.btnToggleWordsVisibility.setOnClickListener {
            viewModel.toggleWordsVisibility()
        }

        binding.btnAddWord.setOnClickListener { submitPendingWords() }

        binding.etAddWord.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitPendingWords()
                true
            } else {
                false
            }
        }

        binding.rgWordShieldReaction.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val reaction = when (checkedId) {
                R.id.rbReactionEraseOnly -> WordShieldReaction.ERASE_ONLY
                R.id.rbReactionExitOnly -> WordShieldReaction.EXIT_ONLY
                R.id.rbReactionApplyFortress -> WordShieldReaction.APPLY_FORTRESS
                else -> WordShieldReaction.EXIT_AND_FREEZE
            }
            viewModel.setReaction(reaction)
        }

        binding.cgWordShieldFreezePresets.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipWsFreeze5m -> FreezeDurationPreset.M5
                R.id.chipWsFreeze15m -> FreezeDurationPreset.M15
                R.id.chipWsFreeze30m -> FreezeDurationPreset.M30
                R.id.chipWsFreeze1h -> FreezeDurationPreset.H1
                R.id.chipWsFreezeCustom -> FreezeDurationPreset.CUSTOM
                else -> return@setOnCheckedStateChangeListener
            }
            if (preset == FreezeDurationPreset.CUSTOM) {
                isCustomFreezeSelected = true
                binding.tilFreezeDuration.visibility = View.VISIBLE
            } else {
                isCustomFreezeSelected = false
                binding.etFreezeDuration.clearFocus()
                binding.tilFreezeDuration.visibility = View.GONE
                binding.tilFreezeDuration.error = null
                preset.minutes?.let {
                    binding.etFreezeDuration.setText(it.toString())
                    viewModel.setFreezeDurationMinutes(it)
                }
                updateSaveButtonEnabled(viewModel.uiState.value)
            }
        }

        binding.etFreezeDuration.doAfterTextChanged { text ->
            if (isBindingUi) return@doAfterTextChanged
            val parsed = text?.toString()?.trim()?.toIntOrNull()
            if (parsed != null && parsed in WordShieldConfig.MIN_FREEZE_MINUTES..WordShieldConfig.MAX_FREEZE_MINUTES) {
                binding.tilFreezeDuration.error = null
                viewModel.setFreezeDurationMinutes(parsed)
            } else {
                binding.tilFreezeDuration.error = getString(R.string.word_shield_freeze_range_error)
            }
            updateSaveButtonEnabled(viewModel.uiState.value)
        }

        binding.actvTargetFortress.setOnItemClickListener { _, _, position, _ ->
            if (isBindingUi) return@setOnItemClickListener
            val fortresses = viewModel.uiState.value.availableFortresses
            val selected = fortresses.getOrNull(position) ?: return@setOnItemClickListener
            viewModel.setTargetFortressId(selected.id)
        }

        binding.rgWordShieldScope.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val mode = if (checkedId == R.id.rbScopeAllApps) {
                WordShieldScopeMode.ALL_APPS
            } else {
                WordShieldScopeMode.SMART_AUTO
            }
            viewModel.setScopeMode(mode)
        }

        supportFragmentManager.setFragmentResultListener(WordShieldAppPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val selected = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_TARGETS)?.toSet()
            val visible = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_VISIBLE_PACKAGES)?.toSet()
            val resolvedBrowsers = bundle.getStringArrayList(WordShieldAppPickerBottomSheet.RESULT_RESOLVED_BROWSERS)?.toSet()
            if (selected != null) viewModel.updateSelectedApps(selected, visible, resolvedBrowsers)
        }

        binding.btnSelectWordShieldApps.setOnClickListener {
            val state = viewModel.uiState.value
            supportFragmentManager.showSafely(WordShieldAppPickerBottomSheet.TAG) {
                WordShieldAppPickerBottomSheet.newInstance(
                    isRemote = state.isRemote,
                    wardId = state.wardId.orEmpty(),
                    initialSelectedPackages = viewModel.getEffectiveSelectedPackages(),
                    targetPackages = state.config.targetPackages.toSet(),
                    excludedPackages = state.config.excludedPackages.toSet()
                )
            }
        }

        binding.btnSaveWordShieldSettings.setOnClickListener {
            if (!isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this)) {
                return@setOnClickListener
            }
            if (!validateAndCommitInputs()) return@setOnClickListener
            if (viewModel.shouldPromptMasterActivation()) {
                ShieldSaveActivationGuard.showInactiveShieldSaveDialog(
                    activity = this,
                    requestKey = REQ_INACTIVE_SAVE_GUARD,
                    dialogTag = TAG_INACTIVE_SAVE_GUARD,
                    shieldNameRes = R.string.shield_name_word,
                    isRemote = viewModel.uiState.value.isRemote
                )
                return@setOnClickListener
            }
            saveSettingsWithLockCheck()
        }
    }

    private fun submitPendingWords() {
        val raw = binding.etAddWord.text?.toString().orEmpty()
        if (raw.isBlank()) return
        viewModel.addWords(raw)
        val initialWords = viewModel.getInitialConfig()?.blockedWords?.let(::normalizedWordSet).orEmpty()
        val currentWords = normalizedWordSet(viewModel.uiState.value.config.blockedWords)
        if (initialWords.isEmpty() || currentWords.containsAll(initialWords)) {
            authorizedWordsSnapshot = null
        }
        binding.etAddWord.setText("")
    }

    private fun validateAndCommitInputs(): Boolean {
        submitPendingWords()
        val state = viewModel.uiState.value
        val isCustomActive = isCustomFreezeSelected ||
            resolveFreezeDurationPreset(state.config.freezeDurationMinutes) == FreezeDurationPreset.CUSTOM
        if (state.config.reaction == WordShieldReaction.EXIT_AND_FREEZE && isCustomActive) {
            val rawMinutes = binding.etFreezeDuration.text?.toString()?.trim()?.toIntOrNull()
            if (rawMinutes == null ||
                rawMinutes !in WordShieldConfig.MIN_FREEZE_MINUTES..WordShieldConfig.MAX_FREEZE_MINUTES
            ) {
                binding.tilFreezeDuration.error = getString(R.string.word_shield_freeze_range_error)
                updateSaveButtonEnabled(state)
                return false
            }
            binding.tilFreezeDuration.error = null
            viewModel.setFreezeDurationMinutes(rawMinutes)
        }
        return true
    }

    private fun updateSaveButtonEnabled(state: WordShieldSettingsUiState) {
        val hasValidationError = binding.tilFreezeDuration.isVisible && binding.tilFreezeDuration.error != null
        binding.btnSaveWordShieldSettings.isEnabled = !state.isLoading && state.hasUnsavedChanges && !hasValidationError
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { renderUi(it) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is WordShieldSettingsEvent.SaveSucceeded -> handleSaveSucceeded(event)
                            is WordShieldSettingsEvent.SaveFailed -> {
                                if (!isFinishing && !isDestroyed) {
                                    binding.btnSaveWordShieldSettings.isEnabled = true
                                    val isOfflineFail = isRemote && (
                                        !NetworkConnectivityMonitor.isOnlineNow(this@WordShieldSettingsActivity) ||
                                            PolicyRepository.getInstance(this@WordShieldSettingsActivity).lastRemotePushFailureWasOffline
                                        )
                                    HisnFeedback.show(
                                        binding.root,
                                        if (isOfflineFail) R.string.toast_remote_save_offline_draft_kept
                                        else R.string.word_shield_save_failed_toast,
                                        if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleSaveSucceeded(event: WordShieldSettingsEvent.SaveSucceeded) {
        if (isFinishing || isDestroyed) return
        authorizedInDraft.clear()
        authorizedWordsSnapshot = null
        event.updatedPolicy?.let { updated ->
            val resultIntent = Intent().apply {
                RemotePolicyHandoffCache.writeToIntent(this, updated, EXTRA_POLICY_JSON)
            }
            setResult(Activity.RESULT_OK, resultIntent)
        }
        val willStayOpen = !event.isRemote &&
            event.reconcileResult is AccessibilityReconcileResult.NeedsManualActivation
        if (event.savedWhileDisabled) {
            ShieldSaveActivationGuard.showSavedWhileDisabledToast(
                context = this,
                shieldNameRes = R.string.shield_name_word,
                isRemote = event.isRemote
            )
        } else if (willStayOpen) {
            HisnFeedback.show(binding.root, R.string.word_shield_saved_toast, HisnFeedback.Severity.SUCCESS)
        } else {
            Toast.makeText(applicationContext, getString(R.string.word_shield_saved_toast), Toast.LENGTH_SHORT).show()
        }

        if (event.isRemote) {
            finish()
            return
        }

        when (event.reconcileResult) {
            is AccessibilityReconcileResult.NeedsManualActivation -> {
                binding.btnSaveWordShieldSettings.isEnabled = true
                awaitingA11yReturn = true
                AccessibilityOnboardingBottomSheet.showIfNotShowing(
                    fragmentManager = supportFragmentManager,
                    reason = AccessibilityOnboardingBottomSheet.REASON_WORD_SHIELD
                )
            }
            is AccessibilityReconcileResult.EnabledSilently -> {
                val shown = BankingShortcutPromptHelper.maybePrompt(this, finishHostOnDismiss = true) {
                    if (!isFinishing && !isDestroyed) finish()
                }
                if (!shown) finish()
            }
            else -> finish()
        }
    }

    private fun renderUi(state: WordShieldSettingsUiState) {
        isBindingUi = true
        try {
            val config = state.config
            if (binding.swWordShieldMaster.isChecked != config.isEnabled) {
                binding.swWordShieldMaster.isChecked = config.isEnabled
            }

            renderEngineStatus(state)
            renderRemoteWarning(state)
            renderWordsCard(config.blockedWords, state.areWordsVisible)
            renderReactionCard(config, state.availableFortresses)
            renderScopeCard(config)
            if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
                lastRenderedGuardianLocks = state.guardianLockedTargets
                guardianOptionLockHelper.refreshAllAttachedPills()
            }

            binding.cardBottomBarWordShield.isVisible = state.hasUnsavedChanges
            updateSaveButtonEnabled(state)
        } finally {
            isBindingUi = false
        }
    }

    private fun renderWordsCard(words: List<String>, areWordsVisible: Boolean) {
        binding.tvWordCount.text = getString(R.string.word_shield_words_count, words.size)
        binding.btnToggleWordsVisibility.setImageResource(
            if (areWordsVisible) R.drawable.ic_visibility else R.drawable.ic_visibility_off
        )
        val isEmpty = words.isEmpty()
        binding.tvEmptyWords.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvBlockedWords.visibility = if (isEmpty) View.GONE else View.VISIBLE
        wordAdapter.submitWords(words, areWordsVisible)
    }

    private fun renderReactionCard(config: WordShieldConfig, fortresses: List<FortressProfile>) {
        val targetRadioId = when (config.reaction) {
            WordShieldReaction.ERASE_ONLY -> R.id.rbReactionEraseOnly
            WordShieldReaction.EXIT_ONLY -> R.id.rbReactionExitOnly
            WordShieldReaction.EXIT_AND_FREEZE -> R.id.rbReactionExitAndFreeze
            WordShieldReaction.APPLY_FORTRESS -> R.id.rbReactionApplyFortress
        }
        if (binding.rgWordShieldReaction.checkedRadioButtonId != targetRadioId) {
            binding.rgWordShieldReaction.check(targetRadioId)
        }

        val showFreeze = config.reaction == WordShieldReaction.EXIT_AND_FREEZE
        binding.cgWordShieldFreezePresets.visibility = if (showFreeze) View.VISIBLE else View.GONE
        val preset = resolveFreezeDurationPreset(config.freezeDurationMinutes)
        val effectiveCustom = isCustomFreezeSelected || preset == FreezeDurationPreset.CUSTOM
        val targetChipId = when {
            effectiveCustom -> R.id.chipWsFreezeCustom
            preset == FreezeDurationPreset.M5 -> R.id.chipWsFreeze5m
            preset == FreezeDurationPreset.M15 -> R.id.chipWsFreeze15m
            preset == FreezeDurationPreset.M30 -> R.id.chipWsFreeze30m
            preset == FreezeDurationPreset.H1 -> R.id.chipWsFreeze1h
            else -> R.id.chipWsFreezeCustom
        }
        if (binding.cgWordShieldFreezePresets.checkedChipId != targetChipId) {
            binding.cgWordShieldFreezePresets.check(targetChipId)
        }
        binding.tilFreezeDuration.visibility = if (showFreeze && effectiveCustom) View.VISIBLE else View.GONE
        val desiredMinutes = config.freezeDurationMinutes.toString()
        if (binding.etFreezeDuration.text?.toString() != desiredMinutes && !binding.etFreezeDuration.hasFocus()) {
            binding.etFreezeDuration.setText(desiredMinutes)
        }

        val showFortress = config.reaction == WordShieldReaction.APPLY_FORTRESS
        binding.tilTargetFortress.visibility = if (showFortress) View.VISIBLE else View.GONE
        binding.tvWordShieldHighImpactCaution.visibility = if (
            shouldShowHighImpactCaution(config.reaction, config.freezeDurationMinutes)
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }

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

    private fun renderScopeCard(config: WordShieldConfig) {
        val targetId = if (config.scopeMode == WordShieldScopeMode.ALL_APPS) {
            R.id.rbScopeAllApps
        } else {
            R.id.rbScopeSmartAuto
        }
        if (binding.rgWordShieldScope.checkedRadioButtonId != targetId) {
            binding.rgWordShieldScope.check(targetId)
        }
        val isSmart = config.scopeMode == WordShieldScopeMode.SMART_AUTO
        binding.layoutWordShieldAppSelector.visibility = if (isSmart) View.VISIBLE else View.GONE
        if (isSmart) {
            val count = viewModel.getEffectiveSelectedPackages().size
            binding.tvWordShieldScopeSummary.text = getString(R.string.word_shield_scope_summary_count, count)
        }
    }

    private fun resolveFortressLabel(profile: FortressProfile): String {
        return if (profile.isEmergency || profile.id == FortressProfile.EMERGENCY_FORTRESS_ID) {
            getString(R.string.word_shield_fortress_emergency_label)
        } else {
            profile.name.ifBlank { profile.id }
        }
    }

    private fun renderEngineStatus(state: WordShieldSettingsUiState) {
        val greenColor = ContextCompat.getColor(this, R.color.status_green)
        val greenBg = ContextCompat.getColor(this, R.color.status_green_bg)
        val amberColor = ContextCompat.getColor(this, R.color.status_orange)
        val amberBg = ContextCompat.getColor(this, R.color.status_orange_bg)
        val onSecondary = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOnSecondaryContainer
        )
        val secondaryBg = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorSecondaryContainer
        )

        if (state.isRemote) {
            when {
                state.wardHasAccessibilityService == true ->
                    applyEngineStatusStyle(R.string.word_shield_engine_status_remote_active, greenColor, greenBg)
                state.wardCanWriteSecureSettings == true ->
                    applyEngineStatusStyle(R.string.word_shield_engine_status_remote_auto_ready, onSecondary, secondaryBg)
                else ->
                    applyEngineStatusStyle(R.string.word_shield_engine_status_remote_needs_manual, amberColor, amberBg)
            }
        } else {
            val runtimeStatus = com.drmohammed.antiporn.accessibility.control.resolveAccessibilityShieldStatus(
                isEnabledInPolicy = state.config.isEnabled,
                hasRules = state.config.blockedWords.any { it.isNotBlank() },
                isServiceBoundNow = state.isServiceBoundNow,
                isEnabledInSystemSettings = state.isEnabledInSystemSettings,
                isStandbyHealthy = state.isStandbyHealthy,
                canWriteSecureSettings = state.canWriteSecureSettings
            )
            when (runtimeStatus) {
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.ACTIVE ->
                    applyEngineStatusStyle(R.string.shield_status_running_now, greenColor, greenBg)
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.READY_ON_DEMAND ->
                    applyEngineStatusStyle(R.string.shield_status_ready_on_demand, onSecondary, secondaryBg)
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.SAVED_PENDING_PERMISSION ->
                    applyEngineStatusStyle(R.string.shield_status_saved_pending_a11y, amberColor, amberBg)
                com.drmohammed.antiporn.accessibility.control.ShieldRuntimeStatus.OFF -> {
                    val neutralTint = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    val neutralBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
                    applyEngineStatusStyle(R.string.shield_status_off, neutralTint, neutralBg)
                }
            }
        }
    }

    private fun applyEngineStatusStyle(textRes: Int, tintColor: Int, bgColor: Int) {
        binding.tvWordShieldEngineStatus.setText(textRes)
        binding.tvWordShieldEngineStatus.setTextColor(tintColor)
        binding.ivWordShieldEngineStatus.imageTintList = ColorStateList.valueOf(tintColor)
        binding.cardWordShieldEngineStatus.setCardBackgroundColor(bgColor)
        binding.cardWordShieldEngineStatus.strokeColor = tintColor
    }

    private fun renderRemoteWarning(state: WordShieldSettingsUiState) {
        val shouldWarn = state.isRemote &&
            state.config.isEnabled &&
            state.wardHasAccessibilityService == false &&
            state.wardCanWriteSecureSettings == false
        binding.cardWordShieldRemoteWarning.visibility = if (shouldWarn) View.VISIBLE else View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::optionLockHelper.isInitialized && !isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
            authorizedWordsSnapshot?.let { snapshot ->
                outState.putStringArrayList(KEY_AUTHORIZED_WORDS_SNAPSHOT, ArrayList(snapshot))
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
        private const val TAG = "WordShieldSettings"
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        private const val KEY_AWAITING_A11Y_RETURN = "key_awaiting_a11y_return"
        private const val KEY_CUSTOM_FREEZE_SELECTED = "key_custom_freeze_selected"
        private const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_ws_authorized_in_draft"
        private const val KEY_AUTHORIZED_WORDS_SNAPSHOT = "key_ws_authorized_words_snapshot"
        private const val REQ_INACTIVE_SAVE_GUARD = "req_word_shield_inactive_save_guard"
        private const val TAG_INACTIVE_SAVE_GUARD = "tag_word_shield_inactive_save_guard"
        private const val REQ_DISCARD_CHANGES = "req_word_shield_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_word_shield_discard_changes"
        private const val REQ_UNLOCK_WS_MASTER = "req_ws_unlock_master"
        private const val REQ_UNLOCK_WS_SAVE = "req_ws_unlock_save"

        internal enum class FreezeDurationPreset(val minutes: Int?) {
            M5(5),
            M15(15),
            M30(30),
            H1(60),
            CUSTOM(null)
        }

        internal fun resolveFreezeDurationPreset(minutes: Int): FreezeDurationPreset = when (minutes) {
            5 -> FreezeDurationPreset.M5
            15 -> FreezeDurationPreset.M15
            30 -> FreezeDurationPreset.M30
            60 -> FreezeDurationPreset.H1
            else -> FreezeDurationPreset.CUSTOM
        }

        internal fun shouldShowHighImpactCaution(
            reaction: WordShieldReaction,
            freezeDurationMinutes: Int
        ): Boolean =
            reaction == WordShieldReaction.APPLY_FORTRESS ||
                (reaction == WordShieldReaction.EXIT_AND_FREEZE && freezeDurationMinutes > 120)
    }
}
