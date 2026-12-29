package com.drmohammed.antiporn.ui.control

import android.os.Bundle
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.FragmentSelfControlBinding
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.CoreProtectionWallSpec
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import com.drmohammed.antiporn.ui.control.qr.SelfControlQrManager
import com.drmohammed.antiporn.ui.control.web.WebsiteRulesBottomSheet
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaAppPickerBottomSheet
import com.drmohammed.antiporn.wordshield.ui.QuickAddBlockedWordBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates the 2-tab mode switcher (`الخيارات الأساسية` / `التحكم المتقدم`),
 * conditional Core Wall prompt banner, and 4 quick-action tightening cards
 * for [SelfControlFragment].
 */
internal class SelfControlQuickActionsBinder(
    private val fragment: Fragment,
    private val activity: FragmentActivity,
    private val bindingProvider: () -> FragmentSelfControlBinding?,
    private val lockStore: SelfControlLockStore,
    private val policyRepository: PolicyRepository,
    private val viewModel: SelfControlViewModel,
    private val optionLockHelper: SelfControlOptionLockHelper,
    private val onOpenKeyVault: () -> Unit,
    private val onLaunchAppManager: () -> Unit
) {
    private var selectedTab: Int = TAB_BASIC
    private var isUpdatingTabs = false
    private var lockWallPromptJob: Job? = null

    private var pendingWebInitialBlocked: Set<String>? = null
    private var pendingWebInitialAllowed: Set<String>? = null
    private var pendingWebsiteBlocked: Set<String>? = null
    private var pendingWebsiteAllowed: Set<String>? = null

    private var pendingWaqfaInitialTargets: Set<String>? = null
    private var pendingWaqfaTargets: Set<String>? = null

    private var lastSheetWebInitialBlocked: Set<String>? = null
    private var lastSheetWebInitialAllowed: Set<String>? = null
    private var lastSheetWaqfaInitialTargets: Set<String>? = null

    fun bind(savedInstanceState: Bundle?) {
        selectedTab = savedInstanceState?.getInt(STATE_SELECTED_TAB, TAB_BASIC) ?: TAB_BASIC
        pendingWebInitialBlocked = savedInstanceState.readSet(STATE_PENDING_WEB_INIT_BLOCKED)
        pendingWebInitialAllowed = savedInstanceState.readSet(STATE_PENDING_WEB_INIT_ALLOWED)
        pendingWebsiteBlocked = savedInstanceState.readSet(STATE_PENDING_WEB_BLOCKED)
        pendingWebsiteAllowed = savedInstanceState.readSet(STATE_PENDING_WEB_ALLOWED)
        pendingWaqfaInitialTargets = savedInstanceState.readSet(STATE_PENDING_WAQFA_INIT_TARGETS)
        pendingWaqfaTargets = savedInstanceState.readSet(STATE_PENDING_WAQFA_TARGETS)
        lastSheetWebInitialBlocked = savedInstanceState.readSet(STATE_LAST_WEB_INIT_BLOCKED)
        lastSheetWebInitialAllowed = savedInstanceState.readSet(STATE_LAST_WEB_INIT_ALLOWED)
        lastSheetWaqfaInitialTargets = savedInstanceState.readSet(STATE_LAST_WAQFA_INIT_TARGETS)

        val b = bindingProvider() ?: return
        applyTab(selectedTab)
        b.toggleSelfControlMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingTabs) return@addOnButtonCheckedListener
            val next = if (checkedId == R.id.btnSelfControlTabAdvanced) TAB_ADVANCED else TAB_BASIC
            if (next != selectedTab) {
                HisnHaptics.toggle(b.toggleSelfControlMode)
                selectedTab = next
                applyTab(selectedTab)
            }
        }
        b.cardBasicLockWallPrompt.setOnClickListener { onOpenKeyVault() }
        b.btnQuickBlockWebsite.setOnClickListener { openQuickBlockWebsite() }
        b.btnQuickFreezeApp.setOnClickListener { openQuickFreezeApp() }
        b.btnQuickAddWaqfaApp.setOnClickListener { openQuickAddWaqfaApp() }
        b.btnQuickBlockWord.setOnClickListener { openQuickBlockWord() }

        registerResultListeners()
        refreshLockWallPrompt()
    }

    fun saveInstanceState(outState: Bundle) {
        outState.putInt(STATE_SELECTED_TAB, selectedTab)
        outState.putSet(STATE_PENDING_WEB_INIT_BLOCKED, pendingWebInitialBlocked)
        outState.putSet(STATE_PENDING_WEB_INIT_ALLOWED, pendingWebInitialAllowed)
        outState.putSet(STATE_PENDING_WEB_BLOCKED, pendingWebsiteBlocked)
        outState.putSet(STATE_PENDING_WEB_ALLOWED, pendingWebsiteAllowed)
        outState.putSet(STATE_PENDING_WAQFA_INIT_TARGETS, pendingWaqfaInitialTargets)
        outState.putSet(STATE_PENDING_WAQFA_TARGETS, pendingWaqfaTargets)
        outState.putSet(STATE_LAST_WEB_INIT_BLOCKED, lastSheetWebInitialBlocked)
        outState.putSet(STATE_LAST_WEB_INIT_ALLOWED, lastSheetWebInitialAllowed)
        outState.putSet(STATE_LAST_WAQFA_INIT_TARGETS, lastSheetWaqfaInitialTargets)
    }

    private fun Bundle?.readSet(key: String): Set<String>? = this?.getStringArrayList(key)?.toSet()
    private fun Bundle.putSet(key: String, value: Set<String>?) {
        value?.let { putStringArrayList(key, ArrayList(it)) }
    }

    fun clear() {
        lockWallPromptJob?.cancel()
        lockWallPromptJob = null
    }

    fun refreshLockWallPrompt() {
        val owner = fragment.viewLifecycleOwnerLiveData.value ?: return
        lockWallPromptJob?.cancel()
        lockWallPromptJob = owner.lifecycleScope.launch {
            val bannerState = withContext(Dispatchers.IO) {
                lockStore.clearExpiredTimeLockIfElapsed()
                val hasKey = lockStore.getQrSetupState() == SelfControlQrManager.QrSetupState.READY ||
                    lockStore.hasNfcTagConfigured() ||
                    lockStore.hasSecretCodeConfigured()
                val isCoreProtected = CoreProtectionWallSpec.isCoreWallProtected(lockStore)
                resolveLockWallBannerState(hasKey, lockStore.hasAnyActiveLock(), isCoreProtected)
            }
            val b = bindingProvider() ?: return@launch
            if (!fragment.isAdded) return@launch
            when (bannerState) {
                LockWallBannerState.HIDDEN -> b.cardBasicLockWallPrompt.isVisible = false
                LockWallBannerState.KEY_READY -> {
                    b.tvBasicLockWallPrompt.setText(R.string.self_control_basic_lock_wall_prompt_key_ready)
                    b.cardBasicLockWallPrompt.isVisible = true
                }
                LockWallBannerState.SETUP_KEY -> {
                    b.tvBasicLockWallPrompt.setText(R.string.self_control_basic_lock_wall_prompt)
                    b.cardBasicLockWallPrompt.isVisible = true
                }
            }
        }
    }

    private fun applyTab(tab: Int) {
        val b = bindingProvider() ?: return
        val resolved = if (tab == TAB_ADVANCED) TAB_ADVANCED else TAB_BASIC
        b.layoutSelfControlBasicTab.isVisible = resolved == TAB_BASIC
        b.layoutSelfControlAdvancedTab.isVisible = resolved == TAB_ADVANCED
        val targetId = if (resolved == TAB_ADVANCED) R.id.btnSelfControlTabAdvanced else R.id.btnSelfControlTabBasic
        if (b.toggleSelfControlMode.checkedButtonId != targetId) {
            isUpdatingTabs = true
            try {
                b.toggleSelfControlMode.check(targetId)
            } finally {
                isUpdatingTabs = false
            }
        }
    }

    private fun openQuickBlockWebsite() {
        val policy = policyRepository.getCurrentPolicy()
        if (!ensureSectionAndDo(policy, SelfControlSection.WEB_FILTER)) return
        lastSheetWebInitialBlocked = policy.customBlockedUrls
        lastSheetWebInitialAllowed = policy.customAllowedUrls
        fragment.childFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
            val isWhitelist = policy.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
            WebsiteRulesBottomSheet.newInstance(policy.customBlockedUrls, policy.customAllowedUrls, isWhitelist, isWhitelist, false)
        }
    }

    private fun openQuickFreezeApp() {
        if (!ensureSectionAndDo(policyRepository.getCurrentPolicy(), SelfControlSection.APP_MANAGER)) return
        onLaunchAppManager()
    }

    private fun openQuickAddWaqfaApp() {
        val policy = policyRepository.getCurrentPolicy()
        if (!ensureSectionAndDo(policy, SelfControlSection.WAQFA)) return
        lastSheetWaqfaInitialTargets = policy.waqfaConfig.targetPackages
        fragment.childFragmentManager.showSafely(WaqfaAppPickerBottomSheet.TAG) {
            WaqfaAppPickerBottomSheet.newInstance(false, "", policy.waqfaConfig.targetPackages)
        }
    }

    private fun openQuickBlockWord() {
        if (!ensureSectionAndDo(policyRepository.getCurrentPolicy(), SelfControlSection.WORD_SHIELD)) return
        fragment.childFragmentManager.showSafely(QuickAddBlockedWordBottomSheet.TAG) { QuickAddBlockedWordBottomSheet.newInstance() }
    }

    private fun ensureSectionAndDo(policy: DevicePolicyBundle, section: SelfControlSection): Boolean {
        val b = bindingProvider() ?: return false
        if (!SelfControlAccessGateRegistry.isSectionPermitted(policy, section)) {
            HisnFeedback.show(b.root, R.string.self_control_section_locked_by_guardian, HisnFeedback.Severity.WARNING)
            return false
        }
        return DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(activity)
    }

    private fun clearPendingWebsite() {
        pendingWebInitialBlocked = null; pendingWebInitialAllowed = null
        pendingWebsiteBlocked = null; pendingWebsiteAllowed = null
    }

    private fun clearPendingWaqfa() { pendingWaqfaInitialTargets = null; pendingWaqfaTargets = null }

    private fun registerResultListeners() {
        val owner = fragment.viewLifecycleOwner
        val fm = fragment.childFragmentManager

        optionLockHelper.registerSaveChainHandler(REQ_QUICK_WEB_SAVE, SelfControlSection.WEB_FILTER) {
            val blocked = pendingWebsiteBlocked ?: return@registerSaveChainHandler
            val allowed = pendingWebsiteAllowed ?: return@registerSaveChainHandler
            val baseBlocked = pendingWebInitialBlocked ?: policyRepository.getCurrentPolicy().customBlockedUrls
            val baseAllowed = pendingWebInitialAllowed ?: policyRepository.getCurrentPolicy().customAllowedUrls
            clearPendingWebsite()
            persistWebsiteRules(baseBlocked, baseAllowed, blocked, allowed)
        }
        optionLockHelper.registerSaveChainDeniedHandler(REQ_QUICK_WEB_SAVE) { clearPendingWebsite() }

        optionLockHelper.registerSaveChainHandler(REQ_QUICK_WAQFA_SAVE, SelfControlSection.WAQFA) {
            val targets = pendingWaqfaTargets ?: return@registerSaveChainHandler
            val baseTargets = pendingWaqfaInitialTargets ?: policyRepository.getCurrentPolicy().waqfaConfig.targetPackages
            clearPendingWaqfa()
            persistWaqfaTargets(baseTargets, targets)
        }
        optionLockHelper.registerSaveChainDeniedHandler(REQ_QUICK_WAQFA_SAVE) { clearPendingWaqfa() }

        fm.setFragmentResultListener(WebsiteRulesBottomSheet.REQUEST_KEY, owner) { _, bundle ->
            val blocked = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_BLOCKED_URLS)?.toSet()
                ?: return@setFragmentResultListener
            val allowed = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_ALLOWED_URLS)?.toSet()
                ?: return@setFragmentResultListener
            val current = policyRepository.getCurrentPolicy()
            val baseBlocked = lastSheetWebInitialBlocked ?: current.customBlockedUrls
            val baseAllowed = lastSheetWebInitialAllowed ?: current.customAllowedUrls
            val alreadyAuthorized = bundle.getBoolean(WebsiteRulesBottomSheet.RESULT_WEAKENING_AUTHORIZED, false)
            val weakened = evaluateWebsiteWeakening(current, baseBlocked, baseAllowed, blocked, allowed, alreadyAuthorized)
            if (weakened.isNotEmpty()) {
                if (pendingWebsiteBlocked != null) return@setFragmentResultListener
                pendingWebInitialBlocked = baseBlocked
                pendingWebInitialAllowed = baseAllowed
                pendingWebsiteBlocked = blocked
                pendingWebsiteAllowed = allowed
                optionLockHelper.interceptSaveWithWeakeningDiff(
                    weakenedTargetIds = weakened,
                    section = SelfControlSection.WEB_FILTER,
                    requestKey = REQ_QUICK_WEB_SAVE,
                    onDenied = ::clearPendingWebsite
                ) {
                    clearPendingWebsite()
                    persistWebsiteRules(baseBlocked, baseAllowed, blocked, allowed)
                }
            } else {
                persistWebsiteRules(baseBlocked, baseAllowed, blocked, allowed)
            }
        }

        fm.setFragmentResultListener(WaqfaAppPickerBottomSheet.REQUEST_KEY, owner) { _, bundle ->
            val targets = bundle.getStringArrayList(WaqfaAppPickerBottomSheet.RESULT_TARGETS)?.toSet()
                ?: return@setFragmentResultListener
            val current = policyRepository.getCurrentPolicy()
            val baseTargets = lastSheetWaqfaInitialTargets ?: current.waqfaConfig.targetPackages
            val mergedTargets = PolicyMergeUtils.mergeSet(current.waqfaConfig.targetPackages, baseTargets, targets)
            val draftWaqfa = current.waqfaConfig.copy(
                isEnabled = mergedTargets.isNotEmpty() || current.waqfaConfig.isEnabled,
                targetPackages = mergedTargets
            )
            val weakened = PolicyWeakeningDiffEvaluator.evaluateWaqfa(current.waqfaConfig, draftWaqfa)
            if (weakened.isNotEmpty()) {
                if (pendingWaqfaTargets != null) return@setFragmentResultListener
                pendingWaqfaInitialTargets = baseTargets
                pendingWaqfaTargets = targets
                optionLockHelper.interceptSaveWithWeakeningDiff(
                    weakenedTargetIds = weakened,
                    section = SelfControlSection.WAQFA,
                    requestKey = REQ_QUICK_WAQFA_SAVE,
                    onDenied = ::clearPendingWaqfa
                ) {
                    clearPendingWaqfa()
                    persistWaqfaTargets(baseTargets, targets)
                }
            } else {
                persistWaqfaTargets(baseTargets, targets)
            }
        }

        fm.setFragmentResultListener(QuickAddBlockedWordBottomSheet.REQUEST_KEY, owner) { _, _ ->
            viewModel.loadCurrentPolicy()
            bindingProvider()?.let { b ->
                HisnFeedback.show(b.root, R.string.quick_block_word_saved, HisnFeedback.Severity.SUCCESS)
            }
        }
    }

    private fun persistWebsiteRules(
        baseBlocked: Set<String>,
        baseAllowed: Set<String>,
        draftBlocked: Set<String>,
        draftAllowed: Set<String>
    ) = persistPatch(R.string.self_control_quick_websites_saved) { base ->
        val mergedBlocked = PolicyMergeUtils.mergeSet(base.customBlockedUrls, baseBlocked, draftBlocked)
        val mergedAllowed = PolicyMergeUtils.mergeSet(base.customAllowedUrls, baseAllowed, draftAllowed)
        base.copy(
            browserFilterMode = resolveNextBrowserFilterMode(base, mergedBlocked, mergedAllowed),
            customBlockedUrls = mergedBlocked,
            customAllowedUrls = mergedAllowed
        )
    }

    private fun persistWaqfaTargets(baseTargets: Set<String>, draftTargets: Set<String>) =
        persistPatch(R.string.onboard_waqfa_saved) { base ->
            val merged = PolicyMergeUtils.mergeSet(base.waqfaConfig.targetPackages, baseTargets, draftTargets)
            base.copy(waqfaConfig = base.waqfaConfig.copy(isEnabled = merged.isNotEmpty() || base.waqfaConfig.isEnabled, targetPackages = merged))
        }

    private fun persistPatch(successRes: Int, transform: (DevicePolicyBundle) -> DevicePolicyBundle) {
        fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO + NonCancellable) {
            val saved = policyRepository.mergeAndSaveSelfPolicyPatch(transform = transform)
            withContext(Dispatchers.Main) {
                val b = bindingProvider() ?: return@withContext
                if (saved != null) {
                    viewModel.loadCurrentPolicy()
                    HisnFeedback.show(b.root, successRes, HisnFeedback.Severity.SUCCESS)
                } else {
                    HisnFeedback.show(b.root, R.string.toast_self_policy_save_failed, HisnFeedback.Severity.ERROR)
                }
            }
        }
    }

    internal enum class LockWallBannerState { HIDDEN, SETUP_KEY, KEY_READY }

    companion object {
        private const val TAB_BASIC = 0
        private const val TAB_ADVANCED = 1
        private const val STATE_SELECTED_TAB = "sc_tab"
        private const val STATE_PENDING_WEB_INIT_BLOCKED = "sc_pwib"
        private const val STATE_PENDING_WEB_INIT_ALLOWED = "sc_pwia"
        private const val STATE_PENDING_WEB_BLOCKED = "sc_pwb"
        private const val STATE_PENDING_WEB_ALLOWED = "sc_pwa"
        private const val STATE_PENDING_WAQFA_INIT_TARGETS = "sc_pqit"
        private const val STATE_PENDING_WAQFA_TARGETS = "sc_pqt"
        private const val STATE_LAST_WEB_INIT_BLOCKED = "sc_lwib"
        private const val STATE_LAST_WEB_INIT_ALLOWED = "sc_lwia"
        private const val STATE_LAST_WAQFA_INIT_TARGETS = "sc_lqit"
        private const val REQ_QUICK_WEB_SAVE = "req_sc_quick_web_save"
        private const val REQ_QUICK_WAQFA_SAVE = "req_sc_quick_waqfa_save"

        internal fun resolveLockWallBannerState(
            hasKey: Boolean,
            hasAnyActiveLock: Boolean,
            isCoreWallProtected: Boolean
        ): LockWallBannerState = when {
            hasAnyActiveLock || isCoreWallProtected -> LockWallBannerState.HIDDEN
            hasKey -> LockWallBannerState.KEY_READY
            else -> LockWallBannerState.SETUP_KEY
        }

        internal fun resolveNextBrowserFilterMode(base: DevicePolicyBundle, blocked: Set<String>, allowed: Set<String>): Int =
            when {
                base.browserFilterMode == DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY -> DevicePolicyBundle.BROWSER_FILTER_WHITELIST_ONLY
                base.isFullSystemFilteringEnabled || blocked.isNotEmpty() || allowed.isNotEmpty() -> DevicePolicyBundle.BROWSER_FILTER_BLOCKLIST
                else -> DevicePolicyBundle.BROWSER_FILTER_OFF
            }

        internal fun evaluateWebsiteWeakening(
            current: DevicePolicyBundle,
            baseBlocked: Set<String>,
            baseAllowed: Set<String>,
            draftBlocked: Set<String>,
            draftAllowed: Set<String>,
            webRulesAlreadyAuthorized: Boolean
        ): Set<String> {
            val mb = PolicyMergeUtils.mergeSet(current.customBlockedUrls, baseBlocked, draftBlocked)
            val ma = PolicyMergeUtils.mergeSet(current.customAllowedUrls, baseAllowed, draftAllowed)
            val draft = current.copy(browserFilterMode = resolveNextBrowserFilterMode(current, mb, ma), customBlockedUrls = mb, customAllowedUrls = ma)
            return PolicyWeakeningDiffEvaluator.evaluateWebFilter(current, draft)
                .let { if (webRulesAlreadyAuthorized) it - LockTargetIds.WEB_SITE_RULES else it }
        }
    }
}
