package com.drmohammed.antiporn.ui.control.web

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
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
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

/**
 * Coordinates both Self-Control local option locks and Guardian remote per-option lock pills
 * for [WebFilterSettingsActivity], keeping the Activity focused on UI flow and VPN consent.
 */
internal class WebFilterOptionLockDelegate(
    private val activity: AppCompatActivity,
    private val lockStore: SelfControlLockStore,
    private val selfControlGuard: SelfControlGuard,
    private val policyRepository: PolicyRepository,
    private val isRemote: Boolean,
    private val viewModel: WebFilterViewModel
) {
    private val optionLockHelper = SelfControlOptionLockHelper(
        activity = activity,
        fragmentManager = activity.supportFragmentManager,
        lifecycleOwner = activity,
        lockStore = lockStore,
        selfControlGuard = selfControlGuard
    )
    private val guardianOptionLockHelper = GuardianOptionLockHelper(
        activity = activity,
        fragmentManager = activity.supportFragmentManager,
        lifecycleOwner = activity,
        currentModeProvider = { targetId ->
            GuardianTargetLockMode.fromWireValue(viewModel.uiState.value.guardianLockedTargets[targetId])
        },
        onModeSelected = { targetId, mode ->
            viewModel.setGuardianTargetLockMode(targetId, mode)
        }
    )

    val authorizedInDraft = mutableSetOf<String>()
    var authorizedDnsHost: String? = null
    var dnsPickerUnlockedOnce = false
    var authorizedSiteRulesSnapshot: Pair<Set<String>, Set<String>>? = null

    fun startObservingAndReattach(
        savedInstanceState: Bundle?,
        onSaveAllowed: () -> Unit,
        onSaveExitRequested: () -> Unit = { activity.finish() },
        onOpenHiddenBrowserGranted: () -> Unit
    ) {
        if (isRemote) return
        optionLockHelper.observeLockStoreUpdates()
        optionLockHelper.registerSaveChainHandler(
            REQ_UNLOCK_WEB_SAVE,
            SelfControlSection.WEB_FILTER,
            onSaveAllowed
        )
        optionLockHelper.registerSaveChainExitHandler(
            REQ_UNLOCK_WEB_SAVE,
            onSaveExitRequested
        )
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        restoreDraftAuthState(savedInstanceState)
        val savedOpenHbBundle = savedInstanceState?.getBundle(KEY_PENDING_OPEN_HB_FLOW)
        selfControlGuard.reattachPendingUnlock(
            activity = activity,
            fragmentManager = activity.supportFragmentManager,
            lifecycleOwner = activity,
            requestKey = REQ_UNLOCK_OPEN_HIDDEN_BROWSER,
            savedPendingBundle = savedOpenHbBundle
        ) { result ->
            if (result.granted) {
                onOpenHiddenBrowserGranted()
            }
        }
    }

    fun saveDraftAuthState(outState: Bundle) {
        if (isRemote) return
        if (authorizedInDraft.isNotEmpty()) {
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
        }
        authorizedDnsHost?.let { outState.putString(KEY_AUTHORIZED_DNS_HOST, it) }
        outState.putBoolean(KEY_DNS_PICKER_UNLOCKED_ONCE, dnsPickerUnlockedOnce)
        authorizedSiteRulesSnapshot?.let { (blocked, allowed) ->
            outState.putBoolean(KEY_HAS_AUTHORIZED_SITE_RULES, true)
            outState.putStringArrayList(KEY_AUTHORIZED_SITE_BLOCKED, ArrayList(blocked))
            outState.putStringArrayList(KEY_AUTHORIZED_SITE_ALLOWED, ArrayList(allowed))
        }
    }

    fun restoreDraftAuthState(savedInstanceState: Bundle?) {
        if (isRemote || savedInstanceState == null) return
        savedInstanceState.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let { saved ->
            authorizedInDraft.addAll(saved)
        }
        authorizedDnsHost = savedInstanceState.getString(KEY_AUTHORIZED_DNS_HOST)
        dnsPickerUnlockedOnce = savedInstanceState.getBoolean(KEY_DNS_PICKER_UNLOCKED_ONCE, false)
        if (savedInstanceState.getBoolean(KEY_HAS_AUTHORIZED_SITE_RULES, false)) {
            authorizedSiteRulesSnapshot =
                savedInstanceState.getStringArrayList(KEY_AUTHORIZED_SITE_BLOCKED).orEmpty().toSet() to
                savedInstanceState.getStringArrayList(KEY_AUTHORIZED_SITE_ALLOWED).orEmpty().toSet()
        }
    }

    fun exportPendingUnlocks(outState: Bundle) {
        if (!isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
            saveDraftAuthState(outState)
            selfControlGuard.exportPendingFlow(REQ_UNLOCK_OPEN_HIDDEN_BROWSER)?.let {
                outState.putBundle(KEY_PENDING_OPEN_HB_FLOW, it)
            }
        }
    }

    fun requestOpenHiddenBrowser(onGranted: () -> Unit) {
        selfControlGuard.requireUnlockForTarget(
            activity = activity,
            fragmentManager = activity.supportFragmentManager,
            lifecycleOwner = activity,
            requestKey = REQ_UNLOCK_OPEN_HIDDEN_BROWSER,
            targetId = LockTargetIds.PAGE_HIDDEN_BROWSER,
            section = SelfControlSection.HIDDEN_BROWSER_SHIELD
        ) { result ->
            if (result.granted) {
                onGranted()
            }
        }
    }

    fun refreshAllAttachedPills() {
        if (isRemote) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        } else {
            optionLockHelper.refreshAllAttachedPills()
        }
    }

    fun bindOptionLocks(binding: ActivityWebFilterSettingsBinding) {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            binding.pillLockWebDns to LockTargetIds.WEB_DNS,
            binding.pillLockWebSiteMode to LockTargetIds.WEB_SITE_MODE,
            binding.pillLockWebSiteRules to LockTargetIds.WEB_SITE_RULES,
            binding.pillLockWebExternalVpn to LockTargetIds.WEB_EXTERNAL_VPN,
            binding.pillLockWebIncognito to LockTargetIds.WEB_INCOGNITO,
            binding.pillLockWebYoutubeRestricted to LockTargetIds.WEB_YOUTUBE_RESTRICTED,
            binding.pillLockWebForceGoogle to LockTargetIds.WEB_FORCE_GOOGLE,
            binding.pillLockWebFullSystem to LockTargetIds.WEB_FULL_SYSTEM,
            binding.pillLockWebBlockAds to LockTargetIds.WEB_BLOCK_ADS,
            binding.pillLockWebLocalVpnFallback to LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
            binding.pillLockFreezeNewBrowsers to LockTargetIds.APP_NEW_INSTALLS
        )
        val pageTitle = activity.getString(R.string.lock_target_page_web_filter)
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbarWebFilter,
                pageTargetId = LockTargetIds.PAGE_WEB_FILTER,
                pageTitle = pageTitle
            )
            controlPills.forEach { (pill, targetId) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(activity, targetId),
                    showUnlockedLabel = false,
                    isCompactIconOnly = true
                )
            }
            guardianOptionLockHelper.attachTargetLockPill(
                pill = binding.includeHiddenBrowserSummary.pillLockHiddenBrowser,
                targetId = LockTargetIds.PAGE_HIDDEN_BROWSER,
                title = LockTargetLabelResolver.resolveTargetLabel(activity, LockTargetIds.PAGE_HIDDEN_BROWSER),
                showUnlockedLabel = false,
                isCompactIconOnly = true
            )
            return
        }
        optionLockHelper.bindToolbarPageLock(
            toolbar = binding.toolbarWebFilter,
            pageTargetId = LockTargetIds.PAGE_WEB_FILTER,
            pageTitle = pageTitle,
            section = SelfControlSection.WEB_FILTER
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(activity, targetId),
                section = SelfControlSection.WEB_FILTER,
                showUnlockedLabel = false,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
        val isHbGuardianLocked = !SelfControlAccessGateRegistry.isSectionPermitted(
            activity,
            SelfControlSection.HIDDEN_BROWSER_SHIELD
        )
        optionLockHelper.attachTargetLockPill(
            pill = binding.includeHiddenBrowserSummary.pillLockHiddenBrowser,
            targetId = LockTargetIds.PAGE_HIDDEN_BROWSER,
            title = LockTargetLabelResolver.resolveTargetLabel(activity, LockTargetIds.PAGE_HIDDEN_BROWSER),
            section = SelfControlSection.HIDDEN_BROWSER_SHIELD,
            isGuardianLocked = isHbGuardianLocked,
            showUnlockedLabel = false,
            isCompactIconOnly = true,
            hideWhenUnlocked = true
        )
    }

    fun isLocalTargetLocked(targetId: String): Boolean {
        if (isRemote) return false
        return lockStore.isTargetEffectivelyLocked(targetId, policyRepository.getCurrentPolicy())
    }

    fun interceptAction(targetId: String, requestKey: String, onAllowed: () -> Unit) {
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.WEB_FILTER,
            requestKey = requestKey,
            onAllowed = onAllowed
        )
    }

    fun interceptSwitchWeakening(
        sw: MaterialSwitch,
        targetId: String,
        reqKey: String,
        setSwitchCheckedSilently: (MaterialSwitch, Boolean) -> Unit,
        onAllowed: () -> Unit
    ) {
        if (isRemote || targetId in authorizedInDraft || !isLocalTargetLocked(targetId)) {
            onAllowed()
            return
        }
        setSwitchCheckedSilently(sw, true)
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.WEB_FILTER,
            requestKey = reqKey
        ) {
            authorizedInDraft += targetId
            onAllowed()
        }
    }

    fun interceptSaveIfWeakened(state: WebFilterUiState, onAllAllowed: () -> Unit) {
        if (isRemote) {
            onAllAllowed()
            return
        }
        val (weakened, rawWeakened) = computeUnverifiedAndRawWeakenedTargets(state)
        val strengthened = computeStrengthenedTargets(state, rawWeakened)
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            onAllAllowed()
            return
        }
        val summaries = buildChangeSummaries(state, weakened)
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.WEB_FILTER,
            requestKey = REQ_UNLOCK_WEB_SAVE,
            targetChangeSummaries = summaries,
            strengthenedTargetIds = strengthened,
            onExitRequested = { activity.finish() },
            onAllAllowed = onAllAllowed
        )
    }

    private fun buildChangeSummaries(
        state: WebFilterUiState,
        weakened: Set<String>
    ): Map<String, String> = buildMap {
        val initDns = state.initialPolicy.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val draftDns = state.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        if (LockTargetIds.WEB_DNS in weakened && !initDns.equals(draftDns, ignoreCase = true)) {
            put(LockTargetIds.WEB_DNS, "$initDns → $draftDns")
        }
        if (LockTargetIds.WEB_SITE_RULES in weakened) {
            val initBlocked = state.initialPolicy.customBlockedUrls
            val draftBlocked = state.blockedUrls
            val initAllowed = state.initialPolicy.customAllowedUrls
            val draftAllowed = state.allowedUrls
            val blockedRemoved = initBlocked.count { it !in draftBlocked }
            val allowedAdded = draftAllowed.count { it !in initAllowed }
            if (draftBlocked.size != initBlocked.size) {
                put(LockTargetIds.WEB_SITE_RULES, "${initBlocked.size} → ${draftBlocked.size}")
            } else if (blockedRemoved > 0) {
                put(LockTargetIds.WEB_SITE_RULES, "-$blockedRemoved")
            } else if (allowedAdded > 0) {
                put(LockTargetIds.WEB_SITE_RULES, "+$allowedAdded")
            }
        }
    }

    fun clearAllDraftAuthorizations() {
        authorizedInDraft.clear()
        authorizedDnsHost = null
        dnsPickerUnlockedOnce = false
        authorizedSiteRulesSnapshot = null
    }

    private fun computeStrengthenedTargets(state: WebFilterUiState, weakened: Set<String>): Set<String> {
        val cleanInitialDns = state.initialPolicy.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val cleanDraftDns = state.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val baseline = state.initialPolicy.copy(
            dnsHost = cleanInitialDns,
            isAdBlockingEnabled = state.initialPolicy.isFullSystemFilteringEnabled && state.initialPolicy.isAdBlockingEnabled
        )
        val draft = baseline.copy(
            dnsHost = cleanDraftDns,
            isIncognitoBlocked = state.isIncognitoBlocked,
            isYouTubeRestrictedModeEnabled = state.isYouTubeRestricted,
            isForceGoogleSearchEnabled = state.isForceGoogleSearchEnabled,
            isFullSystemFilteringEnabled = state.isFullSystemFiltering,
            isAdBlockingEnabled = state.isFullSystemFiltering && state.isAdBlocking,
            isLocalVpnFallbackEnabled = state.isLocalVpnFallbackEnabled,
            isBlockExternalVpnEnabled = state.isBlockExternalVpn,
            customBlockedUrls = state.blockedUrls,
            customAllowedUrls = state.allowedUrls,
            browserFilterMode = state.computeBrowserFilterMode(),
            unmanagedBrowserGuardConfig = state.unmanagedBrowserGuardConfig.normalized(),
            newInstallFreezeConfig = state.newInstallFreezeConfig.normalized()
        )
        return PolicyWeakeningDiffEvaluator.evaluateWebFilter(draft, baseline) - weakened
    }

    private fun computeUnverifiedWeakenedTargets(state: WebFilterUiState): Set<String> =
        computeUnverifiedAndRawWeakenedTargets(state).first

    private fun computeUnverifiedAndRawWeakenedTargets(state: WebFilterUiState): Pair<Set<String>, Set<String>> {
        val cleanInitialDns = state.initialPolicy.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val cleanDraftDns = state.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        val baseline = state.initialPolicy.copy(
            dnsHost = cleanInitialDns,
            isAdBlockingEnabled = state.initialPolicy.isFullSystemFilteringEnabled && state.initialPolicy.isAdBlockingEnabled
        )
        val draft = baseline.copy(
            dnsHost = cleanDraftDns,
            isIncognitoBlocked = state.isIncognitoBlocked,
            isYouTubeRestrictedModeEnabled = state.isYouTubeRestricted,
            isForceGoogleSearchEnabled = state.isForceGoogleSearchEnabled,
            isFullSystemFilteringEnabled = state.isFullSystemFiltering,
            isAdBlockingEnabled = state.isFullSystemFiltering && state.isAdBlocking,
            isLocalVpnFallbackEnabled = state.isLocalVpnFallbackEnabled,
            isBlockExternalVpnEnabled = state.isBlockExternalVpn,
            customBlockedUrls = state.blockedUrls,
            customAllowedUrls = state.allowedUrls,
            browserFilterMode = state.computeBrowserFilterMode(),
            unmanagedBrowserGuardConfig = state.unmanagedBrowserGuardConfig.normalized(),
            newInstallFreezeConfig = state.newInstallFreezeConfig.normalized()
        )
        val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateWebFilter(baseline, draft)
        val weakened = rawWeakened.toMutableSet()
        weakened.removeAll(authorizedInDraft)
        if (LockTargetIds.WEB_DNS in weakened && authorizedDnsHost == cleanDraftDns.lowercase(Locale.ROOT)) {
            weakened.remove(LockTargetIds.WEB_DNS)
        }
        if (LockTargetIds.WEB_SITE_RULES in weakened && authorizedSiteRulesSnapshot == (state.blockedUrls to state.allowedUrls)) {
            weakened.remove(LockTargetIds.WEB_SITE_RULES)
        }
        return weakened to rawWeakened
    }

    companion object {
        const val REQ_UNLOCK_WEB_SAVE = "req_wf_unlock_save"
        const val REQ_UNLOCK_OPEN_HIDDEN_BROWSER = "req_wf_open_hidden_browser"
        private const val KEY_PENDING_OPEN_HB_FLOW = "key_wf_pending_open_hb_flow"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_wf_authorized_in_draft"
        private const val KEY_AUTHORIZED_DNS_HOST = "key_wf_authorized_dns_host"
        private const val KEY_DNS_PICKER_UNLOCKED_ONCE = "key_wf_dns_picker_unlocked_once"
        private const val KEY_HAS_AUTHORIZED_SITE_RULES = "key_wf_has_authorized_site_rules"
        private const val KEY_AUTHORIZED_SITE_BLOCKED = "key_wf_authorized_site_blocked"
        private const val KEY_AUTHORIZED_SITE_ALLOWED = "key_wf_authorized_site_allowed"
    }
}
