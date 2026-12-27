package com.drmohammed.antiporn.ui.control.other

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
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
import com.google.android.material.appbar.MaterialToolbar

/**
 * Encapsulates Self-Control v3 per-option lock pills, weakening intercepts,
 * draft authorization snapshots, and save-time weakening diff gating for [OtherSettingsActivity].
 */
internal class OtherSettingsOptionLockDelegate(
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

    fun ensureLocalAccessPermitted(): Boolean {
        if (isRemote) return true
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(
            activity,
            SelfControlSection.OTHER_SETTINGS
        )
        if (result != LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(activity, result)
            activity.finish()
            return false
        }
        return true
    }

    fun startObservingAndReattach(
        savedInstanceState: Bundle?,
        onSingleTargetAllowed: (targetId: String) -> Unit,
        onSaveChainAllowed: () -> Unit,
        onSaveChainExitRequested: () -> Unit = { activity.finish() },
        onSingleStrengthenAllowed: (targetId: String) -> Unit = {},
        onSingleStrengthenDenied: (targetId: String) -> Unit = {}
    ) {
        if (isRemote) return
        optionLockHelper.observeLockStoreUpdates()
        SINGLE_UNLOCK_ROUTES.forEach { (reqKey, targetId) ->
            optionLockHelper.registerSingleUnlockHandler(reqKey, targetId) {
                authorizedInDraft += targetId
                onSingleTargetAllowed(targetId)
            }
        }
        SINGLE_STRENGTHEN_ROUTES.forEach { (reqKey, targetId) ->
            optionLockHelper.registerSingleStrengthenHandler(reqKey) {
                markStrengthened(targetId)
                onSingleStrengthenAllowed(targetId)
            }
            optionLockHelper.registerSingleStrengthenDeniedHandler(reqKey) {
                onSingleStrengthenDenied(targetId)
            }
        }
        optionLockHelper.registerSaveChainHandler(
            REQ_UNLOCK_OTHER_SAVE,
            SelfControlSection.OTHER_SETTINGS,
            onSaveChainAllowed
        )
        optionLockHelper.registerSaveChainExitHandler(
            REQ_UNLOCK_OTHER_SAVE,
            onSaveChainExitRequested
        )
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
        restoreDraftAuthState(savedInstanceState)
    }

    fun saveDraftAuthState(outState: Bundle) {
        if (!isRemote && authorizedInDraft.isNotEmpty()) {
            outState.putStringArrayList(KEY_AUTHORIZED_IN_DRAFT, ArrayList(authorizedInDraft))
        }
    }

    fun restoreDraftAuthState(savedInstanceState: Bundle?) {
        if (isRemote || savedInstanceState == null) return
        savedInstanceState.getStringArrayList(KEY_AUTHORIZED_IN_DRAFT)?.let { saved ->
            authorizedInDraft.addAll(saved)
        }
    }

    fun exportPendingUnlocks(outState: Bundle) {
        if (!isRemote) {
            optionLockHelper.exportPendingUnlocks(outState)
            saveDraftAuthState(outState)
        }
    }

    fun refreshAllAttachedPills() {
        if (isRemote) {
            guardianOptionLockHelper.refreshAllAttachedPills()
        } else {
            optionLockHelper.refreshAllAttachedPills()
        }
    }

    fun bindOptionLocks(toolbar: MaterialToolbar) {
        val controlPills: List<Pair<HisnLockPillView, String>> = listOf(
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherDateTime) to LockTargetIds.OTHER_DATETIME,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherTimezone) to LockTargetIds.OTHER_TIMEZONE,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherClearData) to LockTargetIds.OTHER_CLEAR_DATA,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherDualApps) to LockTargetIds.OTHER_DUAL_APPS,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherTethering) to LockTargetIds.OTHER_TETHERING,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherKeepAlive) to LockTargetIds.OTHER_KEEP_ALIVE,
            activity.findViewById<HisnLockPillView>(R.id.pillLockOtherRecentsGuard) to LockTargetIds.OTHER_RECENTS_GUARD
        )
        if (isRemote) {
            guardianOptionLockHelper.bindToolbarPageLock(
                toolbar = toolbar,
                pageTargetId = LockTargetIds.PAGE_OTHER_SETTINGS,
                pageTitle = activity.getString(R.string.lock_target_page_other_settings)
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
            toolbar = toolbar,
            pageTargetId = LockTargetIds.PAGE_OTHER_SETTINGS,
            pageTitle = activity.getString(R.string.lock_target_page_other_settings),
            section = SelfControlSection.OTHER_SETTINGS
        )
        controlPills.forEach { (pill, targetId) ->
            pill.isVisible = true
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(activity, targetId),
                section = SelfControlSection.OTHER_SETTINGS,
                isCompactIconOnly = true
            )
        }
    }

    fun markStrengthened(targetId: String) {
        authorizedInDraft.remove(targetId)
    }

    fun clearAllDraftAuthorizations() {
        authorizedInDraft.clear()
    }

    fun interceptSingleWeakening(
        initialPolicy: DevicePolicyBundle,
        candidatePolicy: DevicePolicyBundle,
        targetId: String,
        reqKey: String,
        onRevertUi: () -> Unit,
        onAllowed: () -> Unit
    ) {
        if (isRemote) {
            onAllowed()
            return
        }
        val weakened = PolicyWeakeningDiffEvaluator.evaluateOtherSettings(initialPolicy, candidatePolicy)
        if (targetId !in weakened) {
            onAllowed()
            return
        }
        val currentPolicy = PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
        if (targetId in authorizedInDraft || !lockStore.isTargetEffectivelyLocked(targetId, currentPolicy)) {
            onAllowed()
            return
        }
        onRevertUi()
        optionLockHelper.interceptWeakeningAction(
            targetId = targetId,
            section = SelfControlSection.OTHER_SETTINGS,
            requestKey = reqKey
        ) {
            authorizedInDraft += targetId
            onAllowed()
        }
    }

    fun interceptSingleStrengthening(
        targetId: String,
        reqKey: String,
        onRevertUi: () -> Unit,
        onAllowed: () -> Unit
    ) {
        if (isRemote) {
            onAllowed()
            return
        }
        optionLockHelper.interceptStrengtheningAction(
            targetId = targetId,
            section = SelfControlSection.OTHER_SETTINGS,
            requestKey = reqKey,
            onDenied = onRevertUi
        ) {
            markStrengthened(targetId)
            onAllowed()
        }
    }

    fun interceptSaveIfWeakened(
        initialPolicy: DevicePolicyBundle,
        draftPolicy: DevicePolicyBundle,
        onAllAllowed: () -> Unit
    ) {
        if (isRemote) {
            onAllAllowed()
            return
        }
        val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateOtherSettings(initialPolicy, draftPolicy)
        val weakened = rawWeakened.toMutableSet().apply { removeAll(authorizedInDraft) }
        val strengthened = PolicyWeakeningDiffEvaluator.evaluateOtherSettings(draftPolicy, initialPolicy) - rawWeakened
        if (weakened.isEmpty() && strengthened.isEmpty()) {
            onAllAllowed()
            return
        }
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = weakened,
            section = SelfControlSection.OTHER_SETTINGS,
            requestKey = REQ_UNLOCK_OTHER_SAVE,
            strengthenedTargetIds = strengthened,
            onExitRequested = { activity.finish() },
            onAllAllowed = onAllAllowed
        )
    }

    companion object {
        const val REQ_UNLOCK_OTHER_DATETIME = "req_other_unlock_datetime"
        const val REQ_UNLOCK_OTHER_TIMEZONE = "req_other_unlock_timezone"
        const val REQ_UNLOCK_OTHER_CLEAR_DATA = "req_other_unlock_clear_data"
        const val REQ_UNLOCK_OTHER_DUAL_APPS = "req_other_unlock_dual_apps"
        const val REQ_UNLOCK_OTHER_TETHERING = "req_other_unlock_tethering"
        const val REQ_UNLOCK_OTHER_KEEP_ALIVE = "req_other_unlock_keep_alive"
        const val REQ_UNLOCK_OTHER_RECENTS_GUARD = "req_other_unlock_recents_guard"
        const val REQ_STRENGTHEN_OTHER_DATETIME = "req_other_strengthen_datetime"
        const val REQ_STRENGTHEN_OTHER_CLEAR_DATA = "req_other_strengthen_clear_data"
        const val REQ_STRENGTHEN_OTHER_DUAL_APPS = "req_other_strengthen_dual_apps"
        const val REQ_STRENGTHEN_OTHER_TETHERING = "req_other_strengthen_tethering"
        const val REQ_STRENGTHEN_OTHER_KEEP_ALIVE = "req_other_strengthen_keep_alive"
        const val REQ_STRENGTHEN_OTHER_RECENTS_GUARD = "req_other_strengthen_recents_guard"
        const val REQ_UNLOCK_OTHER_SAVE = "req_other_unlock_save"
        private const val KEY_AUTHORIZED_IN_DRAFT = "key_other_authorized_in_draft"

        private val SINGLE_UNLOCK_ROUTES: List<Pair<String, String>> = listOf(
            REQ_UNLOCK_OTHER_DATETIME to LockTargetIds.OTHER_DATETIME,
            REQ_UNLOCK_OTHER_TIMEZONE to LockTargetIds.OTHER_TIMEZONE,
            REQ_UNLOCK_OTHER_CLEAR_DATA to LockTargetIds.OTHER_CLEAR_DATA,
            REQ_UNLOCK_OTHER_DUAL_APPS to LockTargetIds.OTHER_DUAL_APPS,
            REQ_UNLOCK_OTHER_TETHERING to LockTargetIds.OTHER_TETHERING,
            REQ_UNLOCK_OTHER_KEEP_ALIVE to LockTargetIds.OTHER_KEEP_ALIVE,
            REQ_UNLOCK_OTHER_RECENTS_GUARD to LockTargetIds.OTHER_RECENTS_GUARD
        )

        private val SINGLE_STRENGTHEN_ROUTES: List<Pair<String, String>> = listOf(
            REQ_STRENGTHEN_OTHER_DATETIME to LockTargetIds.OTHER_DATETIME,
            REQ_STRENGTHEN_OTHER_CLEAR_DATA to LockTargetIds.OTHER_CLEAR_DATA,
            REQ_STRENGTHEN_OTHER_DUAL_APPS to LockTargetIds.OTHER_DUAL_APPS,
            REQ_STRENGTHEN_OTHER_TETHERING to LockTargetIds.OTHER_TETHERING,
            REQ_STRENGTHEN_OTHER_KEEP_ALIVE to LockTargetIds.OTHER_KEEP_ALIVE,
            REQ_STRENGTHEN_OTHER_RECENTS_GUARD to LockTargetIds.OTHER_RECENTS_GUARD
        )
    }
}
