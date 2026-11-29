package com.drmohammed.antiporn.ui.control.curfew

import android.os.Bundle
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.fortress.model.FortressAppMode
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
    private var controlsEnabled = true

    private lateinit var toolbar: MaterialToolbar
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
    private lateinit var btnSelectCurfewApps: MaterialButton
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
        btnSelectCurfewApps = activity.findViewById(R.id.btnSelectCurfewApps)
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

        switchCurfewMaster.isChecked = isCurfewEnabled
        switchWeekendCurfew.isChecked = isWeekendCurfewEnabled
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

        switchCurfewMaster.isChecked = isCurfewEnabled
        switchWeekendCurfew.isChecked = isWeekendCurfewEnabled
        layoutWeekendTimingContent.visibility = if (isWeekendCurfewEnabled) View.VISIBLE else View.GONE
        applyModeUiState()
    }

    fun setupListeners(
        isRemote: Boolean,
        wardId: String,
        initialBlacklist: Set<String>,
        onDirtyStateChanged: () -> Unit,
        onSaveClicked: () -> Unit
    ) {
        reattachTimePickerListeners(onDirtyStateChanged)

        switchCurfewMaster.setOnCheckedChangeListener { _, isChecked ->
            isCurfewEnabled = isChecked
            onDirtyStateChanged()
        }

        switchWeekendCurfew.setOnCheckedChangeListener { _, isChecked ->
            isWeekendCurfewEnabled = isChecked
            layoutWeekendTimingContent.visibility = if (isChecked) View.VISIBLE else View.GONE
            onDirtyStateChanged()
        }

        rgCurfewAppMode.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingModeUi) return@setOnCheckedChangeListener
            selectedAppMode = if (checkedId == R.id.rbCurfewModeBlockList) {
                FortressAppMode.BLOCK_LIST
            } else {
                FortressAppMode.ALLOW_LIST
            }
            applyModeUiState()
            onDirtyStateChanged()
        }

        switchCurfewInternetKill.setOnCheckedChangeListener { _, isChecked ->
            if (selectedAppMode == FortressAppMode.BLOCK_LIST) {
                switchCurfewInternetKill.isChecked = false
                return@setOnCheckedChangeListener
            }
            isCurfewInternetKillEnabled = isChecked
            onDirtyStateChanged()
        }

        btnChangeStartTime.setOnClickListener {
            showTimePicker(TAG_PICKER_START, selectedStartHour, selectedStartMinute, activity.getString(R.string.guardian_curfew_start_label), onDirtyStateChanged)
        }

        btnChangeEndTime.setOnClickListener {
            showTimePicker(TAG_PICKER_END, selectedEndHour, selectedEndMinute, activity.getString(R.string.guardian_curfew_end_label), onDirtyStateChanged)
        }

        btnChangeWeekendStartTime.setOnClickListener {
            showTimePicker(TAG_PICKER_WEEKEND_START, selectedWeekendStartHour, selectedWeekendStartMinute, activity.getString(R.string.guardian_weekend_curfew_start_label), onDirtyStateChanged)
        }

        btnChangeWeekendEndTime.setOnClickListener {
            showTimePicker(TAG_PICKER_WEEKEND_END, selectedWeekendEndHour, selectedWeekendEndMinute, activity.getString(R.string.guardian_weekend_curfew_end_label), onDirtyStateChanged)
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

    private fun applyModeUiState() {
        isUpdatingModeUi = true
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
            return
        }
        val allowedCount = selectedCurfewWhitelist.size
        val netCount = selectedCurfewVpnBypass.count { selectedCurfewWhitelist.contains(it) }
        tvCurfewAllowedAppsCount.text = when {
            allowedCount == 0 -> activity.getString(R.string.curfew_allowed_apps_none)
            netCount > 0 -> activity.getString(R.string.curfew_allowed_apps_count_with_net_format, allowedCount, netCount)
            else -> activity.getString(R.string.curfew_allowed_apps_count_format, allowedCount)
        }
    }

    fun updateTimingLabels() {
        val is24Hour = android.text.format.DateFormat.is24HourFormat(activity)
        val cal = Calendar.getInstance()

        fun format(h: Int, m: Int): String {
            return if (is24Hour) {
                String.format(Locale.US, "%02d:%02d", h, m)
            } else {
                cal.set(Calendar.HOUR_OF_DAY, h)
                cal.set(Calendar.MINUTE, m)
                SimpleDateFormat("hh:mm a", Locale.getDefault()).format(cal.time)
            }
        }

        btnChangeStartTime.text = format(selectedStartHour, selectedStartMinute)
        btnChangeEndTime.text = format(selectedEndHour, selectedEndMinute)
        btnChangeWeekendStartTime.text = format(selectedWeekendStartHour, selectedWeekendStartMinute)
        btnChangeWeekendEndTime.text = format(selectedWeekendEndHour, selectedWeekendEndMinute)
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
            switchCurfewMaster.isChecked = enabled
        }
    }

    fun updateSaveButton(dirty: Boolean, isSaving: Boolean) {
        btnSaveCurfewChanges.isEnabled = dirty && !isSaving
        btnSaveCurfewChanges.alpha = if (dirty && !isSaving) 1.0f else 0.5f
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

    @VisibleForTesting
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

    private fun reattachTimePickerListeners(onDirtyStateChanged: () -> Unit) {
        val tags = listOf(TAG_PICKER_START, TAG_PICKER_END, TAG_PICKER_WEEKEND_START, TAG_PICKER_WEEKEND_END)
        for (tag in tags) {
            val existing = activity.supportFragmentManager.findFragmentByTag(tag) as? MaterialTimePicker ?: continue
            existing.clearOnPositiveButtonClickListeners()
            existing.addOnPositiveButtonClickListener {
                applyPickedTime(tag, existing.hour, existing.minute, onDirtyStateChanged)
            }
        }
    }

    private fun applyPickedTime(tag: String, hour: Int, minute: Int, onDirtyStateChanged: () -> Unit) {
        when (tag) {
            TAG_PICKER_START -> {
                selectedStartHour = hour
                selectedStartMinute = minute
            }
            TAG_PICKER_END -> {
                selectedEndHour = hour
                selectedEndMinute = minute
            }
            TAG_PICKER_WEEKEND_START -> {
                selectedWeekendStartHour = hour
                selectedWeekendStartMinute = minute
            }
            TAG_PICKER_WEEKEND_END -> {
                selectedWeekendEndHour = hour
                selectedWeekendEndMinute = minute
            }
            else -> return
        }
        updateTimingLabels()
        onDirtyStateChanged()
    }

    private fun showTimePicker(tag: String, hour: Int, minute: Int, title: String, onDirtyStateChanged: () -> Unit) {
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
            applyPickedTime(tag, picker.hour, picker.minute, onDirtyStateChanged)
        }
        picker.show(activity.supportFragmentManager, tag)
    }

    companion object {
        private const val TAG_PICKER_START = "picker_start"
        private const val TAG_PICKER_END = "picker_end"
        private const val TAG_PICKER_WEEKEND_START = "picker_weekend_start"
        private const val TAG_PICKER_WEEKEND_END = "picker_weekend_end"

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
