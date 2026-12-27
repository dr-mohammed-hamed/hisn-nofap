package com.drmohammed.antiporn.waqfa.ui.settings

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityWaqfaSettingsBinding
import com.drmohammed.antiporn.ui.accountability.GuardianOptionLockHelper
import com.drmohammed.antiporn.ui.control.gate.LocalAccessResult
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
import com.drmohammed.antiporn.waqfa.model.WaqfaConfig
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Encapsulates Self-Control v3 per-option lock pills, weakening intercepts,
 * draft authorization snapshots, and save-time weakening diff gating for [WaqfaSettingsActivity].
 */
internal class WaqfaOptionLockDelegate(
    private val activity: AppCompatActivity,
    private val lockStore: SelfControlLockStore,
    selfControlGuard: SelfControlGuard,
    private val isRemote: Boolean,
    private val guardianModeProvider: (String) -> GuardianTargetLockMode? = { null },
    private val onGuardianModeSelected: (String, GuardianTargetLockMode?) -> Unit = { _, _ -> }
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
        currentModeProvider = guardianModeProvider,
        onModeSelected = onGuardianModeSelected
    )

    private val authorizedInDraft = mutableSetOf<String>()
    private var authorizedAppsSnapshot: Set<String>? = null

    fun ensureLocalAccessPermitted(): Boolean {
        if (isRemote) return true
        val accessResult = SelfControlAccessGateRegistry.checkLocalSectionAccess(
            activity,
            SelfControlSection.WAQFA
        )
        if (accessResult != LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(activity, accessResult)
            activity.finish()
            return false
        }
        return true
    }

    fun startObservingAndReattach(
        savedInstanceState: Bundle?,
        onSaveExitRequested: () -> Unit = { activity.finish() },
        onSaveChainAllowed: () -> Unit
    ) {
        if (isRemote) return
        savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let {
            authorizedInDraft.addAll(it)
        }
        savedInstanceState?.getStringArrayList(KEY_AUTHORIZED_APPS_SNAPSHOT)?.let {
            authorizedAppsSnapshot = it.toSet()
        }
        optionLockHelper.observeLockStoreUpdates()
        optionLockHelper.registerSaveChainHandler(
            REQ_UNLOCK_WAQFA_SAVE,
            SelfControlSection.WAQFA,
            onSaveChainAllowed
        )
        optionLockHelper.registerSaveChainExitHandler(
            REQ_UNLOCK_WAQFA_SAVE,
            onSaveExitRequested
        )
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
    }

    fun exportPendingUnlocks(outState: Bundle) {
        if (!isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
            authorizedAppsSnapshot?.let { snapshot ->
                outState.putStringArrayList(KEY_AUTHORIZED_APPS_SNAPSHOT, ArrayList(snapshot))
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

    fun bindOptionLocks(binding: ActivityWaqfaSettingsBinding) {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            binding.pillLockWaqfaMaster to LockTargetIds.WAQFA_MASTER,
            binding.pillLockWaqfaApps to LockTargetIds.WAQFA_APPS,
            binding.pillLockWaqfaPauseMode to LockTargetIds.WAQFA_PAUSE_MODE,
            binding.pillLockWaqfaProgressiveDelay to LockTargetIds.WAQFA_PROGRESSIVE_DELAY,
            binding.pillLockWaqfaReasonRequired to LockTargetIds.WAQFA_REASON_REQUIRED,
            binding.sectionWaqfaDurations.pillLockWaqfaCustomDuration to LockTargetIds.WAQFA_CUSTOM_DURATION,
            binding.pillLockWaqfaOpenSession to LockTargetIds.WAQFA_OPEN_SESSION,
            binding.sectionWaqfaTimeoutReaction.pillLockWaqfaReactionCooldown to LockTargetIds.WAQFA_REACTION_COOLDOWN
        )
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = binding.toolbar,
                pageTargetId = LockTargetIds.PAGE_WAQFA,
                pageTitle = activity.getString(R.string.lock_target_page_waqfa)
            )
            controlPills.forEach { (pill, targetId) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(activity, targetId),
                    isCompactIconOnly = true
                )
            }
            return
        }
        optionLockHelper.bindToolbarPageLock(
            toolbar = binding.toolbar,
            pageTargetId = LockTargetIds.PAGE_WAQFA,
            pageTitle = activity.getString(R.string.lock_target_page_waqfa),
            section = SelfControlSection.WAQFA
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(activity, targetId),
                section = SelfControlSection.WAQFA,
                isCompactIconOnly = true
            )
        }
    }

    fun markStrengthened(targetId: String) {
        authorizedInDraft.remove(targetId)
    }

    fun clearAllDraftAuthorizations() {
        authorizedInDraft.clear()
        authorizedAppsSnapshot = null
    }

    fun interceptSwitchWeakening(
        toggle: MaterialSwitch,
        revertTo: Boolean,
        targetId: String,
        reqKey: String,
        setSwitchSilently: (MaterialSwitch, Boolean) -> Unit,
        onAllowed: () -> Unit
    ) {
        val currentPolicy = PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
        if (isRemote || targetId in authorizedInDraft || !lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)) {
            onAllowed()
            return
        }
        setSwitchSilently(toggle, revertTo)
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.WAQFA,
            requestKey = reqKey
        ) {
            authorizedInDraft += targetId
            onAllowed()
        }
    }

    fun interceptAppSelection(
        initialConfig: WaqfaConfig?,
        targets: Set<String>,
        onAllowed: () -> Unit
    ) {
        val appsWeakened = !isRemote && initialConfig != null &&
            initialConfig.targetPackages.any { it !in targets }
        val appsSnapshot = authorizedAppsSnapshot
        val coveredBySnapshot = appsSnapshot != null &&
            targets.containsAll(appsSnapshot)
        val currentPolicy = PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
        if (appsWeakened && !coveredBySnapshot &&
            lockStore.isTargetEffectivelyLocked(LockTargetIds.WAQFA_APPS, currentPolicy)
        ) {
            optionLockHelper.interceptWeakeningAction(
                targetId = LockTargetIds.WAQFA_APPS,
                section = SelfControlSection.WAQFA,
                requestKey = REQ_UNLOCK_WAQFA_APPS
            ) {
                authorizedAppsSnapshot = targets.toSet()
                onAllowed()
            }
        } else {
            if (!appsWeakened) {
                authorizedAppsSnapshot = null
            }
            onAllowed()
        }
    }

    fun interceptSaveIfWeakened(
        initialConfig: WaqfaConfig?,
        currentConfig: WaqfaConfig,
        onAllAllowed: () -> Unit
    ) {
        if (isRemote || initialConfig == null) {
            onAllAllowed()
            return
        }
        val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateWaqfa(initialConfig, currentConfig)
        val weakened = rawWeakened.toMutableSet()
        weakened.removeAll(authorizedInDraft)
        val appsSnapshot = authorizedAppsSnapshot
        if (LockTargetIds.WAQFA_APPS in weakened &&
            appsSnapshot != null &&
            currentConfig.targetPackages.containsAll(appsSnapshot)
        ) {
            weakened.remove(LockTargetIds.WAQFA_APPS)
        }
        val strengthened = PolicyWeakeningDiffEvaluator.evaluateWaqfa(currentConfig, initialConfig) - rawWeakened
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            onAllAllowed()
            return
        }
        val summaries = buildChangeSummaries(initialConfig, currentConfig, weakened)
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.WAQFA,
            requestKey = REQ_UNLOCK_WAQFA_SAVE,
            targetChangeSummaries = summaries,
            strengthenedTargetIds = strengthened,
            onExitRequested = { activity.finish() },
            onAllAllowed = onAllAllowed
        )
    }

    private fun buildChangeSummaries(
        initial: WaqfaConfig,
        current: WaqfaConfig,
        weakened: Set<String>
    ): Map<String, String> = buildMap {
        if (LockTargetIds.WAQFA_APPS in weakened) {
            val removed = initial.targetPackages.count { it !in current.targetPackages }
            if (removed > 0) {
                val before = initial.targetPackages.size
                val after = current.targetPackages.size
                put(LockTargetIds.WAQFA_APPS, if (before != after) "$before → $after" else "-$removed")
            }
        }
        if (LockTargetIds.WAQFA_MASTER in weakened && initial.isEnabled && !current.isEnabled) {
            put(
                LockTargetIds.WAQFA_MASTER,
                "${activity.getString(R.string.self_control_status_enabled)} → ${activity.getString(R.string.waqfa_card_status_inactive)}"
            )
        }
    }

    companion object {
        const val REQ_UNLOCK_WAQFA_MASTER = "req_waqfa_unlock_master"
        const val REQ_UNLOCK_WAQFA_APPS = "req_waqfa_unlock_apps"
        const val REQ_UNLOCK_WAQFA_PROGRESSIVE = "req_waqfa_unlock_progressive"
        const val REQ_UNLOCK_WAQFA_REASON = "req_waqfa_unlock_reason"
        const val REQ_UNLOCK_WAQFA_CUSTOM_DUR = "req_waqfa_unlock_custom_dur"
        const val REQ_UNLOCK_WAQFA_OPEN_SESSION = "req_waqfa_unlock_open_session"
        const val REQ_UNLOCK_WAQFA_SAVE = "req_waqfa_unlock_save"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_waqfa_authorized_in_draft"
        private const val KEY_AUTHORIZED_APPS_SNAPSHOT = "key_waqfa_authorized_apps_snapshot"
    }
}
