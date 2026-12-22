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
        onSaveChainAllowed: () -> Unit
    ) {
        if (isRemote) return
        optionLockHelper.observeLockStoreUpdates()
        optionLockHelper.registerSaveChainHandler(
            REQ_UNLOCK_WAQFA_SAVE,
            SelfControlSection.WAQFA,
            onSaveChainAllowed
        )
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
    }

    fun exportPendingUnlocks(outState: Bundle) {
        if (!isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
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
            binding.sectionWaqfaDurations.pillLockWaqfaOpenSession to LockTargetIds.WAQFA_OPEN_SESSION,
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
        val coveredBySnapshot = authorizedAppsSnapshot != null &&
            targets.containsAll(authorizedAppsSnapshot!!)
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
        val weakened = PolicyWeakeningDiffEvaluator.evaluateWaqfa(initialConfig, currentConfig).toMutableSet()
        weakened.removeAll(authorizedInDraft)
        if (LockTargetIds.WAQFA_APPS in weakened &&
            authorizedAppsSnapshot != null &&
            currentConfig.targetPackages.containsAll(authorizedAppsSnapshot!!)
        ) {
            weakened.remove(LockTargetIds.WAQFA_APPS)
        }
        if (weakened.isEmpty()) {
            onAllAllowed()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.WAQFA,
            requestKey = REQ_UNLOCK_WAQFA_SAVE,
            onAllAllowed = onAllAllowed
        )
    }

    companion object {
        const val REQ_UNLOCK_WAQFA_MASTER = "req_waqfa_unlock_master"
        const val REQ_UNLOCK_WAQFA_APPS = "req_waqfa_unlock_apps"
        const val REQ_UNLOCK_WAQFA_PROGRESSIVE = "req_waqfa_unlock_progressive"
        const val REQ_UNLOCK_WAQFA_REASON = "req_waqfa_unlock_reason"
        const val REQ_UNLOCK_WAQFA_CUSTOM_DUR = "req_waqfa_unlock_custom_dur"
        const val REQ_UNLOCK_WAQFA_OPEN_SESSION = "req_waqfa_unlock_open_session"
        const val REQ_UNLOCK_WAQFA_SAVE = "req_waqfa_unlock_save"
    }
}
