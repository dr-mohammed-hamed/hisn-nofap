package com.drmohammed.antiporn.wordshield.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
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
import org.json.JSONObject
import timber.log.Timber

/**
 * Coordinates local Self-Control locks and remote Guardian target lock pills
 * for [WordShieldSettingsActivity], keeping configuration-change state safe.
 */
internal class WordShieldLockCoordinator(
    private val activity: AppCompatActivity,
    private val binding: ActivityWordShieldSettingsBinding,
    private val isRemote: Boolean,
    private val lockStore: SelfControlLockStore,
    private val selfControlGuard: SelfControlGuard,
    private val viewModel: WordShieldSettingsViewModel,
    private val policyProvider: () -> DevicePolicyBundle?,
    private val onProceedSave: () -> Unit,
    private val onSaveDenied: () -> Unit = {},
    private val onSaveExitRequested: () -> Unit = { activity.finish() }
) {
    private lateinit var optionLockHelper: SelfControlOptionLockHelper
    private lateinit var guardianOptionLockHelper: GuardianOptionLockHelper

    private val authorizedInDraft = mutableSetOf<String>()
    private var authorizedWordsSnapshot: Set<String>? = null
    private var pendingRemoveWord: String? = null
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    fun setup(savedInstanceState: Bundle?) {
        pendingRemoveWord = savedInstanceState?.getString(KEY_PENDING_REMOVE_WORD)
        optionLockHelper = SelfControlOptionLockHelper(
            activity = activity,
            fragmentManager = activity.supportFragmentManager,
            lifecycleOwner = activity,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard
        )
        guardianOptionLockHelper = GuardianOptionLockHelper(
            activity = activity,
            fragmentManager = activity.supportFragmentManager,
            lifecycleOwner = activity,
            currentModeProvider = {
                GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[it])
            },
            onModeSelected = { targetId, mode ->
                viewModel.setGuardianTargetLockMode(targetId, mode)
            }
        )
        if (!isRemote) {
            savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let { authorizedInDraft.addAll(it) }
            savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_WORDS_SNAPSHOT)?.let {
                authorizedWordsSnapshot = it.toSet()
            }
            optionLockHelper.observeLockStoreUpdates()
            optionLockHelper.registerSaveChainHandler(REQ_UNLOCK_WS_SAVE, SelfControlSection.WORD_SHIELD) {
                onProceedSave()
            }
            optionLockHelper.registerSaveChainDeniedHandler(REQ_UNLOCK_WS_SAVE) {
                onSaveDenied()
            }
            optionLockHelper.registerSaveChainExitHandler(REQ_UNLOCK_WS_SAVE) {
                onSaveExitRequested()
            }
            optionLockHelper.registerSingleUnlockHandler(REQ_UNLOCK_WS_MASTER, LockTargetIds.WS_MASTER) {
                authorizedInDraft += LockTargetIds.WS_MASTER
                viewModel.setMasterEnabled(false)
            }
            optionLockHelper.registerSingleUnlockHandler(REQ_WS_REMOVE_WORD, LockTargetIds.WS_WORDS) {
                pendingRemoveWord?.let { word ->
                    pendingRemoveWord = null
                    viewModel.removeWord(word)
                    authorizedWordsSnapshot = WordShieldSettingsActivity.normalizedWordSet(
                        viewModel.uiState.value.config.blockedWords
                    )
                }
            }
            optionLockHelper.registerSingleUnlockDeniedHandler(REQ_WS_REMOVE_WORD) {
                pendingRemoveWord = null
            }
            optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        }
        bindLockPills()
    }

    private fun bindLockPills() {
        val pills: List<Pair<HisnLockPillView, String>> = listOf(
            binding.pillLockWsMaster to LockTargetIds.WS_MASTER,
            binding.pillLockWsWords to LockTargetIds.WS_WORDS,
            binding.pillLockWsReaction to LockTargetIds.WS_REACTION,
            binding.pillLockWsScope to LockTargetIds.WS_SCOPE
        )
        val pageTitle = activity.getString(R.string.lock_target_page_word_shield)
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(binding.toolbar, LockTargetIds.PAGE_WORD_SHIELD, pageTitle)
            pills.forEach { (pill, id) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = id,
                    title = LockTargetLabelResolver.resolveTargetLabel(activity, id),
                    isCompactIconOnly = true
                )
            }
            return
        }
        optionLockHelper.bindToolbarPageLock(
            binding.toolbar,
            LockTargetIds.PAGE_WORD_SHIELD,
            pageTitle,
            SelfControlSection.WORD_SHIELD
        )
        pills.forEach { (pill, id) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = id,
                title = LockTargetLabelResolver.resolveTargetLabel(activity, id),
                section = SelfControlSection.WORD_SHIELD,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
    }

    fun shouldInterceptMasterDisable(): Boolean {
        if (isRemote || LockTargetIds.WS_MASTER in authorizedInDraft) return false
        return lockStore.isTargetEffectivelyLocked(LockTargetIds.WS_MASTER, policyProvider())
    }

    fun requestMasterDisableUnlock() {
        optionLockHelper.interceptWeakeningAction(
            LockTargetIds.WS_MASTER,
            SelfControlSection.WORD_SHIELD,
            REQ_UNLOCK_WS_MASTER
        ) {
            authorizedInDraft += LockTargetIds.WS_MASTER
            viewModel.setMasterEnabled(false)
        }
    }

    fun onMasterEnabledByUser() {
        authorizedInDraft.remove(LockTargetIds.WS_MASTER)
    }

    fun onWordsAdded() {
        val initialWords = viewModel.getInitialConfig()?.blockedWords
            ?.let(WordShieldSettingsActivity::normalizedWordSet).orEmpty()
        val currentWords = WordShieldSettingsActivity.normalizedWordSet(viewModel.uiState.value.config.blockedWords)
        if (initialWords.isEmpty() || currentWords.containsAll(initialWords)) {
            authorizedWordsSnapshot = null
        }
    }

    fun tryInterceptWordRemoval(word: String): Boolean {
        if (isRemote) return false
        val targetKey = WordShieldConfig.canonicalWordKey(word)
        val isInitialWord = viewModel.getInitialConfig()?.blockedWords?.any {
            WordShieldConfig.canonicalWordKey(it) == targetKey
        } == true
        val candidateWords = WordShieldSettingsActivity.normalizedWordSet(
            viewModel.uiState.value.config.blockedWords
        ) - targetKey
        val coveredBySnapshot = authorizedWordsSnapshot?.let { candidateWords.containsAll(it) } == true
        if (!isInitialWord || coveredBySnapshot ||
            !lockStore.isTargetEffectivelyLocked(LockTargetIds.WS_WORDS, policyProvider())
        ) {
            return false
        }
        if (pendingRemoveWord != null) {
            return true
        }
        pendingRemoveWord = word
        optionLockHelper.interceptWeakeningAction(
            LockTargetIds.WS_WORDS,
            SelfControlSection.WORD_SHIELD,
            REQ_WS_REMOVE_WORD,
            onDenied = { pendingRemoveWord = null }
        ) {
            pendingRemoveWord = null
            viewModel.removeWord(word)
            authorizedWordsSnapshot = WordShieldSettingsActivity.normalizedWordSet(
                viewModel.uiState.value.config.blockedWords
            )
        }
        return true
    }

    fun interceptSave() {
        if (isRemote) {
            onProceedSave()
            return
        }
        val initial = viewModel.getInitialConfig()
        val current = viewModel.uiState.value.config.normalized()
        val rawWeakened = initial?.let {
            PolicyWeakeningDiffEvaluator.evaluateWordShield(it, current)
        } ?: emptySet()
        val weakened = rawWeakened.toMutableSet()
        weakened.removeAll(authorizedInDraft)
        val wordsSnapshot = authorizedWordsSnapshot
        if (LockTargetIds.WS_WORDS in weakened && wordsSnapshot != null &&
            WordShieldSettingsActivity.normalizedWordSet(current.blockedWords).containsAll(wordsSnapshot)
        ) {
            weakened.remove(LockTargetIds.WS_WORDS)
        }
        val strengthened = initial?.let {
            PolicyWeakeningDiffEvaluator.evaluateWordShield(current, it) - rawWeakened
        } ?: emptySet()
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            onProceedSave()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.WORD_SHIELD,
            requestKey = REQ_UNLOCK_WS_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = { activity.finish() }
        ) {
            onProceedSave()
        }
    }

    fun clearDraftAuth() {
        authorizedInDraft.clear()
        authorizedWordsSnapshot = null
        pendingRemoveWord = null
    }

    /**
     * Retains in-flight draft authorizations that are still needed after an earlier save
     * completes while the user kept editing.
     */
    fun clearSatisfiedDraftAuth(savedConfig: WordShieldConfig, currentConfig: WordShieldConfig) {
        if (currentConfig.isEnabled || savedConfig.isEnabled.not()) {
            authorizedInDraft.remove(LockTargetIds.WS_MASTER)
        }
        val savedWords = WordShieldSettingsActivity.normalizedWordSet(savedConfig.blockedWords)
        val currentWords = WordShieldSettingsActivity.normalizedWordSet(currentConfig.blockedWords)
        if (currentWords.containsAll(savedWords)) {
            authorizedWordsSnapshot = null
        }
        pendingRemoveWord = null
    }

    fun onRender(state: WordShieldSettingsUiState) {
        if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            guardianOptionLockHelper.refreshAllAttachedPills()
        }
    }

    fun refreshOnResume() {
        if (!isRemote && ::optionLockHelper.isInitialized) optionLockHelper.refreshAllAttachedPills()
        else if (isRemote && ::guardianOptionLockHelper.isInitialized) guardianOptionLockHelper.refreshAllAttachedPills()
    }

    fun restoreDraftGuardianLocks(savedInstanceState: Bundle?) {
        if (!isRemote || savedInstanceState == null) return
        val raw = savedInstanceState.getString(KEY_DRAFT_GUARDIAN_LOCKS_JSON)?.takeIf { it.isNotBlank() } ?: return
        val restored = runCatching { GuardianTargetLocksCodec.fromJson(JSONObject(raw)) }
            .onFailure { Timber.tag(TAG).w(it, "Failed restoring draft guardian locks") }
            .getOrNull() ?: return
        val current = viewModel.uiState.value.guardianLockedTargets
        if (current == restored) return
        (current.keys - restored.keys).forEach { viewModel.setGuardianTargetLockMode(it, null) }
        restored.forEach { (key, wire) ->
            if (current[key] != wire) {
                viewModel.setGuardianTargetLockMode(key, GuardianTargetLockMode.fromWireValue(wire))
            }
        }
    }

    fun onSaveInstanceState(outState: Bundle) {
        if (!isRemote && ::optionLockHelper.isInitialized) {
            optionLockHelper.exportPendingUnlocks(outState)
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
            authorizedWordsSnapshot?.let {
                outState.putStringArrayList(KEY_AUTHORIZED_WORDS_SNAPSHOT, ArrayList(it))
            }
        }
        if (isRemote && ::guardianOptionLockHelper.isInitialized) {
            outState.putString(
                KEY_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(viewModel.uiState.value.guardianLockedTargets).toString()
            )
        }
        if (!isRemote) {
            outState.putString(KEY_PENDING_REMOVE_WORD, pendingRemoveWord)
        }
    }

    private companion object {
        const val TAG = "WordShieldLockCoord"
        const val KEY_PENDING_REMOVE_WORD = "key_ws_pending_remove_word"
        const val KEY_DRAFT_GUARDIAN_LOCKS_JSON = "key_draft_guardian_locks_json"
        const val KEY_AUTHORIZED_IN_DRAFT = "key_ws_authorized_in_draft"
        const val KEY_AUTHORIZED_WORDS_SNAPSHOT = "key_ws_authorized_words_snapshot"
        const val REQ_UNLOCK_WS_MASTER = "req_ws_unlock_master"
        const val REQ_UNLOCK_WS_SAVE = "req_ws_unlock_save"
        const val REQ_WS_REMOVE_WORD = "req_ws_remove_word"
    }
}
