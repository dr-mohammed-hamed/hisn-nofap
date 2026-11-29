package com.drmohammed.antiporn.fortress.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityFortressEditorBinding
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.ui.control.curfew.CurfewAppPickerBottomSheet

/**
 * View binder managing form inputs, duration chips, emergency invariants,
 * and allowed-apps state for [FortressEditorActivity].
 */
internal class FortressEditorViewBinder(
    private val activity: FortressEditorActivity,
    private val binding: ActivityFortressEditorBinding
) {
    var selectedAllowedPackages: Set<String> = emptySet()
    var selectedBlockedPackages: Set<String> = emptySet()
    var selectedVpnBypassPackages: Set<String> = emptySet()
    var selectedAppMode: FortressAppMode = FortressAppMode.ALLOW_LIST
    var isInternetCutEnabled: Boolean = true
    var isEmergency: Boolean = false
    var isNewCustom: Boolean = true
    private var isUpdatingModeUi: Boolean = false
    private var existingSortOrder: Int = 0
    private var existingId: String = ""

    fun bindInitialProfile(
        existingProfile: FortressProfile?,
        config: FortressesConfig,
        savedInstanceState: Bundle?
    ) {
        isNewCustom = existingProfile == null
        isEmergency = existingProfile?.isEmergency == true
        existingId = existingProfile?.id.orEmpty()
        existingSortOrder = existingProfile?.sortOrder
            ?: ((config.getCustomFortresses().maxOfOrNull { it.sortOrder } ?: 0) + 1)

        binding.toolbarFortressEditor.setTitle(
            when {
                isEmergency -> R.string.fortress_editor_title_emergency
                isNewCustom -> R.string.fortress_editor_title_create
                else -> R.string.fortress_editor_title_edit
            }
        )

        val defaultName = if (isEmergency) {
            existingProfile?.resolveDisplayName(activity)
                ?: activity.getString(R.string.fortress_emergency_default_name)
        } else {
            existingProfile?.name.orEmpty()
        }
        val initialDuration = existingProfile?.durationMinutes ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES
        selectedAppMode = when {
            isEmergency -> FortressAppMode.ALLOW_LIST
            isNewCustom -> FortressAppMode.BLOCK_LIST
            else -> existingProfile?.appMode ?: FortressAppMode.ALLOW_LIST
        }
        isInternetCutEnabled = when {
            isEmergency -> true
            isNewCustom -> false
            else -> existingProfile?.isInternetCutEnabled ?: (selectedAppMode == FortressAppMode.ALLOW_LIST)
        }
        selectedAllowedPackages = existingProfile?.allowedPackages ?: emptySet()
        selectedBlockedPackages = if (isEmergency) emptySet() else (existingProfile?.blockedPackages ?: emptySet())
        selectedVpnBypassPackages = if (isEmergency || selectedAppMode == FortressAppMode.BLOCK_LIST || !isInternetCutEnabled) {
            emptySet()
        } else {
            existingProfile?.vpnBypassPackages ?: emptySet()
        }

        binding.etFortressName.setText(defaultName)
        applyDurationSelection(initialDuration)

        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_INTERNET_CUT)) {
            binding.etFortressName.setText(savedInstanceState.getString(KEY_NAME, defaultName))
            if (!isEmergency) {
                selectedAppMode = FortressAppMode.fromWire(savedInstanceState.getString(KEY_APP_MODE))
                selectedBlockedPackages = savedInstanceState.getStringArrayList(KEY_BLOCKED)?.toSet() ?: emptySet()
            }
            isInternetCutEnabled = if (isEmergency) true else savedInstanceState.getBoolean(KEY_INTERNET_CUT, false)
            selectedAllowedPackages = savedInstanceState.getStringArrayList(KEY_ALLOWED)?.toSet() ?: emptySet()
            selectedVpnBypassPackages = if (isEmergency || selectedAppMode == FortressAppMode.BLOCK_LIST || !isInternetCutEnabled) {
                emptySet()
            } else {
                savedInstanceState.getStringArrayList(KEY_VPN_BYPASS)?.toSet() ?: emptySet()
            }
            val savedDuration = savedInstanceState.getInt(KEY_DURATION, initialDuration)
            applyDurationSelection(savedDuration)
        }

        binding.btnDeleteFortress.visibility = if (!isNewCustom && !isEmergency) View.VISIBLE else View.GONE
        applyModeUiState()
    }

    fun saveInstanceState(outState: Bundle) {
        outState.putString(KEY_NAME, binding.etFortressName.text?.toString().orEmpty())
        outState.putInt(KEY_DURATION, resolveSelectedDurationMinutes() ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES)
        outState.putString(KEY_APP_MODE, selectedAppMode.wireValue)
        outState.putBoolean(KEY_INTERNET_CUT, isInternetCutEnabled)
        outState.putStringArrayList(KEY_ALLOWED, ArrayList(selectedAllowedPackages))
        outState.putStringArrayList(KEY_BLOCKED, ArrayList(selectedBlockedPackages))
        outState.putStringArrayList(KEY_VPN_BYPASS, ArrayList(selectedVpnBypassPackages))
    }

    fun setupListeners(
        isRemote: Boolean,
        wardId: String,
        blacklistPackages: Set<String>,
        canGoBack: () -> Boolean,
        onSaveClicked: () -> Unit,
        onDeleteClicked: () -> Unit
    ) {
        binding.toolbarFortressEditor.setNavigationOnClickListener {
            if (canGoBack()) activity.onBackPressedDispatcher.onBackPressed()
        }

        binding.etFortressName.doAfterTextChanged {
            binding.tilFortressName.error = null
        }

        binding.etCustomMinutes.doAfterTextChanged {
            binding.tilCustomMinutes.error = null
        }

        binding.chipGroupDuration.setOnCheckedStateChangeListener { _, checkedIds ->
            val isCustom = checkedIds.contains(R.id.chipDurationCustom)
            binding.tilCustomMinutes.isVisible = isCustom
            if (!isCustom) {
                binding.tilCustomMinutes.error = null
            }
        }

        binding.rgFortressAppMode.setOnCheckedChangeListener { _, checkedId ->
            if (isEmergency || isUpdatingModeUi) return@setOnCheckedChangeListener
            selectedAppMode = if (checkedId == R.id.rbFortressModeBlockList) {
                FortressAppMode.BLOCK_LIST
            } else {
                FortressAppMode.ALLOW_LIST
            }
            applyModeUiState()
        }

        binding.switchFortressInternetCut.setOnCheckedChangeListener { _, isChecked ->
            if (isEmergency) {
                binding.switchFortressInternetCut.isChecked = true
                isInternetCutEnabled = true
                return@setOnCheckedChangeListener
            }
            if (selectedAppMode == FortressAppMode.BLOCK_LIST) {
                binding.switchFortressInternetCut.isChecked = false
                return@setOnCheckedChangeListener
            }
            isInternetCutEnabled = isChecked
            if (!isChecked) {
                selectedVpnBypassPackages = emptySet()
            }
            updateAllowedAppsSummary()
        }

        binding.btnSelectFortressApps.setOnClickListener {
            if (activity.isFinishing || activity.isDestroyed || activity.supportFragmentManager.isStateSaved) {
                return@setOnClickListener
            }
            if (activity.supportFragmentManager.findFragmentByTag(CurfewAppPickerBottomSheet.TAG) != null) {
                return@setOnClickListener
            }
            val effectiveMode = if (isEmergency) FortressAppMode.ALLOW_LIST else selectedAppMode
            val allowNetSelection = !isEmergency && effectiveMode == FortressAppMode.ALLOW_LIST && isInternetCutEnabled
            val sheet = CurfewAppPickerBottomSheet.newInstance(
                isRemote = isRemote,
                wardId = wardId,
                initialWhitelist = selectedAllowedPackages,
                initialVpnBypass = if (allowNetSelection) selectedVpnBypassPackages else emptySet(),
                blacklist = blacklistPackages,
                allowNetSelection = allowNetSelection,
                pickerMode = effectiveMode,
                initialBlocklist = selectedBlockedPackages
            )
            sheet.show(activity.supportFragmentManager, CurfewAppPickerBottomSheet.TAG)
        }

        binding.btnSaveFortress.setOnClickListener { onSaveClicked() }
        binding.btnDeleteFortress.setOnClickListener { onDeleteClicked() }
    }

    private fun applyModeUiState() {
        isUpdatingModeUi = true
        try {
            if (isEmergency) {
                binding.cardFortressAppMode.isVisible = false
                binding.switchFortressInternetCut.isChecked = true
                binding.switchFortressInternetCut.isEnabled = false
                binding.tvEmergencyInternetNote.isVisible = true
                binding.tvBlockListInternetNote.isVisible = false
                binding.tvEmergencyAppsNote.isVisible = true
                binding.tvFortressAppsTitle.setText(R.string.fortress_editor_allowed_apps_title)
                binding.btnSelectFortressApps.setText(R.string.fortress_editor_btn_select_apps)
            } else {
                binding.cardFortressAppMode.isVisible = true
                val isBlockMode = selectedAppMode == FortressAppMode.BLOCK_LIST
                binding.rgFortressAppMode.check(
                    if (isBlockMode) R.id.rbFortressModeBlockList else R.id.rbFortressModeAllowList
                )
                binding.switchFortressInternetCut.isChecked = !isBlockMode && isInternetCutEnabled
                binding.switchFortressInternetCut.isEnabled = !isBlockMode
                binding.tvEmergencyInternetNote.isVisible = false
                binding.tvBlockListInternetNote.isVisible = isBlockMode
                binding.tvEmergencyAppsNote.isVisible = false
                binding.tvFortressAppsTitle.setText(
                    if (isBlockMode) R.string.fortress_editor_blocked_apps_title
                    else R.string.fortress_editor_allowed_apps_title
                )
                binding.btnSelectFortressApps.setText(
                    if (isBlockMode) R.string.fortress_editor_btn_select_blocked_apps
                    else R.string.fortress_editor_btn_select_apps
                )
            }
        } finally {
            isUpdatingModeUi = false
        }
        updateAllowedAppsSummary()
    }

    fun updateAllowedAppsSummary() {
        if (!isEmergency && selectedAppMode == FortressAppMode.BLOCK_LIST) {
            val blockedCount = selectedBlockedPackages.size
            binding.tvFortressAllowedAppsCount.text = if (blockedCount == 0) {
                activity.getString(R.string.fortress_blocked_apps_summary_none)
            } else {
                activity.getString(R.string.fortress_blocked_apps_summary_format, blockedCount)
            }
            return
        }
        val allowedCount = selectedAllowedPackages.size
        val netCount = selectedVpnBypassPackages.count { selectedAllowedPackages.contains(it) }
        binding.tvFortressAllowedAppsCount.text = when {
            allowedCount == 0 -> activity.getString(R.string.fortress_allowed_apps_summary_none)
            !isEmergency && isInternetCutEnabled && netCount > 0 ->
                activity.getString(R.string.curfew_allowed_apps_count_with_net_format, allowedCount, netCount)
            else -> activity.getString(R.string.curfew_allowed_apps_count_format, allowedCount)
        }
    }

    fun setBusy(isBusy: Boolean) {
        binding.btnSaveFortress.isEnabled = !isBusy
        binding.btnDeleteFortress.isEnabled = !isBusy
        binding.btnSelectFortressApps.isEnabled = !isBusy
        binding.rbFortressModeBlockList.isEnabled = !isBusy
        binding.rbFortressModeAllowList.isEnabled = !isBusy
        binding.switchFortressInternetCut.isEnabled = !isBusy && !isEmergency && selectedAppMode == FortressAppMode.ALLOW_LIST
    }

    fun validateAndBuildProfile(): FortressProfile? {
        val rawName = binding.etFortressName.text?.toString()?.trim().orEmpty()
        if (!isEmergency && rawName.isBlank()) {
            binding.tilFortressName.error = activity.getString(R.string.fortress_error_name_required)
            return null
        }

        val duration = resolveSelectedDurationMinutes()
        if (duration == null || duration !in MIN_DURATION_MINUTES..MAX_DURATION_MINUTES) {
            if (binding.chipDurationCustom.isChecked) {
                binding.tilCustomMinutes.error = activity.getString(R.string.fortress_error_duration_range)
            }
            return null
        }

        val effectiveMode = if (isEmergency) FortressAppMode.ALLOW_LIST else selectedAppMode
        if (!isEmergency && effectiveMode == FortressAppMode.BLOCK_LIST && selectedBlockedPackages.isEmpty()) {
            Toast.makeText(activity, R.string.fortress_error_blocklist_empty, Toast.LENGTH_LONG).show()
            return null
        }

        val effectiveInternetCut = when {
            isEmergency -> true
            effectiveMode == FortressAppMode.BLOCK_LIST -> false
            else -> isInternetCutEnabled
        }
        val effectiveBypass = if (!isEmergency && effectiveMode == FortressAppMode.ALLOW_LIST && effectiveInternetCut) {
            selectedVpnBypassPackages.intersect(selectedAllowedPackages)
        } else {
            emptySet()
        }

        return FortressProfile(
            id = if (isEmergency) FortressProfile.EMERGENCY_FORTRESS_ID else existingId,
            name = rawName,
            durationMinutes = duration,
            isEmergency = isEmergency,
            isInternetCutEnabled = effectiveInternetCut,
            allowedPackages = if (effectiveMode == FortressAppMode.ALLOW_LIST) selectedAllowedPackages else emptySet(),
            vpnBypassPackages = effectiveBypass,
            sortOrder = if (isEmergency) 0 else existingSortOrder,
            appMode = effectiveMode,
            blockedPackages = if (effectiveMode == FortressAppMode.BLOCK_LIST) selectedBlockedPackages else emptySet()
        ).normalized()
    }

    private fun applyDurationSelection(minutes: Int) {
        when (minutes) {
            30 -> {
                binding.chipGroupDuration.check(R.id.chipDuration30m)
                binding.tilCustomMinutes.isVisible = false
            }
            60 -> {
                binding.chipGroupDuration.check(R.id.chipDuration1h)
                binding.tilCustomMinutes.isVisible = false
            }
            120 -> {
                binding.chipGroupDuration.check(R.id.chipDuration2h)
                binding.tilCustomMinutes.isVisible = false
            }
            else -> {
                binding.chipGroupDuration.check(R.id.chipDurationCustom)
                binding.tilCustomMinutes.isVisible = true
                binding.etCustomMinutes.setText(minutes.toString())
            }
        }
    }

    private fun resolveSelectedDurationMinutes(): Int? {
        return when (binding.chipGroupDuration.checkedChipId) {
            R.id.chipDuration30m -> 30
            R.id.chipDuration1h -> 60
            R.id.chipDuration2h -> 120
            R.id.chipDurationCustom -> binding.etCustomMinutes.text?.toString()?.trim()?.toIntOrNull()
            else -> null
        }
    }

    companion object {
        const val MIN_DURATION_MINUTES = 1
        const val MAX_DURATION_MINUTES = 720
        private const val KEY_NAME = "draft_fortress_name"
        private const val KEY_DURATION = "draft_fortress_duration"
        private const val KEY_APP_MODE = "draft_fortress_app_mode"
        private const val KEY_INTERNET_CUT = "draft_fortress_internet_cut"
        private const val KEY_ALLOWED = "draft_fortress_allowed"
        private const val KEY_BLOCKED = "draft_fortress_blocked"
        private const val KEY_VPN_BYPASS = "draft_fortress_vpn_bypass"
    }
}
