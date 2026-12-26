package com.drmohammed.antiporn.ui.control.curfew

import android.os.Bundle
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Mutable UI state holder and view binder for [CurfewSettingsActivity],
 * isolating view wiring, time formatting, and dirty-state tracking.
 */
internal class CurfewSettingsViewBinder(
    private val activity: CurfewSettingsActivity
) {
    var selectedStartHour = CurfewConfig.START_HOUR
    var selectedStartMinute = CurfewConfig.START_MINUTE
    var selectedEndHour = CurfewConfig.END_HOUR
    var selectedEndMinute = CurfewConfig.END_MINUTE

    var selectedWeekendStartHour = CurfewConfig.START_HOUR
    var selectedWeekendStartMinute = CurfewConfig.START_MINUTE
    var selectedWeekendEndHour = CurfewConfig.END_HOUR
    var selectedWeekendEndMinute = CurfewConfig.END_MINUTE
    var selectedCurfewWhitelist = emptySet<String>()
    var selectedCurfewVpnBypass = emptySet<String>()
    var selectedAppMode: FortressAppMode = FortressAppMode.ALLOW_LIST
    var selectedCurfewBlacklist = emptySet<String>()

    var isCurfewEnabled = false
    var isWeekendCurfewEnabled = false
    var isCurfewInternetKillEnabled = CurfewConfig.DEFAULT_VPN_BLACKHOLE_ENABLED
    private var isUpdatingModeUi = false
    private var isProgrammaticUiUpdate = false
    private var controlsEnabled = true

    internal lateinit var toolbar: MaterialToolbar
        private set
    private lateinit var switchCurfewMaster: MaterialSwitch
    private lateinit var btnChangeStartTime: MaterialButton
    private lateinit var btnChangeEndTime: MaterialButton
    private lateinit var switchWeekendCurfew: MaterialSwitch
    private lateinit var layoutWeekendTimingContent: View
    private lateinit var btnChangeWeekendStartTime: MaterialButton
    private lateinit var btnChangeWeekendEndTime: MaterialButton
    private lateinit var switchCurfewInternetKill: MaterialSwitch
    private lateinit var rgCurfewAppMode: RadioGroup
    private lateinit var rbCurfewModeBlockList: MaterialRadioButton
    private lateinit var rbCurfewModeAllowList: MaterialRadioButton
    private lateinit var tvCurfewBlockListInternetNote: TextView
    private lateinit var tvCurfewAppsTitle: TextView
    private lateinit var tvCurfewAllowedAppsCount: TextView
    private lateinit var tvCurfewNextEffectSummary: TextView
    private lateinit var btnSelectCurfewApps: MaterialButton
    private lateinit var cardBottomBarCurfew: View
    private lateinit var btnSaveCurfewChanges: MaterialButton

    fun bindViews(canGoBack: () -> Boolean) {
        toolbar = activity.findViewById(R.id.toolbarCurfew)
        toolbar.setNavigationOnClickListener {
            if (canGoBack()) {
                activity.onBackPressedDispatcher.onBackPressed()
            }
        }

        switchCurfewMaster = activity.findViewById(R.id.switchCurfewMaster)
        btnChangeStartTime = activity.findViewById(R.id.btnChangeStartTime)
        btnChangeEndTime = activity.findViewById(R.id.btnChangeEndTime)
        switchWeekendCurfew = activity.findViewById(R.id.switchWeekendCurfew)
        layoutWeekendTimingContent = activity.findViewById(R.id.layoutWeekendTimingContent)
        btnChangeWeekendStartTime = activity.findViewById(R.id.btnChangeWeekendStartTime)
        btnChangeWeekendEndTime = activity.findViewById(R.id.btnChangeWeekendEndTime)
        rgCurfewAppMode = activity.findViewById(R.id.rgCurfewAppMode)
        rbCurfewModeBlockList = activity.findViewById(R.id.rbCurfewModeBlockList)
        rbCurfewModeAllowList = activity.findViewById(R.id.rbCurfewModeAllowList)
        switchCurfewInternetKill = activity.findViewById(R.id.switchCurfewInternetKill)
        tvCurfewBlockListInternetNote = activity.findViewById(R.id.tvCurfewBlockListInternetNote)
        tvCurfewAppsTitle = activity.findViewById(R.id.tvCurfewAppsTitle)
        tvCurfewAllowedAppsCount = activity.findViewById(R.id.tvCurfewAllowedAppsCount)
        tvCurfewNextEffectSummary = activity.findViewById(R.id.tvCurfewNextEffectSummary)
        btnSelectCurfewApps = activity.findViewById(R.id.btnSelectCurfewApps)
        cardBottomBarCurfew = activity.findViewById(R.id.cardBottomBarCurfew)
        btnSaveCurfewChanges = activity.findViewById(R.id.btnSaveCurfewChanges)
    }

    fun applyInitialPolicy(policy: DevicePolicyBundle) {
        selectedStartHour = policy.curfewStartHour
        selectedStartMinute = policy.curfewStartMinute
        selectedEndHour = policy.curfewEndHour
        selectedEndMinute = policy.curfewEndMinute

        selectedWeekendStartHour = policy.weekendCurfewStartHour
        selectedWeekendStartMinute = policy.weekendCurfewStartMinute
        selectedWeekendEndHour = policy.weekendCurfewEndHour
        selectedWeekendEndMinute = policy.weekendCurfewEndMinute

        isCurfewEnabled = policy.isCurfewEnabled
        isWeekendCurfewEnabled = policy.isWeekendCurfewEnabled
        isCurfewInternetKillEnabled = policy.isVpnBlackholeEnabled
        selectedCurfewWhitelist = policy.customCurfewWhitelistPackages
        selectedCurfewVpnBypass = policy.curfewVpnBypassPackages
        selectedAppMode = policy.curfewAppMode
        selectedCurfewBlacklist = policy.customCurfewBlacklistPackages

        isProgrammaticUiUpdate = true
        try {
            switchCurfewMaster.isChecked = isCurfewEnabled
            switchWeekendCurfew.isChecked = isWeekendCurfewEnabled
        } finally {
            isProgrammaticUiUpdate = false
        }
        layoutWeekendTimingContent.visibility = if (isWeekendCurfewEnabled) View.VISIBLE else View.GONE
        applyModeUiState()
    }

    fun saveInstanceState(outState: Bundle) {
        outState.putInt(KEY_START_HOUR, selectedStartHour)
        outState.putInt(KEY_START_MINUTE, selectedStartMinute)
        outState.putInt(KEY_END_HOUR, selectedEndHour)
        outState.putInt(KEY_END_MINUTE, selectedEndMinute)
        outState.putInt(KEY_WEEKEND_START_HOUR, selectedWeekendStartHour)
        outState.putInt(KEY_WEEKEND_START_MINUTE, selectedWeekendStartMinute)
        outState.putInt(KEY_WEEKEND_END_HOUR, selectedWeekendEndHour)
        outState.putInt(KEY_WEEKEND_END_MINUTE, selectedWeekendEndMinute)
        outState.putBoolean(KEY_CURFEW_ENABLED, isCurfewEnabled)
        outState.putBoolean(KEY_WEEKEND_ENABLED, isWeekendCurfewEnabled)
        outState.putBoolean(KEY_INTERNET_KILL_ENABLED, isCurfewInternetKillEnabled)
        outState.putString(KEY_APP_MODE, selectedAppMode.wireValue)
        outState.putStringArrayList(KEY_WHITELIST, ArrayList(selectedCurfewWhitelist))
        outState.putStringArrayList(KEY_BLACKLIST, ArrayList(selectedCurfewBlacklist))
        outState.putStringArrayList(KEY_VPN_BYPASS, ArrayList(selectedCurfewVpnBypass))
    }

    fun restoreInstanceState(savedInstanceState: Bundle) {
        if (!savedInstanceState.containsKey(KEY_CURFEW_ENABLED)) return
        selectedStartHour = savedInstanceState.getInt(KEY_START_HOUR, selectedStartHour)
        selectedStartMinute = savedInstanceState.getInt(KEY_START_MINUTE, selectedStartMinute)
        selectedEndHour = savedInstanceState.getInt(KEY_END_HOUR, selectedEndHour)
        selectedEndMinute = savedInstanceState.getInt(KEY_END_MINUTE, selectedEndMinute)
        selectedWeekendStartHour = savedInstanceState.getInt(KEY_WEEKEND_START_HOUR, selectedWeekendStartHour)
        selectedWeekendStartMinute = savedInstanceState.getInt(KEY_WEEKEND_START_MINUTE, selectedWeekendStartMinute)
        selectedWeekendEndHour = savedInstanceState.getInt(KEY_WEEKEND_END_HOUR, selectedWeekendEndHour)
        selectedWeekendEndMinute = savedInstanceState.getInt(KEY_WEEKEND_END_MINUTE, selectedWeekendEndMinute)
        isCurfewEnabled = savedInstanceState.getBoolean(KEY_CURFEW_ENABLED, isCurfewEnabled)
        isWeekendCurfewEnabled = savedInstanceState.getBoolean(KEY_WEEKEND_ENABLED, isWeekendCurfewEnabled)
        isCurfewInternetKillEnabled = savedInstanceState.getBoolean(KEY_INTERNET_KILL_ENABLED, isCurfewInternetKillEnabled)
        if (savedInstanceState.containsKey(KEY_APP_MODE)) {
            selectedAppMode = FortressAppMode.fromWire(savedInstanceState.getString(KEY_APP_MODE))
        }
        savedInstanceState.getStringArrayList(KEY_WHITELIST)?.let { selectedCurfewWhitelist = it.toSet() }
        savedInstanceState.getStringArrayList(KEY_BLACKLIST)?.let { selectedCurfewBlacklist = it.toSet() }
        savedInstanceState.getStringArrayList(KEY_VPN_BYPASS)?.let { selectedCurfewVpnBypass = it.toSet() }

        isProgrammaticUiUpdate = true
        try {
            switchCurfewMaster.isChecked = isCurfewEnabled
            switchWeekendCurfew.isChecked = isWeekendCurfewEnabled
        } finally {
            isProgrammaticUiUpdate = false
        }
        layoutWeekendTimingContent.visibility = if (isWeekendCurfewEnabled) View.VISIBLE else View.GONE
        applyModeUiState()
    }

    fun setupListeners(
        isRemote: Boolean,
        wardId: String,
        initialBlacklist: Set<String>,
        onDirtyStateChanged: () -> Unit,
        onSaveClicked: () -> Unit,
        onWeakeningIntercept: (targetId: String, reqKey: String, onAllowed: () -> Unit) -> Unit = { _, _, onAllowed -> onAllowed() },
        shouldInterceptWeakening: (targetId: String) -> Boolean = { false },
        onStrengthened: (targetId: String) -> Unit = {},
        isTimeWeakening: (isWeekend: Boolean, newStartH: Int, newStartM: Int, newEndH: Int, newEndM: Int) -> Boolean = { _, _, _, _, _ -> false },
        onTimeWeakeningAuthorized: (isWeekend: Boolean, startH: Int, startM: Int, endH: Int, endM: Int) -> Unit = { _, _, _, _, _ -> }
    ) {
        reattachTimePickerListeners(onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)

        switchCurfewMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked && isCurfewEnabled && shouldInterceptWeakening(LockTargetIds.CURFEW_MASTER)) {
                setSwitchSilently(switchCurfewMaster, true)
                onWeakeningIntercept(LockTargetIds.CURFEW_MASTER, REQ_UNLOCK_MASTER) {
                    setSwitchSilently(switchCurfewMaster, false)
                    isCurfewEnabled = false
                    onDirtyStateChanged()
                }
                return@setOnCheckedChangeListener
            }
            if (isChecked) onStrengthened(LockTargetIds.CURFEW_MASTER)
            isCurfewEnabled = isChecked
            onDirtyStateChanged()
        }

        switchWeekendCurfew.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked && isWeekendCurfewEnabled && shouldInterceptWeakening(LockTargetIds.CURFEW_WEEKEND)) {
                setSwitchSilently(switchWeekendCurfew, true)
                onWeakeningIntercept(LockTargetIds.CURFEW_WEEKEND, REQ_UNLOCK_WEEKEND) {
                    setSwitchSilently(switchWeekendCurfew, false)
                    isWeekendCurfewEnabled = false
                    layoutWeekendTimingContent.visibility = View.GONE
                    onDirtyStateChanged()
                }
                return@setOnCheckedChangeListener
            }
            if (isChecked) onStrengthened(LockTargetIds.CURFEW_WEEKEND)
            isWeekendCurfewEnabled = isChecked
            layoutWeekendTimingContent.visibility = if (isChecked) View.VISIBLE else View.GONE
            onDirtyStateChanged()
        }

        rgCurfewAppMode.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingModeUi) return@setOnCheckedChangeListener
            val targetMode = if (checkedId == R.id.rbCurfewModeBlockList) {
                FortressAppMode.BLOCK_LIST
            } else {
                FortressAppMode.ALLOW_LIST
            }
            if (selectedAppMode == FortressAppMode.ALLOW_LIST &&
                targetMode == FortressAppMode.BLOCK_LIST &&
                shouldInterceptWeakening(LockTargetIds.CURFEW_APP_MODE)
            ) {
                isUpdatingModeUi = true
                rgCurfewAppMode.check(R.id.rbCurfewModeAllowList)
                isUpdatingModeUi = false
                onWeakeningIntercept(LockTargetIds.CURFEW_APP_MODE, REQ_UNLOCK_APP_MODE) {
                    selectedAppMode = FortressAppMode.BLOCK_LIST
                    applyModeUiState()
                    onDirtyStateChanged()
                }
                return@setOnCheckedChangeListener
            }
            if (targetMode == FortressAppMode.ALLOW_LIST) onStrengthened(LockTargetIds.CURFEW_APP_MODE)
            selectedAppMode = targetMode
            applyModeUiState()
            onDirtyStateChanged()
        }

        switchCurfewInternetKill.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (selectedAppMode == FortressAppMode.BLOCK_LIST) {
                setSwitchSilently(switchCurfewInternetKill, false)
                return@setOnCheckedChangeListener
            }
            if (!isChecked && isCurfewInternetKillEnabled && shouldInterceptWeakening(LockTargetIds.CURFEW_INTERNET_KILL)) {
                setSwitchSilently(switchCurfewInternetKill, true)
                onWeakeningIntercept(LockTargetIds.CURFEW_INTERNET_KILL, REQ_UNLOCK_INTERNET_KILL) {
                    setSwitchSilently(switchCurfewInternetKill, false)
                    isCurfewInternetKillEnabled = false
                    onDirtyStateChanged()
                }
                return@setOnCheckedChangeListener
            }
            if (isChecked) onStrengthened(LockTargetIds.CURFEW_INTERNET_KILL)
            isCurfewInternetKillEnabled = isChecked
            onDirtyStateChanged()
        }

        btnChangeStartTime.setOnClickListener {
            showTimePicker(TAG_PICKER_START, selectedStartHour, selectedStartMinute, activity.getString(R.string.guardian_curfew_start_label), onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
        }

        btnChangeEndTime.setOnClickListener {
            showTimePicker(TAG_PICKER_END, selectedEndHour, selectedEndMinute, activity.getString(R.string.guardian_curfew_end_label), onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
        }

        btnChangeWeekendStartTime.setOnClickListener {
            showTimePicker(TAG_PICKER_WEEKEND_START, selectedWeekendStartHour, selectedWeekendStartMinute, activity.getString(R.string.guardian_weekend_curfew_start_label), onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
        }

        btnChangeWeekendEndTime.setOnClickListener {
            showTimePicker(TAG_PICKER_WEEKEND_END, selectedWeekendEndHour, selectedWeekendEndMinute, activity.getString(R.string.guardian_weekend_curfew_end_label), onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
        }

        btnSelectCurfewApps.setOnClickListener {
            if (activity.isFinishing || activity.isDestroyed || activity.supportFragmentManager.isStateSaved) {
                return@setOnClickListener
            }
            if (activity.supportFragmentManager.findFragmentByTag(CurfewAppPickerBottomSheet.TAG) != null) return@setOnClickListener
            val sheet = CurfewAppPickerBottomSheet.newInstance(
                isRemote = isRemote,
                wardId = wardId,
                initialWhitelist = selectedCurfewWhitelist,
                initialVpnBypass = selectedCurfewVpnBypass,
                blacklist = initialBlacklist,
                allowNetSelection = selectedAppMode == FortressAppMode.ALLOW_LIST,
                pickerMode = selectedAppMode,
                initialBlocklist = selectedCurfewBlacklist
            )
            sheet.show(activity.supportFragmentManager, CurfewAppPickerBottomSheet.TAG)
        }

        btnSaveCurfewChanges.setOnClickListener {
            onSaveClicked()
        }
    }

    private fun setSwitchSilently(sw: MaterialSwitch, checked: Boolean) {
        val prev = isProgrammaticUiUpdate
        isProgrammaticUiUpdate = true
        try {
            sw.isChecked = checked
        } finally {
            isProgrammaticUiUpdate = prev
        }
    }

    private fun applyModeUiState() {
        isUpdatingModeUi = true
        val prevProg = isProgrammaticUiUpdate
        isProgrammaticUiUpdate = true
        try {
            val isBlockMode = selectedAppMode == FortressAppMode.BLOCK_LIST
            rgCurfewAppMode.check(
                if (isBlockMode) R.id.rbCurfewModeBlockList else R.id.rbCurfewModeAllowList
            )
            switchCurfewInternetKill.isChecked = !isBlockMode && isCurfewInternetKillEnabled
            switchCurfewInternetKill.isEnabled = controlsEnabled && !isBlockMode
            tvCurfewBlockListInternetNote.visibility = if (isBlockMode) View.VISIBLE else View.GONE
            tvCurfewAppsTitle.setText(
                if (isBlockMode) R.string.curfew_blocked_apps_title else R.string.curfew_allowed_apps_title
            )
            btnSelectCurfewApps.setText(
                if (isBlockMode) R.string.curfew_btn_edit_blocked_apps else R.string.curfew_btn_edit_allowed_apps
            )
        } finally {
            isProgrammaticUiUpdate = prevProg
            isUpdatingModeUi = false
        }
        updateAllowedAppsLabel()
    }

    fun updateAllowedAppsLabel() {
        if (selectedAppMode == FortressAppMode.BLOCK_LIST) {
            val count = selectedCurfewBlacklist.size
            tvCurfewAllowedAppsCount.text = if (count == 0) {
                activity.getString(R.string.curfew_blocked_apps_none)
            } else {
                activity.getString(R.string.curfew_blocked_apps_count_format, count)
            }
            updateNextEffectSummary()
            return
        }
        val allowedCount = selectedCurfewWhitelist.size
        val netCount = selectedCurfewVpnBypass.count { selectedCurfewWhitelist.contains(it) }
        tvCurfewAllowedAppsCount.text = when {
            allowedCount == 0 -> activity.getString(R.string.curfew_allowed_apps_none)
            netCount > 0 -> activity.getString(R.string.curfew_allowed_apps_count_with_net_format, allowedCount, netCount)
            else -> activity.getString(R.string.curfew_allowed_apps_count_format, allowedCount)
        }
        updateNextEffectSummary()
    }

    private fun formatTimeForLocale(h: Int, m: Int): String {
        val is24Hour = android.text.format.DateFormat.is24HourFormat(activity)
        val locale = Locale.getDefault()
        return if (is24Hour) {
            String.format(locale, "%02d:%02d", h, m)
        } else {
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, h)
            cal.set(Calendar.MINUTE, m)
            SimpleDateFormat("hh:mm a", locale).format(cal.time)
        }
    }

    fun updateNextEffectSummary() {
        if (!::tvCurfewNextEffectSummary.isInitialized) return
        if (!isCurfewEnabled) {
            tvCurfewNextEffectSummary.setText(R.string.curfew_next_effect_summary_disabled)
            return
        }
        val startFormatted = formatTimeForLocale(selectedStartHour, selectedStartMinute)
        val endFormatted = formatTimeForLocale(selectedEndHour, selectedEndMinute)
        if (selectedAppMode == FortressAppMode.BLOCK_LIST) {
            val blockedCount = selectedCurfewBlacklist.size
            val blockedText = activity.resources.getQuantityString(
                R.plurals.curfew_next_effect_blocked_plural,
                blockedCount,
                blockedCount
            )
            tvCurfewNextEffectSummary.text = activity.getString(
                R.string.curfew_next_effect_summary_block,
                startFormatted,
                endFormatted,
                blockedText
            )
        } else {
            val allowedCount = selectedCurfewWhitelist.size
            val exceptionsText = activity.resources.getQuantityString(
                R.plurals.curfew_next_effect_exceptions_plural,
                allowedCount,
                allowedCount
            )
            val netAllowedCount = if (!isCurfewInternetKillEnabled) {
                allowedCount
            } else {
                selectedCurfewVpnBypass.count { it in selectedCurfewWhitelist }
            }
            val templateRes = if (allowedCount > 0 && netAllowedCount > 0) {
                R.string.curfew_next_effect_summary_allow_net
            } else {
                R.string.curfew_next_effect_summary_allow_no_net
            }
            tvCurfewNextEffectSummary.text = activity.getString(
                templateRes,
                startFormatted,
                endFormatted,
                exceptionsText
            )
        }
    }

    fun updateTimingLabels() {
        btnChangeStartTime.text = formatTimeForLocale(selectedStartHour, selectedStartMinute)
        btnChangeEndTime.text = formatTimeForLocale(selectedEndHour, selectedEndMinute)
        btnChangeWeekendStartTime.text = formatTimeForLocale(selectedWeekendStartHour, selectedWeekendStartMinute)
        btnChangeWeekendEndTime.text = formatTimeForLocale(selectedWeekendEndHour, selectedWeekendEndMinute)
        updateNextEffectSummary()
    }

    fun hasUnsavedChanges(initialPolicy: DevicePolicyBundle): Boolean =
        isCurfewEnabled != initialPolicy.isCurfewEnabled ||
            selectedStartHour != initialPolicy.curfewStartHour ||
            selectedStartMinute != initialPolicy.curfewStartMinute ||
            selectedEndHour != initialPolicy.curfewEndHour ||
            selectedEndMinute != initialPolicy.curfewEndMinute ||
            isWeekendCurfewEnabled != initialPolicy.isWeekendCurfewEnabled ||
            selectedWeekendStartHour != initialPolicy.weekendCurfewStartHour ||
            selectedWeekendStartMinute != initialPolicy.weekendCurfewStartMinute ||
            selectedWeekendEndHour != initialPolicy.weekendCurfewEndHour ||
            selectedWeekendEndMinute != initialPolicy.weekendCurfewEndMinute ||
            isCurfewInternetKillEnabled != initialPolicy.isVpnBlackholeEnabled ||
            selectedAppMode != initialPolicy.curfewAppMode ||
            selectedCurfewWhitelist != initialPolicy.customCurfewWhitelistPackages ||
            selectedCurfewBlacklist != initialPolicy.customCurfewBlacklistPackages ||
            selectedCurfewVpnBypass != initialPolicy.curfewVpnBypassPackages

    fun applyCurfewEnabled(enabled: Boolean) {
        isCurfewEnabled = enabled
        if (switchCurfewMaster.isChecked != enabled) {
            setSwitchSilently(switchCurfewMaster, enabled)
        }
    }

    fun updateSaveButton(dirty: Boolean, isSaving: Boolean) {
        cardBottomBarCurfew.visibility = if (dirty) View.VISIBLE else View.GONE
        btnSaveCurfewChanges.isEnabled = dirty && !isSaving
        btnSaveCurfewChanges.alpha = if (dirty && !isSaving) 1.0f else 0.5f
        updateNextEffectSummary()
    }

    fun setControlsEnabled(enabled: Boolean) {
        controlsEnabled = enabled
        switchCurfewMaster.isEnabled = enabled
        btnChangeStartTime.isEnabled = enabled
        btnChangeEndTime.isEnabled = enabled
        switchWeekendCurfew.isEnabled = enabled
        btnChangeWeekendStartTime.isEnabled = enabled
        btnChangeWeekendEndTime.isEnabled = enabled
        rbCurfewModeBlockList.isEnabled = enabled
        rbCurfewModeAllowList.isEnabled = enabled
        switchCurfewInternetKill.isEnabled = enabled && selectedAppMode == FortressAppMode.ALLOW_LIST
        btnSelectCurfewApps.isEnabled = enabled
    }

    internal fun buildMergedPolicy(
        latest: DevicePolicyBundle,
        baseline: DevicePolicyBundle
    ): DevicePolicyBundle = latest.copy(
        isCurfewEnabled = PolicyMergeUtils.pickIfChanged(
            latest.isCurfewEnabled,
            baseline.isCurfewEnabled,
            isCurfewEnabled
        ),
        curfewStartHour = PolicyMergeUtils.pickIfChanged(
            latest.curfewStartHour,
            baseline.curfewStartHour,
            selectedStartHour
        ),
        curfewStartMinute = PolicyMergeUtils.pickIfChanged(
            latest.curfewStartMinute,
            baseline.curfewStartMinute,
            selectedStartMinute
        ),
        curfewEndHour = PolicyMergeUtils.pickIfChanged(
            latest.curfewEndHour,
            baseline.curfewEndHour,
            selectedEndHour
        ),
        curfewEndMinute = PolicyMergeUtils.pickIfChanged(
            latest.curfewEndMinute,
            baseline.curfewEndMinute,
            selectedEndMinute
        ),
        isWeekendCurfewEnabled = PolicyMergeUtils.pickIfChanged(
            latest.isWeekendCurfewEnabled,
            baseline.isWeekendCurfewEnabled,
            isWeekendCurfewEnabled
        ),
        weekendCurfewStartHour = PolicyMergeUtils.pickIfChanged(
            latest.weekendCurfewStartHour,
            baseline.weekendCurfewStartHour,
            selectedWeekendStartHour
        ),
        weekendCurfewStartMinute = PolicyMergeUtils.pickIfChanged(
            latest.weekendCurfewStartMinute,
            baseline.weekendCurfewStartMinute,
            selectedWeekendStartMinute
        ),
        weekendCurfewEndHour = PolicyMergeUtils.pickIfChanged(
            latest.weekendCurfewEndHour,
            baseline.weekendCurfewEndHour,
            selectedWeekendEndHour
        ),
        weekendCurfewEndMinute = PolicyMergeUtils.pickIfChanged(
            latest.weekendCurfewEndMinute,
            baseline.weekendCurfewEndMinute,
            selectedWeekendEndMinute
        ),
        isVpnBlackholeEnabled = PolicyMergeUtils.pickIfChanged(
            latest.isVpnBlackholeEnabled,
            baseline.isVpnBlackholeEnabled,
            isCurfewInternetKillEnabled
        ),
        curfewAppMode = PolicyMergeUtils.pickIfChanged(
            latest.curfewAppMode,
            baseline.curfewAppMode,
            selectedAppMode
        ),
        customCurfewWhitelistPackages = PolicyMergeUtils.mergeSet(
            latest.customCurfewWhitelistPackages,
            baseline.customCurfewWhitelistPackages,
            selectedCurfewWhitelist
        ),
        customCurfewBlacklistPackages = PolicyMergeUtils.mergeSet(
            latest.customCurfewBlacklistPackages,
            baseline.customCurfewBlacklistPackages,
            selectedCurfewBlacklist
        ),
        curfewVpnBypassPackages = PolicyMergeUtils.mergeSet(
            latest.curfewVpnBypassPackages,
            baseline.curfewVpnBypassPackages,
            selectedCurfewVpnBypass
        )
    )

    private fun reattachTimePickerListeners(
        onDirtyStateChanged: () -> Unit,
        onWeakeningIntercept: (targetId: String, reqKey: String, onAllowed: () -> Unit) -> Unit,
        isTimeWeakening: (isWeekend: Boolean, newStartH: Int, newStartM: Int, newEndH: Int, newEndM: Int) -> Boolean,
        onTimeWeakeningAuthorized: (isWeekend: Boolean, startH: Int, startM: Int, endH: Int, endM: Int) -> Unit
    ) {
        val tags = listOf(TAG_PICKER_START, TAG_PICKER_END, TAG_PICKER_WEEKEND_START, TAG_PICKER_WEEKEND_END)
        for (tag in tags) {
            val existing = activity.supportFragmentManager.findFragmentByTag(tag) as? MaterialTimePicker ?: continue
            existing.clearOnPositiveButtonClickListeners()
            existing.addOnPositiveButtonClickListener {
                applyPickedTime(tag, existing.hour, existing.minute, onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
            }
        }
    }

    private fun applyPickedTime(
        tag: String,
        hour: Int,
        minute: Int,
        onDirtyStateChanged: () -> Unit,
        onWeakeningIntercept: (targetId: String, reqKey: String, onAllowed: () -> Unit) -> Unit,
        isTimeWeakening: (isWeekend: Boolean, newStartH: Int, newStartM: Int, newEndH: Int, newEndM: Int) -> Boolean,
        onTimeWeakeningAuthorized: (isWeekend: Boolean, startH: Int, startM: Int, endH: Int, endM: Int) -> Unit
    ) {
        val isWeekend = tag == TAG_PICKER_WEEKEND_START || tag == TAG_PICKER_WEEKEND_END
        val newStartH = when (tag) {
            TAG_PICKER_START, TAG_PICKER_WEEKEND_START -> hour
            TAG_PICKER_END -> selectedStartHour
            TAG_PICKER_WEEKEND_END -> selectedWeekendStartHour
            else -> return
        }
        val newStartM = when (tag) {
            TAG_PICKER_START, TAG_PICKER_WEEKEND_START -> minute
            TAG_PICKER_END -> selectedStartMinute
            TAG_PICKER_WEEKEND_END -> selectedWeekendStartMinute
            else -> return
        }
        val newEndH = when (tag) {
            TAG_PICKER_END, TAG_PICKER_WEEKEND_END -> hour
            TAG_PICKER_START -> selectedEndHour
            TAG_PICKER_WEEKEND_START -> selectedWeekendEndHour
            else -> return
        }
        val newEndM = when (tag) {
            TAG_PICKER_END, TAG_PICKER_WEEKEND_END -> minute
            TAG_PICKER_START -> selectedEndMinute
            TAG_PICKER_WEEKEND_START -> selectedWeekendEndMinute
            else -> return
        }

        val commitTime = {
            if (isWeekend) {
                selectedWeekendStartHour = newStartH
                selectedWeekendStartMinute = newStartM
                selectedWeekendEndHour = newEndH
                selectedWeekendEndMinute = newEndM
            } else {
                selectedStartHour = newStartH
                selectedStartMinute = newStartM
                selectedEndHour = newEndH
                selectedEndMinute = newEndM
            }
            updateTimingLabels()
            onDirtyStateChanged()
        }

        if (isTimeWeakening(isWeekend, newStartH, newStartM, newEndH, newEndM)) {
            val targetId = if (isWeekend) LockTargetIds.CURFEW_WEEKEND else LockTargetIds.CURFEW_SCHEDULE
            val reqKey = if (isWeekend) REQ_UNLOCK_WEEKEND_TIME else REQ_UNLOCK_SCHEDULE
            onWeakeningIntercept(targetId, reqKey) {
                onTimeWeakeningAuthorized(isWeekend, newStartH, newStartM, newEndH, newEndM)
                commitTime()
            }
        } else {
            commitTime()
        }
    }

    private fun showTimePicker(
        tag: String,
        hour: Int,
        minute: Int,
        title: String,
        onDirtyStateChanged: () -> Unit,
        onWeakeningIntercept: (targetId: String, reqKey: String, onAllowed: () -> Unit) -> Unit,
        isTimeWeakening: (isWeekend: Boolean, newStartH: Int, newStartM: Int, newEndH: Int, newEndM: Int) -> Boolean,
        onTimeWeakeningAuthorized: (isWeekend: Boolean, startH: Int, startM: Int, endH: Int, endM: Int) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed || activity.supportFragmentManager.isStateSaved) return
        if (activity.supportFragmentManager.findFragmentByTag(tag) != null) return
        val is24Hour = android.text.format.DateFormat.is24HourFormat(activity)
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(if (is24Hour) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
            .setHour(hour)
            .setMinute(minute)
            .setTitleText(title)
            .build()

        picker.addOnPositiveButtonClickListener {
            applyPickedTime(tag, picker.hour, picker.minute, onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)
        }
        picker.show(activity.supportFragmentManager, tag)
    }

    companion object {
        private const val TAG_PICKER_START = "picker_start"
        private const val TAG_PICKER_END = "picker_end"
        private const val TAG_PICKER_WEEKEND_START = "picker_weekend_start"
        private const val TAG_PICKER_WEEKEND_END = "picker_weekend_end"
        internal const val REQ_UNLOCK_MASTER = "req_curfew_unlock_master"
        private const val REQ_UNLOCK_SCHEDULE = "req_curfew_unlock_schedule"
        internal const val REQ_UNLOCK_WEEKEND = "req_curfew_unlock_weekend"
        private const val REQ_UNLOCK_WEEKEND_TIME = "req_curfew_unlock_weekend_time"
        internal const val REQ_UNLOCK_APP_MODE = "req_curfew_unlock_app_mode"
        internal const val REQ_UNLOCK_INTERNET_KILL = "req_curfew_unlock_internet_kill"

        private const val KEY_START_HOUR = "draft_start_hour"
        private const val KEY_START_MINUTE = "draft_start_minute"
        private const val KEY_END_HOUR = "draft_end_hour"
        private const val KEY_END_MINUTE = "draft_end_minute"
        private const val KEY_WEEKEND_START_HOUR = "draft_weekend_start_hour"
        private const val KEY_WEEKEND_START_MINUTE = "draft_weekend_start_minute"
        private const val KEY_WEEKEND_END_HOUR = "draft_weekend_end_hour"
        private const val KEY_WEEKEND_END_MINUTE = "draft_weekend_end_minute"
        private const val KEY_CURFEW_ENABLED = "draft_curfew_enabled"
        private const val KEY_WEEKEND_ENABLED = "draft_weekend_enabled"
        private const val KEY_INTERNET_KILL_ENABLED = "draft_internet_kill_enabled"
        private const val KEY_APP_MODE = "draft_app_mode"
        private const val KEY_WHITELIST = "draft_whitelist"
        private const val KEY_BLACKLIST = "draft_blacklist"
        private const val KEY_VPN_BYPASS = "draft_vpn_bypass"
    }
}
