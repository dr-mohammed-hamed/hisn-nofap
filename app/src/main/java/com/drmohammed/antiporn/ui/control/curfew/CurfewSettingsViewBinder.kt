package com.drmohammed.antiporn.ui.control.curfew

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.ui.common.AppIconsEmptyBehavior
import com.drmohammed.antiporn.ui.common.AppIconsRenderKey
import com.drmohammed.antiporn.ui.common.AppIconsStackConfig
import com.drmohammed.antiporn.ui.common.HisnAppIconsStackRenderer
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Mutable UI state holder and view binder for [CurfewSettingsActivity],
 * isolating view wiring, time formatting, and dirty-state tracking.
 */
internal class CurfewSettingsViewBinder(
    private val activity: CurfewSettingsActivity,
    private var currentIsRemote: Boolean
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
    private lateinit var rowCurfewMaster: View
    private lateinit var switchCurfewMaster: MaterialSwitch
    private lateinit var btnChangeStartTime: MaterialButton
    private lateinit var btnChangeEndTime: MaterialButton
    private lateinit var switchWeekendCurfew: MaterialSwitch
    private lateinit var layoutWeekendTimingContent: View
    private lateinit var btnChangeWeekendStartTime: MaterialButton
    private lateinit var btnChangeWeekendEndTime: MaterialButton
    private lateinit var switchCurfewInternetKill: MaterialSwitch
    private lateinit var tgCurfewAppMode: MaterialButtonToggleGroup
    private lateinit var btnCurfewModeBlockList: MaterialButton
    private lateinit var btnCurfewModeAllowList: MaterialButton
    private lateinit var rowCurfewAppsSelector: View
    private lateinit var layoutCurfewAppIcons: LinearLayout
    private lateinit var tvCurfewBlockListInternetNote: TextView
    private lateinit var tvCurfewAppsTitle: TextView
    private lateinit var tvCurfewAllowedAppsCount: TextView
    private lateinit var tvCurfewNextEffectSummary: TextView
    private lateinit var cardBottomBarCurfew: View
    private lateinit var btnSaveCurfewChanges: MaterialButton
    private val trackedIconViews = mutableListOf<ImageView>()
    private var lastRenderedIconsKey: AppIconsRenderKey? = null
    private var labelResolveJob: Job? = null
    private var labelResolveGeneration: Int = 0

    fun bindViews(canGoBack: () -> Boolean) {
        toolbar = activity.findViewById(R.id.toolbarCurfew)
        toolbar.setNavigationOnClickListener {
            if (canGoBack()) {
                activity.onBackPressedDispatcher.onBackPressed()
            }
        }

        rowCurfewMaster = activity.findViewById(R.id.rowCurfewMaster)
        switchCurfewMaster = activity.findViewById(R.id.switchCurfewMaster)
        ViewCompat.setAccessibilityDelegate(rowCurfewMaster, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Switch::class.java.name
                info.isCheckable = true
                info.setChecked(
                    if (switchCurfewMaster.isChecked) {
                        AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
                    } else {
                        AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
                    }
                )
            }
        })
        btnChangeStartTime = activity.findViewById(R.id.btnChangeStartTime)
        btnChangeEndTime = activity.findViewById(R.id.btnChangeEndTime)
        switchWeekendCurfew = activity.findViewById(R.id.switchWeekendCurfew)
        layoutWeekendTimingContent = activity.findViewById(R.id.layoutWeekendTimingContent)
        btnChangeWeekendStartTime = activity.findViewById(R.id.btnChangeWeekendStartTime)
        btnChangeWeekendEndTime = activity.findViewById(R.id.btnChangeWeekendEndTime)
        tgCurfewAppMode = activity.findViewById(R.id.tgCurfewAppMode)
        btnCurfewModeBlockList = activity.findViewById(R.id.btnCurfewModeBlockList)
        btnCurfewModeAllowList = activity.findViewById(R.id.btnCurfewModeAllowList)
        rowCurfewAppsSelector = activity.findViewById(R.id.rowCurfewAppsSelector)
        layoutCurfewAppIcons = activity.findViewById(R.id.layoutCurfewAppIcons)
        layoutCurfewAppIcons.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        switchCurfewInternetKill = activity.findViewById(R.id.switchCurfewInternetKill)
        tvCurfewBlockListInternetNote = activity.findViewById(R.id.tvCurfewBlockListInternetNote)
        tvCurfewAppsTitle = activity.findViewById(R.id.tvCurfewAppsTitle)
        tvCurfewAllowedAppsCount = activity.findViewById(R.id.tvCurfewAllowedAppsCount)
        tvCurfewNextEffectSummary = activity.findViewById(R.id.tvCurfewNextEffectSummary)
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
        currentIsRemote = isRemote
        reattachTimePickerListeners(onDirtyStateChanged, onWeakeningIntercept, isTimeWeakening, onTimeWeakeningAuthorized)

        rowCurfewMaster.setOnClickListener {
            if (controlsEnabled && switchCurfewMaster.isEnabled) {
                switchCurfewMaster.toggle()
            }
        }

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

        tgCurfewAppMode.clearOnButtonCheckedListeners()
        tgCurfewAppMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingModeUi) return@addOnButtonCheckedListener
            val targetMode = if (checkedId == R.id.btnCurfewModeBlockList) {
                FortressAppMode.BLOCK_LIST
            } else {
                FortressAppMode.ALLOW_LIST
            }
            if (selectedAppMode == FortressAppMode.ALLOW_LIST &&
                targetMode == FortressAppMode.BLOCK_LIST &&
                shouldInterceptWeakening(LockTargetIds.CURFEW_APP_MODE)
            ) {
                isUpdatingModeUi = true
                try {
                    tgCurfewAppMode.check(R.id.btnCurfewModeAllowList)
                } finally {
                    isUpdatingModeUi = false
                }
                onWeakeningIntercept(LockTargetIds.CURFEW_APP_MODE, REQ_UNLOCK_APP_MODE) {
                    selectedAppMode = FortressAppMode.BLOCK_LIST
                    applyModeUiState()
                    onDirtyStateChanged()
                }
                return@addOnButtonCheckedListener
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

        rowCurfewAppsSelector.setOnClickListener {
            if (!controlsEnabled) return@setOnClickListener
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
            tgCurfewAppMode.check(
                if (isBlockMode) R.id.btnCurfewModeBlockList else R.id.btnCurfewModeAllowList
            )
            switchCurfewInternetKill.isChecked = !isBlockMode && isCurfewInternetKillEnabled
            switchCurfewInternetKill.isEnabled = controlsEnabled && !isBlockMode
            tvCurfewBlockListInternetNote.visibility = if (isBlockMode) View.VISIBLE else View.GONE
        } finally {
            isProgrammaticUiUpdate = prevProg
            isUpdatingModeUi = false
        }
        updateAllowedAppsLabel()
    }

    fun updateAllowedAppsLabel() {
        val isBlockMode = selectedAppMode == FortressAppMode.BLOCK_LIST
        val activePackages = HisnAppIconsStackRenderer.normalizePackages(
            if (isBlockMode) selectedCurfewBlacklist else selectedCurfewWhitelist
        )
        val internetBadges = if (isBlockMode) {
            emptySet()
        } else {
            HisnAppIconsStackRenderer.normalizePackages(selectedCurfewVpnBypass)
                .intersect(activePackages)
        }
        val initialItems = HisnAppIconsStackRenderer.resolveSortedItems(
            context = activity,
            packages = activePackages,
            isLocalMode = !currentIsRemote,
            allowPackageManagerLookup = false
        )
        renderAppsSection(
            isBlockMode = isBlockMode,
            items = initialItems,
            internetBadges = internetBadges
        )

        labelResolveJob?.cancel()
        val generation = ++labelResolveGeneration
        if (currentIsRemote || activePackages.isEmpty()) return

        val appContext = activity.applicationContext
        val capturedMode = selectedAppMode
        val capturedRemote = currentIsRemote
        val capturedBadges = internetBadges
        val capturedPackages = activePackages
        labelResolveJob = activity.lifecycleScope.launch {
            val resolvedItems = withContext(Dispatchers.IO) {
                HisnAppIconsStackRenderer.resolveSortedItems(
                    context = appContext,
                    packages = capturedPackages,
                    isLocalMode = !capturedRemote,
                    allowPackageManagerLookup = true
                )
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (generation != labelResolveGeneration ||
                capturedMode != selectedAppMode ||
                capturedRemote != currentIsRemote
            ) {
                return@launch
            }
            if (resolvedItems != initialItems) {
                renderAppsSection(
                    isBlockMode = capturedMode == FortressAppMode.BLOCK_LIST,
                    items = resolvedItems,
                    internetBadges = capturedBadges
                )
            }
        }
    }

    private fun renderAppsSection(
        isBlockMode: Boolean,
        items: List<com.drmohammed.antiporn.ui.common.AppIconStackItem>,
        internetBadges: Set<String>
    ) {
        if (isBlockMode) {
            val count = items.size
            tvCurfewAppsTitle.text = if (count == 0) {
                activity.getString(R.string.curfew_blocked_apps_title)
            } else {
                activity.resources.getQuantityString(R.plurals.curfew_blocked_apps_count, count, count)
            }
            tvCurfewAllowedAppsCount.text = HisnAppIconsStackRenderer.formatNamesSummary(
                names = items.map { it.appName },
                separator = activity.getString(R.string.list_separator),
                emptyFallback = activity.getString(R.string.curfew_blocked_apps_none)
            ) { head, remaining ->
                activity.resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
            }
        } else {
            val allowedCount = items.size
            val netCount = internetBadges.size
            tvCurfewAppsTitle.text = when {
                allowedCount == 0 -> activity.getString(R.string.curfew_allowed_apps_title)
                netCount > 0 -> activity.getString(R.string.curfew_allowed_apps_count_with_net_format, allowedCount, netCount)
                else -> activity.resources.getQuantityString(R.plurals.curfew_allowed_apps_count, allowedCount, allowedCount)
            }
            tvCurfewAllowedAppsCount.text = HisnAppIconsStackRenderer.formatNamesSummary(
                names = items.map { it.appName },
                separator = activity.getString(R.string.list_separator),
                emptyFallback = activity.getString(R.string.curfew_allowed_apps_none)
            ) { head, remaining ->
                activity.resources.getQuantityString(R.plurals.waqfa_target_apps_summary_more, remaining, head, remaining)
            }
        }

        val config = AppIconsStackConfig(
            maxVisible = MAX_PREVIEW_ICONS,
            emptyBehavior = AppIconsEmptyBehavior.PLACEHOLDER_CIRCLE
        )
        val renderKey = HisnAppIconsStackRenderer.buildRenderKey(
            items = items,
            isLocalMode = !currentIsRemote,
            config = config,
            internetBadgePackages = internetBadges,
            scopeTag = selectedAppMode.name
        )
        if (renderKey != lastRenderedIconsKey) {
            HisnAppIconsStackRenderer.render(
                container = layoutCurfewAppIcons,
                items = items,
                isLocalMode = !currentIsRemote,
                trackedViews = trackedIconViews,
                config = config,
                internetBadgePackages = internetBadges
            )
            lastRenderedIconsKey = renderKey
        }
        updateNextEffectSummary()
    }

    fun cancelIconLoads() {
        labelResolveJob?.cancel()
        labelResolveJob = null
        lastRenderedIconsKey = null
        HisnAppIconsStackRenderer.cancelLoads(trackedIconViews)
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
        rowCurfewMaster.isEnabled = enabled
        switchCurfewMaster.isEnabled = enabled
        btnChangeStartTime.isEnabled = enabled
        btnChangeEndTime.isEnabled = enabled
        switchWeekendCurfew.isEnabled = enabled
        btnChangeWeekendStartTime.isEnabled = enabled
        btnChangeWeekendEndTime.isEnabled = enabled
        tgCurfewAppMode.isEnabled = enabled
        btnCurfewModeBlockList.isEnabled = enabled
        btnCurfewModeAllowList.isEnabled = enabled
        switchCurfewInternetKill.isEnabled = enabled && selectedAppMode == FortressAppMode.ALLOW_LIST
        rowCurfewAppsSelector.isEnabled = enabled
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
        private const val MAX_PREVIEW_ICONS = 4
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
