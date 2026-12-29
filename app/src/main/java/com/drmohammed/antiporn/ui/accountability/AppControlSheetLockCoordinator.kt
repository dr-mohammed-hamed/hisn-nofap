package com.drmohammed.antiporn.ui.accountability

import android.content.Context
import android.os.Bundle
import androidx.core.view.isVisible
import com.drmohammed.antiporn.appmanager.domain.ManagedAppOverview
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.databinding.BottomSheetAppControlBinding
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import org.json.JSONObject

/**
 * Coordinates durable lock handlers, saved pending drafts, weakening/strengthening
 * interception, schedule lock checks, and lock pill binding for [AppControlBottomSheet].
 */
internal class AppControlSheetLockCoordinator(
    private val viewModel: RemoteAppManagerViewModel,
    private val lockStore: SelfControlLockStore,
    private val optionLockHelper: SelfControlOptionLockHelper,
    private val guardianOptionLockHelper: GuardianOptionLockHelper,
    private val targetPackageName: String,
    private val onInstantSaveResult: (LocalInstantSaveOutcome) -> Unit,
    private val onShowQuickUnsuspendConfirm: (ManagedAppOverview) -> Unit,
    private val onResyncSheetUi: () -> Unit,
    private val onResyncDailyTimerUi: () -> Unit,
    private val onClearDraftAuth: (String) -> Unit,
    private val onExitRequested: () -> Unit
) {
    var pendingCooldownMinutes: Int? = null
    var pendingDailyMinutes: Int? = null
    var pendingMaxSessionMinutes: Int? = null
    var pendingScheduleJson: String? = null
    var pendingHasScheduleDraft: Boolean = false
    private val pendingWeakening = AppControlSheetWeakeningChainRegistrar.PendingWeakeningState()
    private var lastBoundPillSignature: String? = null

    fun setPendingWeakeningDaily(mins: Int?) = pendingWeakening.setDaily(mins)
    fun clearPendingWeakeningDaily() = pendingWeakening.clearDaily()
    fun setPendingWeakeningSession(mins: Int?) = pendingWeakening.setSession(mins)
    fun clearPendingWeakeningSession() = pendingWeakening.clearSession()
    fun clearPendingWeakeningSchedule() = pendingWeakening.clearSchedule()

    fun registerAndReattach(savedInstanceState: Bundle?) {
        pendingCooldownMinutes = savedInstanceState?.getInt(STATE_PENDING_COOLDOWN_MINUTES, -1)?.takeIf { it > 0 }
        pendingDailyMinutes = savedInstanceState?.getInt(STATE_PENDING_DAILY_MINUTES, -1)?.takeIf { it > 0 }
        pendingMaxSessionMinutes = savedInstanceState?.getInt(STATE_PENDING_MAX_SESSION_MINUTES, -1)?.takeIf { it > 0 }
        pendingScheduleJson = savedInstanceState?.getString(STATE_PENDING_SCHEDULE_JSON)
        pendingHasScheduleDraft = savedInstanceState?.getBoolean(STATE_PENDING_HAS_SCHEDULE_DRAFT, false) == true
        pendingWeakening.restoreFrom(savedInstanceState)

        optionLockHelper.observeLockStoreUpdates()
        AppControlSheetWeakeningChainRegistrar.registerAll(
            optionLockHelper = optionLockHelper,
            pending = pendingWeakening,
            viewModel = viewModel,
            targetPackageName = targetPackageName,
            onInstantSaveResult = onInstantSaveResult,
            onResyncSheetUi = onResyncSheetUi,
            onResyncDailyTimerUi = onResyncDailyTimerUi,
            onExitRequested = onExitRequested
        )
        optionLockHelper.registerSaveChainHandler(
            "req_sheet_unsuspend_$targetPackageName",
            SelfControlSection.APP_MANAGER
        ) {
            viewModel.uiState.value.allOverviews
                .firstOrNull { it.packageName == targetPackageName }
                ?.let(onShowQuickUnsuspendConfirm)
        }
        optionLockHelper.registerSaveChainExitHandler("req_sheet_unsuspend_$targetPackageName") {
            onExitRequested()
        }
        optionLockHelper.registerSaveChainHandler(
            "req_sheet_cooldown_$targetPackageName",
            SelfControlSection.APP_MANAGER
        ) {
            pendingCooldownMinutes?.let { mins ->
                pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, onInstantSaveResult)
            }
        }
        optionLockHelper.registerSaveChainDeniedHandler("req_sheet_cooldown_$targetPackageName") {
            pendingCooldownMinutes = null
        }
        optionLockHelper.registerSaveChainExitHandler("req_sheet_cooldown_$targetPackageName") {
            pendingCooldownMinutes = null
            onExitRequested()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_cooldown_$targetPackageName") {
            pendingCooldownMinutes?.let { mins ->
                pendingCooldownMinutes = null
                viewModel.commitLocalSessionCooldownMinutes(mins, onInstantSaveResult)
            }
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_cooldown_$targetPackageName") {
            pendingCooldownMinutes = null
            onResyncDailyTimerUi()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_daily_$targetPackageName") {
            pendingDailyMinutes?.let { mins ->
                pendingDailyMinutes = null
                viewModel.commitLocalDailyLimitMinutes(targetPackageName, mins, onInstantSaveResult)
            }
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_daily_$targetPackageName") {
            pendingDailyMinutes = null
            onResyncDailyTimerUi()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_session_$targetPackageName") {
            pendingMaxSessionMinutes?.let { mins ->
                pendingMaxSessionMinutes = null
                viewModel.commitLocalMaxSessionMinutes(targetPackageName, mins, onInstantSaveResult)
            }
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_session_$targetPackageName") {
            pendingMaxSessionMinutes = null
            onResyncDailyTimerUi()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_schedule_$targetPackageName") {
            if (pendingHasScheduleDraft) {
                val json = pendingScheduleJson
                pendingHasScheduleDraft = false
                pendingScheduleJson = null
                val windows = json?.let {
                    runCatching {
                        AppScheduleConfig.fromJson(JSONObject(it)).appSchedules[targetPackageName]
                    }.getOrNull()
                }.orEmpty()
                viewModel.commitLocalAppScheduleWindows(targetPackageName, windows, onInstantSaveResult)
            }
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_schedule_$targetPackageName") {
            pendingHasScheduleDraft = false
            pendingScheduleJson = null
            onResyncSheetUi()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_freeze_$targetPackageName") {
            onClearDraftAuth(LockTargetIds.appFreeze247(targetPackageName))
            viewModel.commitLocalFreeze247(targetPackageName, true, onInstantSaveResult)
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_freeze_$targetPackageName") {
            onResyncSheetUi()
        }
        optionLockHelper.registerSingleStrengthenHandler("req_sheet_strengthen_protect_$targetPackageName") {
            onClearDraftAuth(LockTargetIds.appProtect(targetPackageName))
            viewModel.commitLocalProtectedApp(targetPackageName, true, onInstantSaveResult)
        }
        optionLockHelper.registerSingleStrengthenDeniedHandler("req_sheet_strengthen_protect_$targetPackageName") {
            onResyncSheetUi()
        }
        optionLockHelper.reattachPendingUnlocks(savedInstanceState)
    }

    fun saveInstanceState(outState: Bundle) {
        pendingCooldownMinutes?.let { outState.putInt(STATE_PENDING_COOLDOWN_MINUTES, it) }
        pendingDailyMinutes?.let { outState.putInt(STATE_PENDING_DAILY_MINUTES, it) }
        pendingMaxSessionMinutes?.let { outState.putInt(STATE_PENDING_MAX_SESSION_MINUTES, it) }
        outState.putBoolean(STATE_PENDING_HAS_SCHEDULE_DRAFT, pendingHasScheduleDraft)
        pendingScheduleJson?.let { outState.putString(STATE_PENDING_SCHEDULE_JSON, it) }
        pendingWeakening.saveTo(outState)
        optionLockHelper.exportPendingUnlocks(outState)
    }

    fun interceptPerAppWeakening(
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        val state = viewModel.uiState.value
        val candidates = if (targetId.startsWith("opt:app:") || targetId == LockTargetIds.APP_SESSION_COOLDOWN) {
            linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
        } else {
            linkedSetOf(targetId)
        }
        val locked = if (state.isLocalMode) {
            candidates.filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }.toSet()
        } else {
            emptySet()
        }
        if (locked.isEmpty()) {
            onAllowed()
            return
        }
        onRevert()
        optionLockHelper.interceptSaveWithWeakeningDiff(
            weakenedTargetIds = locked,
            section = SelfControlSection.APP_MANAGER,
            requestKey = reqKey,
            onDenied = onRevert,
            onExitRequested = onExitRequested
        ) { onAllowed() }
    }

    fun interceptPerAppStrengthening(
        targetId: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        val state = viewModel.uiState.value
        if (!state.isLocalMode || !lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            onAllowed()
            return
        }
        optionLockHelper.interceptStrengtheningAction(
            targetId = targetId,
            section = SelfControlSection.APP_MANAGER,
            requestKey = reqKey,
            onDenied = onRevert,
            onAllowed = onAllowed
        )
    }

    fun interceptCurfewWeakening(
        packageName: String,
        reqKey: String,
        onRevert: () -> Unit,
        onAllowed: () -> Unit
    ) {
        interceptPerAppWeakening(
            targetId = LockTargetIds.appCurfewAllow(packageName),
            reqKey = reqKey,
            onRevert = onRevert,
            onAllowed = onAllowed
        )
    }

    fun applyScheduleWindowsWithLockCheck(
        packageName: String,
        updatedWindows: List<AppScheduleWindow>,
        onRevert: () -> Unit,
        onAccepted: () -> Unit
    ) {
        val state = viewModel.uiState.value
        val targetId = LockTargetIds.appSchedule(packageName)
        if (!state.isLocalMode) {
            viewModel.setAppScheduleWindows(packageName, updatedWindows)
            onAccepted()
            return
        }
        val base = state.currentPolicy
        val initBundle = base.copy(appScheduleConfig = base.appScheduleConfig.copy(appSchedules = state.initialAppSchedules))
        val draftMap = state.appSchedules.toMutableMap().apply {
            if (updatedWindows.isEmpty()) remove(packageName) else put(packageName, updatedWindows)
        }
        val draftBundle = base.copy(appScheduleConfig = base.appScheduleConfig.copy(appSchedules = draftMap))
        val isWeakening = targetId in PolicyWeakeningDiffEvaluator.evaluateAppControls(initBundle, draftBundle)
        val isStrengthening = !isWeakening &&
            targetId in PolicyWeakeningDiffEvaluator.evaluateAppControls(draftBundle, initBundle)
        val commitLocal = {
            viewModel.commitLocalAppScheduleWindows(packageName, updatedWindows) { outcome ->
                when (outcome.status) {
                    LocalInstantSaveStatus.SAVED, LocalInstantSaveStatus.NO_OP -> onAccepted()
                    LocalInstantSaveStatus.REJECTED_WITH_MESSAGE, LocalInstantSaveStatus.FAILED_PERSIST -> onRevert()
                }
                onInstantSaveResult(outcome)
            }
        }
        val lockedWeakeningTargets = if (isWeakening) {
            linkedSetOf(targetId, LockTargetIds.APP_UNFREEZE_GLOBAL)
                .filter { lockStore.isTargetEffectivelyLocked(it, state.currentPolicy) }
                .toSet()
        } else {
            emptySet()
        }
        if (lockedWeakeningTargets.isNotEmpty()) {
            onRevert()
            pendingWeakening.setSchedule(
                AppScheduleConfig(
                    appSchedules = mapOf(packageName to updatedWindows)
                ).toJson().toString()
            )
            optionLockHelper.interceptSaveWithWeakeningDiff(
                weakenedTargetIds = lockedWeakeningTargets,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_schedule_$packageName",
                onDenied = {
                    clearPendingWeakeningSchedule()
                    onRevert()
                },
                onExitRequested = {
                    clearPendingWeakeningSchedule()
                    onExitRequested()
                }
            ) {
                clearPendingWeakeningSchedule()
                commitLocal()
            }
        } else if (isStrengthening && lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)) {
            pendingHasScheduleDraft = true
            pendingScheduleJson = AppScheduleConfig(
                appSchedules = mapOf(packageName to updatedWindows)
            ).toJson().toString()
            optionLockHelper.interceptStrengtheningAction(
                targetId = targetId,
                section = SelfControlSection.APP_MANAGER,
                requestKey = "req_sheet_strengthen_schedule_$packageName",
                onDenied = {
                    pendingHasScheduleDraft = false
                    pendingScheduleJson = null
                    onRevert()
                },
                onAllowed = {
                    pendingHasScheduleDraft = false
                    pendingScheduleJson = null
                    commitLocal()
                }
            )
        } else {
            commitLocal()
        }
    }

    fun bindPerAppLockPills(
        ctx: Context,
        b: BottomSheetAppControlBinding,
        overview: ManagedAppOverview,
        state: RemoteAppManagerUiState
    ) {
        val pills: List<Triple<HisnLockPillView, String, Boolean>> = listOf(
            Triple(b.pillLockAppFreeze247, LockTargetIds.appFreeze247(overview.packageName), false),
            Triple(b.pillLockAppDailyTimer, LockTargetIds.appDailyTimer(overview.packageName), overview.isDailyLimitLockedByGuardian),
            Triple(b.pillLockAppSessionLimit, LockTargetIds.appSessionLimit(overview.packageName), overview.isDailyLimitLockedByGuardian),
            Triple(b.pillLockAppSchedule, LockTargetIds.appSchedule(overview.packageName), overview.isScheduleLockedByGuardian),
            Triple(b.pillLockAppCurfewAllow, LockTargetIds.appCurfewAllow(overview.packageName), false),
            Triple(b.pillLockAppProtect, LockTargetIds.appProtect(overview.packageName), false)
        )
        if (!state.isLocalMode) {
            val remoteSig = "remote|${overview.packageName}|${state.guardianLockedTargets.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"
            if (remoteSig == lastBoundPillSignature) return
            lastBoundPillSignature = remoteSig
            pills.forEach { (pill, targetId, _) ->
                guardianOptionLockHelper.attachTargetLockPill(
                    pill = pill,
                    targetId = targetId,
                    title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId),
                    isCompactIconOnly = true
                )
            }
            return
        }
        val sig = "${overview.packageName}|${overview.isDailyLimitLockedByGuardian}|${overview.isScheduleLockedByGuardian}"
        pills.forEach { (pill, targetId, guardianLocked) ->
            pill.isVisible = true
            val isLocked = guardianLocked || lockStore.isTargetEffectivelyLocked(targetId, state.currentPolicy)
            pill.alpha = if (isLocked) 1.0f else 0.45f
        }
        if (sig == lastBoundPillSignature) return
        lastBoundPillSignature = sig
        pills.forEach { (pill, targetId, guardianLocked) ->
            optionLockHelper.attachTargetLockPill(
                pill = pill,
                targetId = targetId,
                title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId),
                section = SelfControlSection.APP_MANAGER,
                isGuardianLocked = guardianLocked,
                isCompactIconOnly = true,
                hideWhenUnlocked = false
            )
        }
    }

    companion object {
        private const val STATE_PENDING_COOLDOWN_MINUTES = "state_pending_cooldown_minutes"
        private const val STATE_PENDING_DAILY_MINUTES = "state_pending_daily_minutes"
        private const val STATE_PENDING_MAX_SESSION_MINUTES = "state_pending_max_session_minutes"
        private const val STATE_PENDING_SCHEDULE_JSON = "state_pending_schedule_json"
        private const val STATE_PENDING_HAS_SCHEDULE_DRAFT = "state_pending_has_schedule_draft"
    }
}
