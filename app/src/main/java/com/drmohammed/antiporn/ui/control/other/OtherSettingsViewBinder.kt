package com.drmohammed.antiporn.ui.control.other

import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.TextView
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.IslamicTimeZoneRegistry
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.shields.XiaomiDualAppsHelper
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout

/**
 * UI-only polarity adapter for inverted legacy policy flags in [OtherSettingsActivity].
 * Never mutates or renames persisted Room/Prefs/Firestore fields.
 */
internal object OtherSettingsUiPolarity {
    fun toPreventSwitchChecked(storedAllowFlag: Boolean): Boolean = !storedAllowFlag
    fun toStoredAllowFlag(preventSwitchChecked: Boolean): Boolean = !preventSwitchChecked
}

/**
 * Holds bound view references and handles state-to-view rendering for [OtherSettingsActivity].
 */
internal class OtherSettingsViewBinder(
    private val activity: OtherSettingsActivity,
    private val isRemote: Boolean
) {
    lateinit var rootLayout: View
    lateinit var toolbar: MaterialToolbar
    lateinit var switchLockDateTime: MaterialSwitch
    lateinit var tvTimezoneBadge: TextView
    lateinit var tilTimezonePicker: TextInputLayout
    lateinit var actvTimezonePicker: AutoCompleteTextView
    lateinit var btnAutoDetectTimezone: MaterialButton
    lateinit var btnResetToMakkah: MaterialButton
    lateinit var switchAllowAppsDataClearing: MaterialSwitch
    lateinit var tvDeviceSpecificSettingsHeader: TextView
    lateinit var cardAllowDualApps: View
    lateinit var switchAllowDualApps: MaterialSwitch
    lateinit var cardShowGalaxyStore: View
    lateinit var btnOpenGalaxyStore: MaterialButton
    lateinit var btnPinGalaxyStoreShortcut: MaterialButton
    lateinit var switchBackgroundKeepAlive: MaterialSwitch
    lateinit var switchRecentsLockGuard: MaterialSwitch
    lateinit var cardRecentsLockGuardBankingHint: View
    lateinit var btnRecentsLockGuardHowItWorks: MaterialButton
    lateinit var switchBlockTethering: MaterialSwitch
    lateinit var tvBackgroundKeepAliveOemHint: TextView
    lateinit var cardBottomBarOtherSettings: View
    lateinit var btnSaveOtherSettingsChanges: MaterialButton

    var isProgrammaticUpdate = false

    fun bindViews(initialPolicy: DevicePolicyBundle) {
        rootLayout = activity.findViewById(R.id.layoutRootOtherSettings)
        toolbar = activity.findViewById(R.id.toolbarOtherSettings)
        toolbar.setNavigationOnClickListener { activity.onBackPressedDispatcher.onBackPressed() }

        switchLockDateTime = activity.findViewById<MaterialSwitch>(R.id.switchLockDateTime).apply { isSaveEnabled = false }
        tvTimezoneBadge = activity.findViewById(R.id.tvTimezoneBadge)
        tilTimezonePicker = activity.findViewById(R.id.tilTimezonePicker)
        actvTimezonePicker = activity.findViewById(R.id.actvTimezonePicker)
        btnAutoDetectTimezone = activity.findViewById(R.id.btnAutoDetectTimezone)
        btnResetToMakkah = activity.findViewById(R.id.btnResetToMakkah)
        switchAllowAppsDataClearing = activity.findViewById<MaterialSwitch>(R.id.switchAllowAppsDataClearing).apply { isSaveEnabled = false }
        switchBlockTethering = activity.findViewById<MaterialSwitch>(R.id.switchBlockTethering).apply { isSaveEnabled = false }
        tvDeviceSpecificSettingsHeader = activity.findViewById(R.id.tvDeviceSpecificSettingsHeader)
        cardAllowDualApps = activity.findViewById(R.id.cardAllowDualApps)
        switchAllowDualApps = activity.findViewById<MaterialSwitch>(R.id.switchAllowDualApps).apply { isSaveEnabled = false }

        val showDualApps = shouldShowDualAppsToggle(initialPolicy)
        cardAllowDualApps.visibility = if (showDualApps) View.VISIBLE else View.GONE
        tvDeviceSpecificSettingsHeader.visibility =
            if (showDualApps && isRemote && initialPolicy.wardSupportsDualApps == null) View.VISIBLE else View.GONE

        cardShowGalaxyStore = activity.findViewById(R.id.cardShowGalaxyStore)
        btnOpenGalaxyStore = activity.findViewById(R.id.btnOpenGalaxyStore)
        btnPinGalaxyStoreShortcut = activity.findViewById(R.id.btnPinGalaxyStoreShortcut)
        OtherSettingsGalaxyStoreHelper.bindCard(
            activity = activity,
            isRemote = isRemote,
            cardShowGalaxyStore = cardShowGalaxyStore,
            btnOpenGalaxyStore = btnOpenGalaxyStore,
            btnPinGalaxyStoreShortcut = btnPinGalaxyStoreShortcut
        )

        switchBackgroundKeepAlive = activity.findViewById<MaterialSwitch>(R.id.switchBackgroundKeepAlive).apply { isSaveEnabled = false }
        switchRecentsLockGuard = activity.findViewById<MaterialSwitch>(R.id.switchRecentsLockGuard).apply { isSaveEnabled = false }
        cardRecentsLockGuardBankingHint = activity.findViewById(R.id.cardRecentsLockGuardBankingHint)
        btnRecentsLockGuardHowItWorks = activity.findViewById(R.id.btnRecentsLockGuardHowItWorks)
        tvBackgroundKeepAliveOemHint = activity.findViewById(R.id.tvBackgroundKeepAliveOemHint)
        cardBottomBarOtherSettings = activity.findViewById(R.id.cardBottomBarOtherSettings)
        btnSaveOtherSettingsChanges = activity.findViewById(R.id.btnSaveOtherSettingsChanges)

        val timezoneOptions = IslamicTimeZoneRegistry.getAllOptions()
        actvTimezonePicker.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, timezoneOptions))
    }

    fun applyDraftToViews(draft: OtherSettingsDraftController) {
        isProgrammaticUpdate = true
        try {
            switchLockDateTime.isChecked = draft.isDateTimeLocked
            // UI-only polarity inversion: ON ("Prevent") maps to stored allow=false.
            switchAllowAppsDataClearing.isChecked = OtherSettingsUiPolarity.toPreventSwitchChecked(draft.isClearAppDataAllowed)
            switchAllowDualApps.isChecked = OtherSettingsUiPolarity.toPreventSwitchChecked(draft.isDualAppsAllowed)
            switchBackgroundKeepAlive.isChecked = draft.isBackgroundKeepAliveEnabled
            switchRecentsLockGuard.isChecked = draft.isRecentsLockGuardEnabled
            switchBlockTethering.isChecked = draft.isTetheringBlocked
            updateBackgroundKeepAliveOemHint(draft.isBackgroundKeepAliveEnabled)
            updateRecentsLockGuardBankingHint(draft.isRecentsLockGuardEnabled)
            updateTimezoneViews(draft.selectedTimeZoneId)
        } finally {
            isProgrammaticUpdate = false
        }
    }

    fun setSwitchSilently(sw: MaterialSwitch, checked: Boolean) {
        isProgrammaticUpdate = true
        try {
            sw.isChecked = checked
        } finally {
            isProgrammaticUpdate = false
        }
    }

    fun updateBackgroundKeepAliveOemHint(isBackgroundKeepAliveEnabled: Boolean) {
        val showHint = isBackgroundKeepAliveEnabled && !isRemote && BatteryExemptionHelper.isAggressiveOemRom()
        tvBackgroundKeepAliveOemHint.visibility = if (showHint) View.VISIBLE else View.GONE
    }

    fun updateRecentsLockGuardBankingHint(isRecentsLockGuardEnabled: Boolean) {
        val showHint = isRecentsLockGuardEnabled && !isRemote
        cardRecentsLockGuardBankingHint.visibility = if (showHint) View.VISIBLE else View.GONE
    }

    fun updateTimezoneViews(selectedTimeZoneId: String) {
        val useEnglish = OtherSettingsDialogs.isEnglishUiActive(activity)
        val option = IslamicTimeZoneRegistry.findByIanaId(selectedTimeZoneId)
        val cityName = option.primaryCity(useEnglish)
        tvTimezoneBadge.text = activity.getString(R.string.guardian_timezone_badge_format, option.getLiveOffsetLabel(), cityName)
        actvTimezonePicker.setText(option.displayText(useEnglish), false)
    }

    fun updateSaveButtonState(isSaving: Boolean, dirty: Boolean, onBackEnabledChanged: (Boolean) -> Unit) {
        val controlsEnabled = !isSaving
        switchLockDateTime.isEnabled = controlsEnabled
        switchAllowAppsDataClearing.isEnabled = controlsEnabled
        switchAllowDualApps.isEnabled = controlsEnabled
        switchBackgroundKeepAlive.isEnabled = controlsEnabled
        switchRecentsLockGuard.isEnabled = controlsEnabled
        switchBlockTethering.isEnabled = controlsEnabled
        actvTimezonePicker.isEnabled = controlsEnabled
        tilTimezonePicker.isEnabled = controlsEnabled
        btnAutoDetectTimezone.isEnabled = controlsEnabled
        btnResetToMakkah.isEnabled = controlsEnabled
        val canSave = dirty && controlsEnabled
        cardBottomBarOtherSettings.isVisible = isRemote && dirty
        btnSaveOtherSettingsChanges.isEnabled = canSave
        btnSaveOtherSettingsChanges.alpha = if (canSave) 1.0f else 0.5f
        onBackEnabledChanged(isSaving || (isRemote && dirty))
    }

    private fun shouldShowDualAppsToggle(initialPolicy: DevicePolicyBundle): Boolean {
        if (isRemote) return initialPolicy.wardSupportsDualApps != false
        if (OemProvisioningHelper.isXiaomi()) return true
        return XiaomiDualAppsHelper.isEnginePresent(activity)
    }
}
