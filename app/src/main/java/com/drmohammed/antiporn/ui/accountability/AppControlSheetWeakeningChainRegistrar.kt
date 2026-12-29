package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import com.drmohammed.antiporn.core.model.AppScheduleConfig
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlOptionLockHelper
import org.json.JSONObject

/**
 * Registers durable save-chain handlers and persists pending weakening drafts (surviving
 * rotation and process death) for all per-app weakening paths in [AppControlBottomSheet].
 */
internal object AppControlSheetWeakeningChainRegistrar {

    private const val KEY_HAS_WEAK_DAILY = "state_pending_has_weak_daily"
    private const val KEY_WEAK_DAILY_MINS = "state_pending_weak_daily_mins"
    private const val KEY_HAS_WEAK_SESSION = "state_pending_has_weak_session"
    private const val KEY_WEAK_SESSION_MINS = "state_pending_weak_session_mins"
    private const val KEY_HAS_WEAK_SCHEDULE = "state_pending_has_weak_schedule"
    private const val KEY_WEAK_SCHEDULE_JSON = "state_pending_weak_schedule_json"

    class PendingWeakeningState {
        var hasDaily: Boolean = false
        var dailyMinutes: Int? = null
        var hasSession: Boolean = false
        var sessionMinutes: Int? = null
        var hasSchedule: Boolean = false
        var scheduleJson: String? = null

        fun setDaily(mins: Int?) { hasDaily = true; dailyMinutes = mins }
        fun clearDaily() { hasDaily = false; dailyMinutes = null }
        fun setSession(mins: Int?) { hasSession = true; sessionMinutes = mins }
        fun clearSession() { hasSession = false; sessionMinutes = null }
        fun setSchedule(json: String?) { hasSchedule = true; scheduleJson = json }
        fun clearSchedule() { hasSchedule = false; scheduleJson = null }

        fun restoreFrom(bundle: Bundle?) {
            hasDaily = bundle?.getBoolean(KEY_HAS_WEAK_DAILY, false) == true
            dailyMinutes = if (hasDaily) bundle?.getInt(KEY_WEAK_DAILY_MINS, -1)?.takeIf { it > 0 } else null
            hasSession = bundle?.getBoolean(KEY_HAS_WEAK_SESSION, false) == true
            sessionMinutes = if (hasSession) bundle?.getInt(KEY_WEAK_SESSION_MINS, -1)?.takeIf { it > 0 } else null
            hasSchedule = bundle?.getBoolean(KEY_HAS_WEAK_SCHEDULE, false) == true
            scheduleJson = bundle?.getString(KEY_WEAK_SCHEDULE_JSON)
        }

        fun saveTo(outState: Bundle) {
            outState.putBoolean(KEY_HAS_WEAK_DAILY, hasDaily)
            outState.putInt(KEY_WEAK_DAILY_MINS, dailyMinutes ?: -1)
            outState.putBoolean(KEY_HAS_WEAK_SESSION, hasSession)
            outState.putInt(KEY_WEAK_SESSION_MINS, sessionMinutes ?: -1)
            outState.putBoolean(KEY_HAS_WEAK_SCHEDULE, hasSchedule)
            scheduleJson?.let { outState.putString(KEY_WEAK_SCHEDULE_JSON, it) }
        }
    }

    fun registerAll(
        optionLockHelper: SelfControlOptionLockHelper,
        pending: PendingWeakeningState,
        viewModel: RemoteAppManagerViewModel,
        targetPackageName: String,
        onInstantSaveResult: (LocalInstantSaveOutcome) -> Unit,
        onResyncSheetUi: () -> Unit,
        onResyncDailyTimerUi: () -> Unit,
        onExitRequested: () -> Unit
    ) {
        val section = SelfControlSection.APP_MANAGER

        register(optionLockHelper, section, "req_sheet_daily_$targetPackageName", onDenied = {
            pending.clearDaily()
            onResyncDailyTimerUi()
        }, onExit = {
            pending.clearDaily()
            onExitRequested()
        }) {
            if (pending.hasDaily) {
                val mins = pending.dailyMinutes
                pending.clearDaily()
                viewModel.commitLocalDailyLimitMinutes(targetPackageName, mins, onInstantSaveResult)
            }
        }

        register(optionLockHelper, section, "req_sheet_session_$targetPackageName", onDenied = {
            pending.clearSession()
            onResyncDailyTimerUi()
        }, onExit = {
            pending.clearSession()
            onExitRequested()
        }) {
            if (pending.hasSession) {
                val mins = pending.sessionMinutes
                pending.clearSession()
                viewModel.commitLocalMaxSessionMinutes(targetPackageName, mins, onInstantSaveResult)
            }
        }

        register(optionLockHelper, section, "req_sheet_schedule_$targetPackageName", onDenied = {
            pending.clearSchedule()
            onResyncSheetUi()
        }, onExit = {
            pending.clearSchedule()
            onExitRequested()
        }) {
            if (pending.hasSchedule) {
                val json = pending.scheduleJson
                pending.clearSchedule()
                val windows = json?.let {
                    runCatching {
                        AppScheduleConfig.fromJson(JSONObject(it)).appSchedules[targetPackageName]
                    }.getOrNull()
                }.orEmpty()
                viewModel.commitLocalAppScheduleWindows(targetPackageName, windows, onInstantSaveResult)
            }
        }

        register(optionLockHelper, section, "req_sheet_freeze_$targetPackageName", onResyncSheetUi, onExitRequested) {
            viewModel.commitLocalFreeze247(targetPackageName, false, onInstantSaveResult)
        }
        register(optionLockHelper, section, "req_sheet_protect_$targetPackageName", onResyncSheetUi, onExitRequested) {
            viewModel.commitLocalProtectedApp(targetPackageName, false, onInstantSaveResult)
        }
        register(optionLockHelper, section, "req_sheet_curfew_allow_$targetPackageName", onResyncSheetUi, onExitRequested) {
            viewModel.commitLocalCurfewWhitelist(targetPackageName, true, onInstantSaveResult)
        }
        register(optionLockHelper, section, "req_sheet_curfew_net_$targetPackageName", onResyncSheetUi, onExitRequested) {
            viewModel.commitLocalCurfewVpnBypass(targetPackageName, true, onInstantSaveResult)
        }
    }

    private fun register(
        helper: SelfControlOptionLockHelper,
        section: SelfControlSection,
        requestKey: String,
        onDenied: () -> Unit,
        onExit: () -> Unit,
        onAllowed: () -> Unit
    ) {
        helper.registerSaveChainHandler(requestKey, section, onAllowed)
        helper.registerSaveChainDeniedHandler(requestKey, onDenied)
        helper.registerSaveChainExitHandler(requestKey, onExit)
    }
}
