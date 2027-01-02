package com.drmohammed.antiporn.ui.control.other

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.GuardianTargetLocksCodec
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

/**
 * Manages draft state, persistence, save/restore bundles, and lock-result mutations
 * for [OtherSettingsActivity].
 */
internal class OtherSettingsDraftController(
    private val activity: OtherSettingsActivity,
    private val views: OtherSettingsViewBinder,
    private val lockDelegate: OtherSettingsOptionLockDelegate,
    private val isRemote: Boolean,
    private val wardId: String,
    var initialPolicy: DevicePolicyBundle,
    private val onBackEnabledChanged: (Boolean) -> Unit,
    private val onFinishAfterSave: () -> Unit
) {
    var draftGuardianLockedTargets: Map<String, String> = emptyMap()
    var isDateTimeLocked = false
    var isClearAppDataAllowed = true
    var isDualAppsAllowed = true
    var isBackgroundKeepAliveEnabled = false
    var isRecentsLockGuardEnabled = false
    var isTetheringBlocked = false
    var selectedTimeZoneId = CurfewConfig.DEFAULT_TIMEZONE_ID
    var pendingUnlockTimeZoneId: String? = null

    var isSaving = false
        private set
    private val pendingLocalSave = OtherSettingsPendingLocalSaveState()
    private var lastBatteryExemptionPromptTime = 0L
    private var hasPendingResultOk = false
    private var pendingResultPolicyJson: String? = null

    fun bindInitialPolicy() {
        isDateTimeLocked = initialPolicy.isDateTimeLocked
        isClearAppDataAllowed = initialPolicy.isClearAppDataAllowed
        isDualAppsAllowed = initialPolicy.isDualAppsAllowed
        isBackgroundKeepAliveEnabled = initialPolicy.isBackgroundKeepAliveEnabled
        isRecentsLockGuardEnabled = initialPolicy.isRecentsLockGuardEnabled
        isTetheringBlocked = initialPolicy.isTetheringBlocked
        selectedTimeZoneId = initialPolicy.timeZoneId.ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        draftGuardianLockedTargets = initialPolicy.guardianLockedTargets
        views.applyDraftToViews(this)
    }

    fun restorePendingResult(savedInstanceState: Bundle?) {
        val restoredJson = if (isRemote) savedInstanceState?.getString(STATE_INITIAL_POLICY_JSON) else null
        if (!restoredJson.isNullOrBlank()) {
            initialPolicy = DevicePolicyBundle.fromJsonOrNull(restoredJson) ?: initialPolicy
        }
        hasPendingResultOk = savedInstanceState?.getBoolean(STATE_HAS_PENDING_RESULT_OK, false) == true
        pendingResultPolicyJson = savedInstanceState?.getString(STATE_PENDING_RESULT_POLICY_JSON)
        if (hasPendingResultOk) {
            val resIntent = Intent().apply {
                pendingResultPolicyJson
                    ?.takeIf { it.isNotBlank() }
                    ?.let { DevicePolicyBundle.fromJsonOrNull(it) }
                    ?.let { RemotePolicyHandoffCache.writeToIntent(this, it, OtherSettingsActivity.EXTRA_UPDATED_POLICY_JSON) }
            }
            activity.setResult(Activity.RESULT_OK, resIntent)
        }
    }

    fun restoreDraftState(state: Bundle?) {
        if (state == null) return
        isDateTimeLocked = state.getBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        isClearAppDataAllowed = state.getBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        isDualAppsAllowed = state.getBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        isBackgroundKeepAliveEnabled = state.getBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        isRecentsLockGuardEnabled = state.getBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        isTetheringBlocked = state.getBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        selectedTimeZoneId = state.getString(STATE_TIMEZONE_ID, selectedTimeZoneId).orEmpty().ifBlank { CurfewConfig.DEFAULT_TIMEZONE_ID }
        pendingUnlockTimeZoneId = state.getString(STATE_PENDING_UNLOCK_TIMEZONE_ID)
        views.applyDraftToViews(this)
        if (isRemote) {
            state.getString(STATE_DRAFT_GUARDIAN_LOCKS_JSON)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { GuardianTargetLocksCodec.fromJson(JSONObject(raw)) }
                        .getOrNull()
                        ?.let { draftGuardianLockedTargets = it }
                }
        }
    }

    fun saveInstanceState(outState: Bundle) {
        val initialJson = initialPolicy.toJson()
        if (initialJson.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS) {
            outState.putString(STATE_INITIAL_POLICY_JSON, initialJson)
        }
        outState.putBoolean(STATE_HAS_PENDING_RESULT_OK, hasPendingResultOk)
        pendingResultPolicyJson?.takeIf {
            it.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS
        }?.let { outState.putString(STATE_PENDING_RESULT_POLICY_JSON, it) }
        outState.putBoolean(STATE_DATE_TIME_LOCKED, isDateTimeLocked)
        outState.putBoolean(STATE_CLEAR_APP_DATA_ALLOWED, isClearAppDataAllowed)
        outState.putBoolean(STATE_DUAL_APPS_ALLOWED, isDualAppsAllowed)
        outState.putBoolean(STATE_BACKGROUND_KEEP_ALIVE, isBackgroundKeepAliveEnabled)
        outState.putBoolean(STATE_RECENTS_LOCK_GUARD, isRecentsLockGuardEnabled)
        outState.putBoolean(STATE_TETHERING_BLOCKED, isTetheringBlocked)
        outState.putString(STATE_TIMEZONE_ID, selectedTimeZoneId)
        pendingUnlockTimeZoneId?.let { outState.putString(STATE_PENDING_UNLOCK_TIMEZONE_ID, it) }
        if (isRemote) {
            outState.putString(
                STATE_DRAFT_GUARDIAN_LOCKS_JSON,
                GuardianTargetLocksCodec.toJsonObject(draftGuardianLockedTargets).toString()
            )
        }
    }

    fun buildCandidatePolicy(
        dateTimeLocked: Boolean = isDateTimeLocked,
        clearAppDataAllowed: Boolean = isClearAppDataAllowed,
        dualAppsAllowed: Boolean = isDualAppsAllowed,
        backgroundKeepAliveEnabled: Boolean = isBackgroundKeepAliveEnabled,
        recentsLockGuardEnabled: Boolean = isRecentsLockGuardEnabled,
        tetheringBlocked: Boolean = isTetheringBlocked,
        timeZoneId: String = selectedTimeZoneId
    ): DevicePolicyBundle = initialPolicy.copy(
        isDateTimeLocked = dateTimeLocked,
        isClearAppDataAllowed = clearAppDataAllowed,
        isDualAppsAllowed = dualAppsAllowed,
        isBackgroundKeepAliveEnabled = backgroundKeepAliveEnabled,
        isRecentsLockGuardEnabled = recentsLockGuardEnabled,
        isTetheringBlocked = tetheringBlocked,
        timeZoneId = timeZoneId
    )

    fun hasUnsavedChanges(): Boolean =
        isDateTimeLocked != initialPolicy.isDateTimeLocked ||
            isClearAppDataAllowed != initialPolicy.isClearAppDataAllowed ||
            isDualAppsAllowed != initialPolicy.isDualAppsAllowed ||
            isBackgroundKeepAliveEnabled != initialPolicy.isBackgroundKeepAliveEnabled ||
            isRecentsLockGuardEnabled != initialPolicy.isRecentsLockGuardEnabled ||
            isTetheringBlocked != initialPolicy.isTetheringBlocked ||
            selectedTimeZoneId != initialPolicy.timeZoneId ||
            (isRemote && draftGuardianLockedTargets != initialPolicy.guardianLockedTargets)

    fun updateSaveButtonState() {
        views.updateSaveButtonState(isSaving, hasUnsavedChanges(), onBackEnabledChanged)
    }

    fun commitLocalOrDraftChange() {
        if (isRemote) { updateSaveButtonState(); return }
        if (!DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(activity)) {
            lockDelegate.clearAllDraftAuthorizations(); bindInitialPolicy(); updateSaveButtonState(); return
        }
        if (isSaving) { pendingLocalSave.onSaveRequestedWhileSaving(); updateSaveButtonState(); return }
        if (!hasUnsavedChanges()) { updateSaveButtonState(); return }
        executeSaveChanges()
    }

    fun applyUnlockedSingleTarget(targetId: String) = applySingleTarget(targetId, isStrengthen = false)

    fun applyStrengthenedSingleTarget(targetId: String) = applySingleTarget(targetId, isStrengthen = true)

    private fun applySingleTarget(targetId: String, isStrengthen: Boolean) {
        when (targetId) {
            LockTargetIds.OTHER_DATETIME -> {
                views.setSwitchSilently(views.switchLockDateTime, isStrengthen)
                isDateTimeLocked = isStrengthen
            }
            LockTargetIds.OTHER_TIMEZONE -> if (!isStrengthen) {
                val pendingTz = pendingUnlockTimeZoneId?.takeIf { it.isNotBlank() } ?: return
                pendingUnlockTimeZoneId = null
                selectedTimeZoneId = pendingTz
                views.updateTimezoneViews(selectedTimeZoneId)
            } else return
            LockTargetIds.OTHER_CLEAR_DATA -> {
                views.setSwitchSilently(views.switchAllowAppsDataClearing, isStrengthen)
                isClearAppDataAllowed = !isStrengthen
            }
            LockTargetIds.OTHER_DUAL_APPS -> {
                views.setSwitchSilently(views.switchAllowDualApps, isStrengthen)
                isDualAppsAllowed = !isStrengthen
            }
            LockTargetIds.OTHER_TETHERING -> {
                views.setSwitchSilently(views.switchBlockTethering, isStrengthen)
                isTetheringBlocked = isStrengthen
            }
            LockTargetIds.OTHER_KEEP_ALIVE -> {
                views.setSwitchSilently(views.switchBackgroundKeepAlive, isStrengthen)
                isBackgroundKeepAliveEnabled = isStrengthen
                views.updateBackgroundKeepAliveOemHint(isBackgroundKeepAliveEnabled)
            }
            LockTargetIds.OTHER_RECENTS_GUARD -> {
                views.setSwitchSilently(views.switchRecentsLockGuard, isStrengthen)
                isRecentsLockGuardEnabled = isStrengthen
                views.updateBackgroundKeepAliveOemHint(isBackgroundKeepAliveEnabled)
                views.updateRecentsLockGuardBankingHint(isRecentsLockGuardEnabled)
            }
            else -> return
        }
        commitLocalOrDraftChange()
    }

    fun revertStrengthenedSingleTarget(targetId: String) {
        when (targetId) {
            LockTargetIds.OTHER_DATETIME -> views.setSwitchSilently(views.switchLockDateTime, false)
            LockTargetIds.OTHER_CLEAR_DATA -> views.setSwitchSilently(views.switchAllowAppsDataClearing, false)
            LockTargetIds.OTHER_DUAL_APPS -> views.setSwitchSilently(views.switchAllowDualApps, false)
            LockTargetIds.OTHER_TETHERING -> {
                views.setSwitchSilently(views.switchBlockTethering, false)
                isTetheringBlocked = false
                updateSaveButtonState()
            }
            LockTargetIds.OTHER_KEEP_ALIVE -> views.setSwitchSilently(views.switchBackgroundKeepAlive, false)
            LockTargetIds.OTHER_RECENTS_GUARD -> revertRecentsLockGuardSwitch()
        }
    }

    fun revertRecentsLockGuardSwitch() {
        views.setSwitchSilently(views.switchRecentsLockGuard, false)
        isRecentsLockGuardEnabled = false
        views.updateBackgroundKeepAliveOemHint(isBackgroundKeepAliveEnabled)
        views.updateRecentsLockGuardBankingHint(false)
        updateSaveButtonState()
    }

    fun saveChanges() {
        if (!isRemote && !DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(activity)) return
        if (isSaving || !hasUnsavedChanges()) return
        lockDelegate.interceptSaveIfWeakened(initialPolicy, buildCandidatePolicy()) { executeSaveChanges() }
    }

    fun executeSaveChanges() {
        if (isSaving || !hasUnsavedChanges()) return
        isSaving = true
        updateSaveButtonState()
        val prevKeepAlive = initialPolicy.isBackgroundKeepAliveEnabled
        val snapshot = OtherSettingsPersistenceRunner.DraftSnapshot(
            isRemote = isRemote,
            wardId = wardId,
            initialPolicy = initialPolicy,
            dateTimeLocked = isDateTimeLocked,
            clearAppDataAllowed = isClearAppDataAllowed,
            dualAppsAllowed = isDualAppsAllowed,
            backgroundKeepAliveEnabled = isBackgroundKeepAliveEnabled,
            recentsLockGuardEnabled = isRecentsLockGuardEnabled,
            tetheringBlocked = isTetheringBlocked,
            timeZoneId = selectedTimeZoneId,
            draftGuardianLocks = draftGuardianLockedTargets
        )
        val app = activity.applicationContext
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val outcome = OtherSettingsPersistenceRunner.persistAndReconcile(app, snapshot)
                val finalSavedPolicy = outcome.savedPolicy
                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    isSaving = false
                    if (finalSavedPolicy != null) {
                        handleSaveSuccess(finalSavedPolicy, prevKeepAlive, outcome.isOwner, outcome.needsA11yOnboarding, outcome.showRecentsBankingHint)
                    } else {
                        clearPendingSaveFlags(); showSaveFailed()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Error saving other settings")
                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    isSaving = false; clearPendingSaveFlags(); showSaveFailed()
                }
            }
        }
    }

    private fun clearPendingSaveFlags() {
        pendingLocalSave.clear()
    }

    private fun handleSaveSuccess(
        finalSavedPolicy: DevicePolicyBundle, prevKeepAlive: Boolean, isOwner: Boolean,
        needsA11yOnboarding: Boolean, showRecentsBankingHint: Boolean
    ) {
        lockDelegate.clearAllDraftAuthorizations()
        val updatedJson = finalSavedPolicy.toJson()
        val resultIntent = Intent().apply {
            RemotePolicyHandoffCache.writeToIntent(this, finalSavedPolicy, OtherSettingsActivity.EXTRA_UPDATED_POLICY_JSON)
        }
        activity.setResult(Activity.RESULT_OK, resultIntent)
        if (!isRemote) {
            initialPolicy = finalSavedPolicy; hasPendingResultOk = true; pendingResultPolicyJson = updatedJson
            pendingLocalSave.accumulateFromSaveSuccess(
                needsA11yOnboarding = needsA11yOnboarding,
                showRecentsBankingHint = showRecentsBankingHint,
                batteryExemptionTriggered = isOwner && !prevKeepAlive && finalSavedPolicy.isBackgroundKeepAliveEnabled
            )
            if (pendingLocalSave.shouldRunQueuedSave(hasUnsavedChanges())) {
                executeSaveChanges(); return
            }
            val settled = pendingLocalSave.consumeSettledPrompts(finalSavedPolicy)
            bindInitialPolicy(); updateSaveButtonState()
            if (settled.showBankingHint && !settled.showOnboarding) {
                HisnFeedback.show(views.rootLayout, R.string.other_recents_lock_guard_banking_hint, HisnFeedback.Severity.INFO)
            } else {
                HisnFeedback.show(views.rootLayout, R.string.toast_self_policy_saved, HisnFeedback.Severity.SUCCESS)
            }
            if (settled.showBatteryPrompt) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBatteryExemptionPromptTime > 800L) {
                    lastBatteryExemptionPromptTime = now
                    BatteryExemptionHelper.requestExemptionIfNeeded(activity)
                }
            }
            if (settled.showOnboarding && !activity.supportFragmentManager.isStateSaved) {
                AccessibilityOnboardingBottomSheet.showIfNotShowing(activity.supportFragmentManager, AccessibilityOnboardingBottomSheet.REASON_RECENTS_LOCK_GUARD)
            }
            return
        }
        Toast.makeText(activity.applicationContext, activity.getString(R.string.toast_guardian_policy_saved), Toast.LENGTH_SHORT).show()
        onFinishAfterSave()
    }

    private fun showSaveFailed() {
        if (!isRemote) {
            lockDelegate.clearAllDraftAuthorizations()
            bindInitialPolicy()
        }
        updateSaveButtonState()
        val isOfflineFail = isRemote && (
            !NetworkConnectivityMonitor.isOnlineNow(activity) ||
                PolicyRepository.getInstance(activity).lastRemotePushFailureWasOffline
            )
        val failRes = when {
            isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
            isRemote -> R.string.toast_guardian_policy_save_failed
            else -> R.string.toast_self_policy_save_failed
        }
        HisnFeedback.show(views.rootLayout, failRes, if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR)
    }

    companion object {
        private const val TAG = "OtherSettings"
        private const val STATE_INITIAL_POLICY_JSON = "state_initial_policy_json"
        private const val STATE_HAS_PENDING_RESULT_OK = "state_has_pending_result_ok"
        private const val STATE_PENDING_RESULT_POLICY_JSON = "state_pending_result_policy_json"
        private const val STATE_DATE_TIME_LOCKED = "state_date_time_locked"
        private const val STATE_CLEAR_APP_DATA_ALLOWED = "state_clear_app_data_allowed"
        private const val STATE_DUAL_APPS_ALLOWED = "state_dual_apps_allowed"
        private const val STATE_BACKGROUND_KEEP_ALIVE = "state_background_keep_alive"
        private const val STATE_RECENTS_LOCK_GUARD = "state_recents_lock_guard"
        private const val STATE_TETHERING_BLOCKED = "state_tethering_blocked"
        private const val STATE_TIMEZONE_ID = "state_timezone_id"
        private const val STATE_PENDING_UNLOCK_TIMEZONE_ID = "state_pending_unlock_timezone_id"
        private const val STATE_DRAFT_GUARDIAN_LOCKS_JSON = "state_draft_guardian_locks_json"
    }
}
