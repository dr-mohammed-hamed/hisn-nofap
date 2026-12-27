package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import com.drmohammed.antiporn.core.model.AppScheduleWindow
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.NewInstallFreezeConfig
import com.drmohammed.antiporn.core.policy.NewInstallFreezeEvaluator
import com.drmohammed.antiporn.ui.control.gate.engine.PolicyWeakeningDiffEvaluator
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import org.json.JSONObject
import timber.log.Timber

/**
 * Tracks draft lock authorizations and computes unverified weakened/strengthened targets
 * before saving local changes in [RemoteAppManagerActivity].
 */
internal class RemoteAppManagerDraftAuthTracker {
    private val authorizedTargetsInDraft = mutableSetOf<String>()
    private val authorizedDailyLimits = mutableMapOf<String, Int?>()
    private val authorizedSessionLimits = mutableMapOf<String, Int?>()
    private val authorizedSchedules = mutableMapOf<String, List<AppScheduleWindow>>()
    private val authorizedCurfewStates = mutableMapOf<String, Pair<Boolean, Boolean>>()
    var pendingNewInstallFreezeConfigJson: String? = null
    private var authorizedNewInstallFreezeConfigJson: String? = null

    fun restoreState(savedInstanceState: Bundle?) {
        pendingNewInstallFreezeConfigJson = savedInstanceState?.getString(STATE_PENDING_NEW_INSTALL_FREEZE)
        authorizedNewInstallFreezeConfigJson = savedInstanceState?.getString(STATE_AUTHORIZED_NEW_INSTALL_FREEZE)
    }

    fun saveState(outState: Bundle) {
        outState.putString(STATE_PENDING_NEW_INSTALL_FREEZE, pendingNewInstallFreezeConfigJson)
        outState.putString(STATE_AUTHORIZED_NEW_INSTALL_FREEZE, authorizedNewInstallFreezeConfigJson)
    }

    fun isTargetAuthorizedInDraft(targetId: String): Boolean = targetId in authorizedTargetsInDraft

    fun clearTargetAuthorizedInDraft(targetId: String) {
        when {
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_DAILY_TIMER) ->
                authorizedDailyLimits.remove(extractAppPackage(targetId, SUFFIX_DAILY_TIMER))
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SESSION_LIMIT) ->
                authorizedSessionLimits.remove(extractAppPackage(targetId, SUFFIX_SESSION_LIMIT))
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SCHEDULE) ->
                authorizedSchedules.remove(extractAppPackage(targetId, SUFFIX_SCHEDULE))
            targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_CURFEW_ALLOW) ->
                authorizedCurfewStates.remove(extractAppPackage(targetId, SUFFIX_CURFEW_ALLOW))
            targetId == LockTargetIds.APP_NEW_INSTALLS -> {
                authorizedNewInstallFreezeConfigJson = null
                authorizedTargetsInDraft.remove(targetId)
            }
            else -> authorizedTargetsInDraft.remove(targetId)
        }
    }

    fun isDailyLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedDailyLimits.containsKey(packageName)) return false
        val authorized = authorizedDailyLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
    }

    fun isSessionLimitAuthorized(packageName: String, desiredMinutes: Int?): Boolean {
        if (!authorizedSessionLimits.containsKey(packageName)) return false
        val authorized = authorizedSessionLimits[packageName]
        return authorized == null || (desiredMinutes != null && desiredMinutes <= authorized)
    }

    fun isScheduleAuthorized(
        packageName: String,
        desiredWindows: List<AppScheduleWindow>,
        basePolicy: DevicePolicyBundle
    ): Boolean {
        val authorizedWindows = authorizedSchedules[packageName] ?: return false
        val authBundle = basePolicy.copy(
            appScheduleConfig = basePolicy.appScheduleConfig.copy(
                isEnabled = true,
                appSchedules = mapOf(packageName to authorizedWindows)
            )
        )
        val desiredBundle = basePolicy.copy(
            appScheduleConfig = basePolicy.appScheduleConfig.copy(
                isEnabled = true,
                appSchedules = if (desiredWindows.isEmpty()) emptyMap() else mapOf(packageName to desiredWindows)
            )
        )
        return LockTargetIds.appSchedule(packageName) !in
            PolicyWeakeningDiffEvaluator.evaluateAppControls(authBundle, desiredBundle)
    }

    fun isCurfewStateAuthorized(
        packageName: String,
        desiredWhitelist: Boolean,
        desiredVpnBypass: Boolean
    ): Boolean {
        val authorized = authorizedCurfewStates[packageName] ?: return false
        val whitelistCovered = !desiredWhitelist || authorized.first
        val bypassCovered = !desiredVpnBypass || authorized.second
        return whitelistCovered && bypassCovered
    }

    fun parseFreezeConfigJson(raw: String?, contextLabel: String): NewInstallFreezeConfig? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            NewInstallFreezeConfig.fromJson(JSONObject(raw))
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed parsing NewInstallFreezeConfig JSON (%s)", contextLabel)
        }.getOrNull()
    }

    private fun isNewInstallFreezeConfigAuthorized(desired: NewInstallFreezeConfig): Boolean {
        val authorized = parseFreezeConfigJson(authorizedNewInstallFreezeConfigJson, "authorized") ?: return false
        return !NewInstallFreezeEvaluator.isWeakening(authorized, desired)
    }

    fun clearAll() {
        authorizedTargetsInDraft.clear()
        authorizedDailyLimits.clear()
        authorizedSessionLimits.clear()
        authorizedSchedules.clear()
        authorizedCurfewStates.clear()
        pendingNewInstallFreezeConfigJson = null
        authorizedNewInstallFreezeConfigJson = null
    }

    fun computeUnverifiedWeakenedAndStrengthenedTargets(
        state: RemoteAppManagerUiState
    ): Pair<Set<String>, Set<String>> {
        val base = state.currentPolicy
        val initialBundle = base.copy(
            lockNewInstallsUntilApproved = state.initialLockNewInstalls,
            newInstallFreezeConfig = state.initialNewInstallFreezeConfig,
            customBlacklistPackages = state.initialBlacklist,
            protectedAppPackages = state.initialProtectedApps,
            customCurfewWhitelistPackages = state.initialCurfewWhitelist,
            curfewVpnBypassPackages = state.initialCurfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.initialAppTimersMinutes,
                maxSessionMinutes = state.initialMaxSessionMinutes,
                sessionCooldownMinutes = state.initialSessionCooldownMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(appSchedules = state.initialAppSchedules)
        )
        val draftBundle = base.copy(
            lockNewInstallsUntilApproved = state.lockNewInstallsUntilApproved,
            newInstallFreezeConfig = state.newInstallFreezeConfig,
            customBlacklistPackages = state.customBlacklist,
            protectedAppPackages = state.protectedApps,
            customCurfewWhitelistPackages = state.customCurfewWhitelist,
            curfewVpnBypassPackages = state.curfewVpnBypass,
            appTimerConfig = base.appTimerConfig.copy(
                dailyLimitsMinutes = state.appTimersMinutes,
                maxSessionMinutes = state.maxSessionMinutes,
                sessionCooldownMinutes = state.sessionCooldownMinutes
            ),
            appScheduleConfig = base.appScheduleConfig.copy(appSchedules = state.appSchedules)
        )
        val rawWeakened = PolicyWeakeningDiffEvaluator.evaluateAppControls(initialBundle, draftBundle)
        val weakened = rawWeakened.toMutableSet()
        val addedCurfewAllow = (state.customCurfewWhitelist - state.initialCurfewWhitelist) +
            (state.curfewVpnBypass - state.initialCurfewVpnBypass)
        addedCurfewAllow.forEach { pkg ->
            if (pkg.isNotBlank()) weakened += LockTargetIds.appCurfewAllow(pkg)
        }
        weakened.removeAll { targetId ->
            when {
                targetId == LockTargetIds.APP_NEW_INSTALLS ->
                    isNewInstallFreezeConfigAuthorized(state.newInstallFreezeConfig)
                targetId in authorizedTargetsInDraft -> true
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_DAILY_TIMER) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_DAILY_TIMER)
                    isDailyLimitAuthorized(pkg, state.appTimersMinutes[pkg])
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SESSION_LIMIT) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_SESSION_LIMIT)
                    isSessionLimitAuthorized(pkg, state.maxSessionMinutes[pkg])
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_SCHEDULE) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_SCHEDULE)
                    isScheduleAuthorized(pkg, state.appSchedules[pkg].orEmpty(), base)
                }
                targetId.startsWith(PREFIX_APP_TARGET) && targetId.endsWith(SUFFIX_CURFEW_ALLOW) -> {
                    val pkg = extractAppPackage(targetId, SUFFIX_CURFEW_ALLOW)
                    isCurfewStateAuthorized(pkg, pkg in state.customCurfewWhitelist, pkg in state.curfewVpnBypass)
                }
                else -> false
            }
        }
        val strengthened = PolicyWeakeningDiffEvaluator.evaluateAppControls(draftBundle, initialBundle) - rawWeakened
        return weakened to strengthened
    }

    private fun extractAppPackage(targetId: String, suffix: String): String =
        targetId.removePrefix(PREFIX_APP_TARGET).removeSuffix(suffix)

    companion object {
        private const val TAG = "Hisn_RemoteAppMgrAct"
        private const val STATE_PENDING_NEW_INSTALL_FREEZE = "state_pending_new_install_freeze"
        private const val STATE_AUTHORIZED_NEW_INSTALL_FREEZE = "state_authorized_new_install_freeze"
        private const val PREFIX_APP_TARGET = "opt:app:"
        private const val SUFFIX_DAILY_TIMER = ":daily_timer"
        private const val SUFFIX_SESSION_LIMIT = ":session_limit"
        private const val SUFFIX_SCHEDULE = ":schedule"
        private const val SUFFIX_CURFEW_ALLOW = ":curfew_allow"
    }
}
