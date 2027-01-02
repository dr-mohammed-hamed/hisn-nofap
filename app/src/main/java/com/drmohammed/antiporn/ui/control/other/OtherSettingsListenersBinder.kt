package com.drmohammed.antiporn.ui.control.other

import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.guide.FeatureGuideMode
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Attaches switch, timezone, guide, and save listeners for [OtherSettingsActivity],
 * keeping weakening/strengthening lock interception centralized.
 */
internal class OtherSettingsListenersBinder(
    private val activity: OtherSettingsActivity,
    private val views: OtherSettingsViewBinder,
    private val draft: OtherSettingsDraftController,
    private val lockDelegate: OtherSettingsOptionLockDelegate,
    private val isRemote: Boolean
) {
    private var tetheringConfirmDialog: AlertDialog? = null
    private var lastAutoDetectClickTime = 0L
    private var lastGuideClickTime = 0L

    fun setupListeners() {
        bindStandardToggle(
            sw = views.switchLockDateTime,
            targetId = LockTargetIds.OTHER_DATETIME,
            unlockReqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_DATETIME,
            strengthenReqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_DATETIME,
            candidate = { isProtected -> draft.buildCandidatePolicy(dateTimeLocked = isProtected) },
            applyState = { isProtected ->
                draft.isDateTimeLocked = isProtected
                if (isRemote && !isProtected) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
            }
        )
        // UI-only polarity inversion: UI ON ("Prevent") == stored allow=false.
        bindStandardToggle(
            sw = views.switchAllowAppsDataClearing,
            targetId = LockTargetIds.OTHER_CLEAR_DATA,
            unlockReqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_CLEAR_DATA,
            strengthenReqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_CLEAR_DATA,
            candidate = { isProtected -> draft.buildCandidatePolicy(clearAppDataAllowed = OtherSettingsUiPolarity.toStoredAllowFlag(isProtected)) },
            applyState = { isProtected ->
                draft.isClearAppDataAllowed = OtherSettingsUiPolarity.toStoredAllowFlag(isProtected)
                if (isRemote && !isProtected) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
            }
        )
        bindStandardToggle(
            sw = views.switchAllowDualApps,
            targetId = LockTargetIds.OTHER_DUAL_APPS,
            unlockReqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_DUAL_APPS,
            strengthenReqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_DUAL_APPS,
            candidate = { isProtected -> draft.buildCandidatePolicy(dualAppsAllowed = OtherSettingsUiPolarity.toStoredAllowFlag(isProtected)) },
            applyState = { isProtected ->
                draft.isDualAppsAllowed = OtherSettingsUiPolarity.toStoredAllowFlag(isProtected)
                if (isRemote && !isProtected) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
            }
        )
        bindStandardToggle(
            sw = views.switchBackgroundKeepAlive,
            targetId = LockTargetIds.OTHER_KEEP_ALIVE,
            unlockReqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_KEEP_ALIVE,
            strengthenReqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_KEEP_ALIVE,
            candidate = { isProtected -> draft.buildCandidatePolicy(backgroundKeepAliveEnabled = isProtected) },
            applyState = { isProtected ->
                draft.isBackgroundKeepAliveEnabled = isProtected
                views.updateBackgroundKeepAliveOemHint(isProtected)
                if (isRemote && !isProtected) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
            }
        )

        views.switchBlockTethering.setOnCheckedChangeListener { _, isChecked ->
            if (views.isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !draft.isTetheringBlocked) {
                showBlockTetheringConfirmDialog()
            } else if (!isChecked) {
                handleWeakening(
                    sw = views.switchBlockTethering,
                    targetId = LockTargetIds.OTHER_TETHERING,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_TETHERING,
                    candidate = draft.buildCandidatePolicy(tetheringBlocked = false)
                ) {
                    draft.isTetheringBlocked = false
                    if (isRemote) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
                }
            } else {
                draft.isTetheringBlocked = isChecked
                draft.commitLocalOrDraftChange()
            }
        }

        views.switchRecentsLockGuard.setOnCheckedChangeListener { _, isChecked ->
            if (views.isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (isChecked && !draft.isRecentsLockGuardEnabled) {
                OtherSettingsDialogs.showRecentsLockGuardGuide(activity, isRemote, FeatureGuideMode.CONFIRM)
            } else if (!isChecked) {
                handleWeakening(
                    sw = views.switchRecentsLockGuard,
                    targetId = LockTargetIds.OTHER_RECENTS_GUARD,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_RECENTS_GUARD,
                    candidate = draft.buildCandidatePolicy(recentsLockGuardEnabled = false)
                ) {
                    draft.isRecentsLockGuardEnabled = false
                    views.updateBackgroundKeepAliveOemHint(draft.isBackgroundKeepAliveEnabled)
                    views.updateRecentsLockGuardBankingHint(false)
                    if (isRemote) draft.updateSaveButtonState() else draft.commitLocalOrDraftChange()
                }
            } else {
                draft.isRecentsLockGuardEnabled = isChecked
                views.updateBackgroundKeepAliveOemHint(draft.isBackgroundKeepAliveEnabled)
                views.updateRecentsLockGuardBankingHint(isChecked)
                draft.commitLocalOrDraftChange()
            }
        }

        views.btnRecentsLockGuardHowItWorks.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastGuideClickTime < 600L) return@setOnClickListener
            lastGuideClickTime = now
            OtherSettingsDialogs.showRecentsLockGuardGuide(activity, isRemote, FeatureGuideMode.PREVIEW)
        }

        views.actvTimezonePicker.setOnItemClickListener { parent, _, position, _ ->
            val option = parent.getItemAtPosition(position) as? IslamicTimeZoneRegistry.TimeZoneOption
            if (option != null && option.id != draft.selectedTimeZoneId) requestTimezoneChange(option.id)
        }

        views.btnAutoDetectTimezone.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAutoDetectClickTime < 800L || draft.isSaving) return@setOnClickListener
            lastAutoDetectClickTime = now
            val detected = IslamicTimeZoneRegistry.detectCurrentDeviceOption()
            val msg = activity.getString(R.string.timezone_detected_toast, detected.displayText(OtherSettingsDialogs.isEnglishUiActive(activity)))
            if (draft.selectedTimeZoneId != detected.id) {
                requestTimezoneChange(detected.id) {
                    if (isRemote) HisnFeedback.show(views.rootLayout, msg, HisnFeedback.Severity.INFO)
                }
            } else {
                HisnFeedback.show(views.rootLayout, msg, HisnFeedback.Severity.INFO)
            }
        }

        views.btnResetToMakkah.setOnClickListener {
            if (draft.selectedTimeZoneId != CurfewConfig.DEFAULT_TIMEZONE_ID) {
                requestTimezoneChange(CurfewConfig.DEFAULT_TIMEZONE_ID)
            }
        }

        views.btnSaveOtherSettingsChanges.setOnClickListener { draft.saveChanges() }
    }

    private fun bindStandardToggle(
        sw: MaterialSwitch,
        targetId: String,
        unlockReqKey: String,
        strengthenReqKey: String,
        candidate: (isProtected: Boolean) -> com.drmohammed.antiporn.core.model.DevicePolicyBundle,
        applyState: (isProtected: Boolean) -> Unit
    ) {
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (views.isProgrammaticUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleWeakening(sw, targetId, unlockReqKey, candidate(false)) { applyState(false) }
                return@setOnCheckedChangeListener
            }
            lockDelegate.interceptSingleStrengthening(
                targetId = targetId,
                reqKey = strengthenReqKey,
                onRevertUi = { views.setSwitchSilently(sw, false) }
            ) {
                views.setSwitchSilently(sw, true)
                applyState(true)
            }
        }
    }

    private fun handleWeakening(
        sw: MaterialSwitch,
        targetId: String,
        reqKey: String,
        candidate: com.drmohammed.antiporn.core.model.DevicePolicyBundle,
        onAllowed: () -> Unit
    ) {
        if (isRemote) {
            onAllowed()
            return
        }
        lockDelegate.interceptSingleWeakening(
            initialPolicy = draft.initialPolicy,
            candidatePolicy = candidate,
            targetId = targetId,
            reqKey = reqKey,
            onRevertUi = { views.setSwitchSilently(sw, true) }
        ) {
            views.setSwitchSilently(sw, false)
            onAllowed()
        }
    }

    private fun requestTimezoneChange(newZoneId: String, onAfterAllowed: (() -> Unit)? = null) {
        if (newZoneId == draft.selectedTimeZoneId || draft.isSaving) return
        val applyChange = {
            draft.pendingUnlockTimeZoneId = null
            draft.selectedTimeZoneId = newZoneId
            views.updateTimezoneViews(newZoneId)
            draft.commitLocalOrDraftChange()
            onAfterAllowed?.invoke()
            Unit
        }
        if (isRemote) {
            applyChange()
            return
        }
        draft.pendingUnlockTimeZoneId = newZoneId
        lockDelegate.interceptSingleWeakening(
            initialPolicy = draft.initialPolicy,
            candidatePolicy = draft.buildCandidatePolicy(timeZoneId = newZoneId),
            targetId = LockTargetIds.OTHER_TIMEZONE,
            reqKey = OtherSettingsOptionLockDelegate.REQ_UNLOCK_OTHER_TIMEZONE,
            onRevertUi = {
                draft.pendingUnlockTimeZoneId = null
                views.updateTimezoneViews(draft.selectedTimeZoneId)
            },
            onAllowed = applyChange
        )
    }

    private fun showBlockTetheringConfirmDialog() {
        val revertSwitch = {
            views.setSwitchSilently(views.switchBlockTethering, false)
            draft.isTetheringBlocked = false
            draft.updateSaveButtonState()
        }
        tetheringConfirmDialog = OtherSettingsDialogs.showBlockTetheringConfirmDialog(
            activity = activity,
            existingDialog = tetheringConfirmDialog,
            isAlreadyBlocked = draft.isTetheringBlocked,
            onConfirm = {
                lockDelegate.interceptSingleStrengthening(
                    targetId = LockTargetIds.OTHER_TETHERING,
                    reqKey = OtherSettingsOptionLockDelegate.REQ_STRENGTHEN_OTHER_TETHERING,
                    onRevertUi = revertSwitch
                ) {
                    views.setSwitchSilently(views.switchBlockTethering, true)
                    draft.isTetheringBlocked = true
                    draft.commitLocalOrDraftChange()
                }
            },
            onRevert = revertSwitch
        )
    }

    fun dismissDialogs() {
        tetheringConfirmDialog?.dismiss()
        tetheringConfirmDialog = null
    }
}
