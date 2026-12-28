package com.drmohammed.antiporn.fortress.ui

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityFortressEditorBinding
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.fortress.model.FortressesConfig
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.control.curfew.CurfewAppPickerBottomSheet

/**
 * View binder managing form inputs, duration toggle, Kiosk Mode warning,
 * unlock policy controls, live summary, and visual app strip for [FortressEditorActivity].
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
    var isKioskModeEnabled: Boolean = false
    var isStrictNoEarlyUnlock: Boolean = false
    var isEmergency: Boolean = false
    var isNewCustom: Boolean = true
    private var isLocalMode: Boolean = true
    private var isUpdatingModeUi: Boolean = false
    private var isBusyState: Boolean = false
    private var kioskWarningDialog: AlertDialog? = null
    private var existingSortOrder: Int = 0
    private var existingId: String = ""
    private val trackedIconViews = mutableListOf<ImageView>()
    private var initialSnapshot: FortressEditorDraftSnapshot? = null

    internal data class FortressEditorDraftSnapshot(
        val name: String,
        val durationMinutes: Int?,
        val appMode: FortressAppMode,
        val isInternetCutEnabled: Boolean,
        val isKioskModeEnabled: Boolean,
        val isStrictNoEarlyUnlock: Boolean,
        val allowedPackages: Set<String>,
        val blockedPackages: Set<String>,
        val vpnBypassPackages: Set<String>
    )

    fun bindInitialProfile(
        existingProfile: FortressProfile?,
        config: FortressesConfig,
        savedInstanceState: Bundle?,
        isLocalMode: Boolean
    ) {
        this.isLocalMode = isLocalMode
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
        isKioskModeEnabled = existingProfile?.isKioskModeEnabled == true
        isStrictNoEarlyUnlock = existingProfile?.isStrictNoEarlyUnlock == true
        selectedAllowedPackages = existingProfile?.allowedPackages ?: emptySet()
        selectedBlockedPackages = if (isEmergency) emptySet() else (existingProfile?.blockedPackages ?: emptySet())
        selectedVpnBypassPackages = if (isEmergency || selectedAppMode == FortressAppMode.BLOCK_LIST || !isInternetCutEnabled) {
            emptySet()
        } else {
            existingProfile?.vpnBypassPackages ?: emptySet()
        }

        binding.etFortressName.setText(defaultName)
        applyDurationSelection(initialDuration)

        initialSnapshot = captureCurrentSnapshot()

        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_INTERNET_CUT)) {
            binding.etFortressName.setText(savedInstanceState.getString(KEY_NAME, defaultName))
            if (!isEmergency) {
                selectedAppMode = FortressAppMode.fromWire(savedInstanceState.getString(KEY_APP_MODE))
                selectedBlockedPackages = savedInstanceState.getStringArrayList(KEY_BLOCKED)?.toSet() ?: emptySet()
            }
            isInternetCutEnabled = if (isEmergency) true else savedInstanceState.getBoolean(KEY_INTERNET_CUT, false)
            isKioskModeEnabled = savedInstanceState.getBoolean(KEY_KIOSK_MODE, isKioskModeEnabled)
            isStrictNoEarlyUnlock = savedInstanceState.getBoolean(KEY_STRICT_NO_EARLY_UNLOCK, isStrictNoEarlyUnlock)
            selectedAllowedPackages = savedInstanceState.getStringArrayList(KEY_ALLOWED)?.toSet() ?: emptySet()
            selectedVpnBypassPackages = if (isEmergency || selectedAppMode == FortressAppMode.BLOCK_LIST || !isInternetCutEnabled) {
                emptySet()
            } else {
                savedInstanceState.getStringArrayList(KEY_VPN_BYPASS)?.toSet() ?: emptySet()
            }
            applyDurationSelection(savedInstanceState.getInt(KEY_DURATION, initialDuration))
        }

        binding.btnDeleteFortress.visibility = if (!isNewCustom && !isEmergency) View.VISIBLE else View.GONE
        applyModeUiState()
    }

    fun saveInstanceState(outState: Bundle) {
        outState.putString(KEY_NAME, binding.etFortressName.text?.toString().orEmpty())
        outState.putInt(KEY_DURATION, resolveSelectedDurationMinutes() ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES)
        outState.putString(KEY_APP_MODE, selectedAppMode.wireValue)
        outState.putBoolean(KEY_INTERNET_CUT, isInternetCutEnabled)
        outState.putBoolean(KEY_KIOSK_MODE, isKioskModeEnabled)
        outState.putBoolean(KEY_STRICT_NO_EARLY_UNLOCK, isStrictNoEarlyUnlock)
        outState.putStringArrayList(KEY_ALLOWED, ArrayList(selectedAllowedPackages))
        outState.putStringArrayList(KEY_BLOCKED, ArrayList(selectedBlockedPackages))
        outState.putStringArrayList(KEY_VPN_BYPASS, ArrayList(selectedVpnBypassPackages))
    }

    fun captureCurrentSnapshot(): FortressEditorDraftSnapshot {
        val effectiveMode = if (isEmergency) FortressAppMode.ALLOW_LIST else selectedAppMode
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
        return FortressEditorDraftSnapshot(
            name = binding.etFortressName.text?.toString()?.trim().orEmpty(),
            durationMinutes = resolveSelectedDurationMinutes(),
            appMode = effectiveMode,
            isInternetCutEnabled = effectiveInternetCut,
            isKioskModeEnabled = isKioskModeEnabled,
            isStrictNoEarlyUnlock = isStrictNoEarlyUnlock,
            allowedPackages = if (effectiveMode == FortressAppMode.ALLOW_LIST) selectedAllowedPackages else emptySet(),
            blockedPackages = if (effectiveMode == FortressAppMode.BLOCK_LIST) selectedBlockedPackages else emptySet(),
            vpnBypassPackages = effectiveBypass
        )
    }

    fun hasUnsavedChanges(): Boolean {
        val baseline = initialSnapshot ?: return false
        return captureCurrentSnapshot() != baseline
    }

    fun updateSaveBarVisibility(isVisible: Boolean) {
        binding.cardBottomBarFortress.isVisible = isVisible
    }

    fun setupListeners(
        isRemote: Boolean,
        wardId: String,
        blacklistPackages: Set<String>,
        canGoBack: () -> Boolean,
        onDraftChanged: () -> Unit,
        onSaveClicked: () -> Unit,
        onDeleteClicked: () -> Unit,
        onConfigureUnlockLockClicked: () -> Unit
    ) {
        binding.toolbarFortressEditor.setNavigationOnClickListener {
            if (canGoBack()) activity.onBackPressedDispatcher.onBackPressed()
        }
        binding.etFortressName.doAfterTextChanged {
            binding.tilFortressName.error = null
            onDraftChanged()
        }
        binding.etCustomMinutes.doAfterTextChanged {
            binding.tilCustomMinutes.error = null
            updateLiveSummary()
            onDraftChanged()
        }

        binding.toggleGroupDuration.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isCustom = checkedId == R.id.btnDurationCustom
            binding.tilCustomMinutes.isVisible = isCustom
            if (!isCustom) binding.tilCustomMinutes.error = null
            updateLiveSummary()
            onDraftChanged()
        }

        binding.toggleGroupAppMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isEmergency || isUpdatingModeUi) return@addOnButtonCheckedListener
            selectedAppMode = if (checkedId == R.id.btnModeBlockList) {
                FortressAppMode.BLOCK_LIST
            } else {
                FortressAppMode.ALLOW_LIST
            }
            if (selectedAppMode == FortressAppMode.BLOCK_LIST && isKioskModeEnabled) {
                isKioskModeEnabled = false
                HisnFeedback.show(
                    binding.root,
                    R.string.fortress_kiosk_disabled_for_block_mode,
                    HisnFeedback.Severity.INFO
                )
            }
            applyModeUiState()
            onDraftChanged()
        }

        binding.switchFortressInternetCut.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingModeUi || isEmergency || selectedAppMode == FortressAppMode.BLOCK_LIST) return@setOnCheckedChangeListener
            isInternetCutEnabled = isChecked
            if (!isChecked) selectedVpnBypassPackages = emptySet()
            updateAllowedAppsSummary()
            onDraftChanged()
        }

        binding.switchFortressKioskMode.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingModeUi) return@setOnCheckedChangeListener
            if (isChecked) {
                confirmEnableKioskMode(onDraftChanged)
            } else {
                isKioskModeEnabled = false
                updateLiveSummary()
                onDraftChanged()
            }
        }

        binding.toggleGroupUnlockPolicy.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingModeUi) return@addOnButtonCheckedListener
            isStrictNoEarlyUnlock = checkedId == R.id.btnUnlockStrictTimer
            applyUnlockPolicyUiState()
            updateLiveSummary()
            onDraftChanged()
        }

        binding.btnConfigureUnlockLock.setOnClickListener { onConfigureUnlockLockClicked() }

        binding.btnSelectFortressApps.setOnClickListener {
            if (activity.isFinishing || activity.isDestroyed || activity.supportFragmentManager.isStateSaved) return@setOnClickListener
            if (activity.supportFragmentManager.findFragmentByTag(CurfewAppPickerBottomSheet.TAG) != null) return@setOnClickListener
            val effectiveMode = if (isEmergency) FortressAppMode.ALLOW_LIST else selectedAppMode
            val allowNetSelection = !isEmergency && effectiveMode == FortressAppMode.ALLOW_LIST && isInternetCutEnabled
            CurfewAppPickerBottomSheet.newInstance(
                isRemote = isRemote,
                wardId = wardId,
                initialWhitelist = selectedAllowedPackages,
                initialVpnBypass = if (allowNetSelection) selectedVpnBypassPackages else emptySet(),
                blacklist = blacklistPackages,
                allowNetSelection = allowNetSelection,
                pickerMode = effectiveMode,
                initialBlocklist = selectedBlockedPackages,
                pickerContext = CurfewAppPickerBottomSheet.CONTEXT_FORTRESS
            ).show(activity.supportFragmentManager, CurfewAppPickerBottomSheet.TAG)
        }

        binding.btnSaveFortress.setOnClickListener { onSaveClicked() }
        binding.btnDeleteFortress.setOnClickListener { onDeleteClicked() }
    }

    private fun confirmEnableKioskMode(onDraftChanged: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed || kioskWarningDialog?.isShowing == true) {
            return
        }
        val willSwitchToAllowList = !isEmergency && selectedAppMode == FortressAppMode.BLOCK_LIST
        val revert = {
            if (!activity.isFinishing && !activity.isDestroyed) {
                isUpdatingModeUi = true
                binding.switchFortressKioskMode.isChecked = false
                isUpdatingModeUi = false
            }
        }
        kioskWarningDialog = FortressEditorDialogAndSummaryHelper.showKioskWarningDialog(
            context = activity,
            willSwitchToAllowList = willSwitchToAllowList,
            onConfirmed = {
                if (activity.isFinishing || activity.isDestroyed) return@showKioskWarningDialog
                isKioskModeEnabled = true
                if (willSwitchToAllowList) selectedAppMode = FortressAppMode.ALLOW_LIST
                applyModeUiState()
                onDraftChanged()
            },
            onCancelled = revert,
            onDismissed = { kioskWarningDialog = null }
        )
    }

    private fun applyModeUiState() {
        isUpdatingModeUi = true
        try {
            if (isEmergency) {
                binding.layoutFortressAppModeSection.isVisible = false
                binding.layoutEmergencyInternetStatus.isVisible = true
                binding.layoutCustomInternetToggle.isVisible = false
                binding.tvEmergencyOfflineBadge.isVisible = true
                binding.tvFortressAppsTitle.setText(R.string.fortress_editor_allowed_apps_title)
                binding.btnSelectFortressApps.setText(R.string.fortress_editor_btn_select_apps)
            } else {
                binding.layoutFortressAppModeSection.isVisible = true
                binding.layoutEmergencyInternetStatus.isVisible = false
                binding.layoutCustomInternetToggle.isVisible = true
                binding.tvEmergencyOfflineBadge.isVisible = false
                val isBlockMode = selectedAppMode == FortressAppMode.BLOCK_LIST
                binding.toggleGroupAppMode.check(
                    if (isBlockMode) R.id.btnModeBlockList else R.id.btnModeAllowList
                )
                binding.switchFortressInternetCut.isChecked = !isBlockMode && isInternetCutEnabled
                binding.switchFortressInternetCut.isEnabled = !isBusyState && !isBlockMode
                binding.tvBlockListInternetNote.isVisible = isBlockMode
                binding.tvFortressAppsTitle.setText(
                    if (isBlockMode) R.string.fortress_editor_blocked_apps_title
                    else R.string.fortress_editor_allowed_apps_title
                )
                binding.btnSelectFortressApps.setText(
                    if (isBlockMode) R.string.fortress_editor_btn_select_blocked_apps
                    else R.string.fortress_editor_btn_select_apps
                )
            }
            binding.switchFortressKioskMode.isChecked = isKioskModeEnabled
            binding.toggleGroupUnlockPolicy.check(
                if (isStrictNoEarlyUnlock) R.id.btnUnlockStrictTimer else R.id.btnUnlockViaLocks
            )
            applyUnlockPolicyUiState()
        } finally {
            isUpdatingModeUi = false
        }
        updateAllowedAppsSummary()
    }

    private fun applyUnlockPolicyUiState() {
        binding.layoutUnlockLockConfigRow.isVisible = !isStrictNoEarlyUnlock
        binding.tvUnlockGlobalScopeNote.isVisible = !isStrictNoEarlyUnlock
        binding.tvUnlockStrictCaption.isVisible = isStrictNoEarlyUnlock
    }

    fun updateUnlockLockSummary(summaryText: String) {
        binding.tvUnlockLockSummary.text = summaryText
    }

    fun updateAllowedAppsSummary() {
        val isBlockMode = !isEmergency && selectedAppMode == FortressAppMode.BLOCK_LIST
        if (isBlockMode) {
            val blockedCount = selectedBlockedPackages.size
            binding.tvFortressAllowedAppsCount.text = if (blockedCount == 0) {
                activity.getString(R.string.fortress_blocked_apps_summary_none)
            } else {
                activity.getString(R.string.fortress_blocked_apps_summary_format, blockedCount)
            }
            FortressAppIconsStripHelper.renderStack(
                container = binding.layoutEditorAppIcons,
                packages = selectedBlockedPackages,
                vpnBypassPackages = emptySet(),
                isLocalMode = isLocalMode,
                maxVisible = 6,
                trackedViews = trackedIconViews
            )
        } else {
            val allowedCount = selectedAllowedPackages.size
            val netCount = selectedVpnBypassPackages.count { selectedAllowedPackages.contains(it) }
            binding.tvFortressAllowedAppsCount.text = when {
                allowedCount == 0 -> activity.getString(R.string.fortress_allowed_apps_summary_none)
                !isEmergency && isInternetCutEnabled && netCount > 0 ->
                    activity.getString(R.string.curfew_allowed_apps_count_with_net_format, allowedCount, netCount)
                else -> activity.resources.getQuantityString(R.plurals.curfew_allowed_apps_count, allowedCount, allowedCount)
            }
            FortressAppIconsStripHelper.renderStack(
                container = binding.layoutEditorAppIcons,
                packages = selectedAllowedPackages,
                vpnBypassPackages = if (isEmergency) emptySet() else selectedVpnBypassPackages,
                isLocalMode = isLocalMode,
                maxVisible = 6,
                trackedViews = trackedIconViews
            )
        }
        updateLiveSummary()
    }

    fun updateLiveSummary() {
        val mins = resolveSelectedDurationMinutes() ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES
        val netCount = selectedVpnBypassPackages.count { selectedAllowedPackages.contains(it) }
        binding.tvEditorLiveSummary.text = FortressEditorDialogAndSummaryHelper.buildLiveSummary(
            context = activity,
            durationMinutes = mins,
            isEmergency = isEmergency,
            appMode = selectedAppMode,
            isInternetCutEnabled = isInternetCutEnabled,
            allowedCount = selectedAllowedPackages.size,
            netBypassCount = netCount,
            blockedCount = selectedBlockedPackages.size,
            isKioskModeEnabled = isKioskModeEnabled,
            isStrictNoEarlyUnlock = isStrictNoEarlyUnlock
        )
    }

    fun setBusy(isBusy: Boolean) {
        isBusyState = isBusy
        binding.btnSaveFortress.isEnabled = !isBusy
        binding.btnDeleteFortress.isEnabled = !isBusy
        binding.btnSelectFortressApps.isEnabled = !isBusy
        binding.btnModeBlockList.isEnabled = !isBusy
        binding.btnModeAllowList.isEnabled = !isBusy
        binding.btnDuration30m.isEnabled = !isBusy
        binding.btnDuration1h.isEnabled = !isBusy
        binding.btnDuration2h.isEnabled = !isBusy
        binding.btnDurationCustom.isEnabled = !isBusy
        binding.etFortressName.isEnabled = !isBusy
        binding.etCustomMinutes.isEnabled = !isBusy
        binding.switchFortressKioskMode.isEnabled = !isBusy
        binding.btnUnlockViaLocks.isEnabled = !isBusy
        binding.btnUnlockStrictTimer.isEnabled = !isBusy
        binding.btnConfigureUnlockLock.isEnabled = !isBusy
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
            if (binding.btnDurationCustom.isChecked) {
                binding.tilCustomMinutes.error = activity.getString(R.string.fortress_error_duration_range)
            }
            return null
        }
        val effectiveMode = if (isEmergency) FortressAppMode.ALLOW_LIST else selectedAppMode
        if (!isEmergency && effectiveMode == FortressAppMode.BLOCK_LIST && selectedBlockedPackages.isEmpty()) {
            HisnFeedback.show(
                binding.root,
                R.string.fortress_error_blocklist_empty,
                HisnFeedback.Severity.WARNING
            )
            return null
        }
        val effectiveInternetCut = when {
            isEmergency -> true
            effectiveMode == FortressAppMode.BLOCK_LIST -> false
            else -> isInternetCutEnabled
        }
        val effectiveBypass = if (!isEmergency && effectiveMode == FortressAppMode.ALLOW_LIST && effectiveInternetCut) {
            selectedVpnBypassPackages.intersect(selectedAllowedPackages)
        } else emptySet()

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
            blockedPackages = if (effectiveMode == FortressAppMode.BLOCK_LIST) selectedBlockedPackages else emptySet(),
            isKioskModeEnabled = isKioskModeEnabled,
            isStrictNoEarlyUnlock = isStrictNoEarlyUnlock
        ).normalized()
    }

    fun dismissDialogs() {
        kioskWarningDialog?.dismiss()
        kioskWarningDialog = null
    }

    fun cancelIconLoads() {
        FortressAppIconsStripHelper.cancelLoads(trackedIconViews)
    }

    private fun applyDurationSelection(minutes: Int) {
        when (minutes) {
            30 -> {
                binding.toggleGroupDuration.check(R.id.btnDuration30m)
                binding.tilCustomMinutes.isVisible = false
            }
            60 -> {
                binding.toggleGroupDuration.check(R.id.btnDuration1h)
                binding.tilCustomMinutes.isVisible = false
            }
            120 -> {
                binding.toggleGroupDuration.check(R.id.btnDuration2h)
                binding.tilCustomMinutes.isVisible = false
            }
            else -> {
                binding.toggleGroupDuration.check(R.id.btnDurationCustom)
                binding.tilCustomMinutes.isVisible = true
                binding.etCustomMinutes.setText(minutes.toString())
            }
        }
    }

    private fun resolveSelectedDurationMinutes(): Int? = when (binding.toggleGroupDuration.checkedButtonId) {
        R.id.btnDuration30m -> 30
        R.id.btnDuration1h -> 60
        R.id.btnDuration2h -> 120
        R.id.btnDurationCustom -> binding.etCustomMinutes.text?.toString()?.trim()?.toIntOrNull()
        else -> null
    }

    companion object {
        const val MIN_DURATION_MINUTES = 1
        const val MAX_DURATION_MINUTES = 720
        private const val KEY_NAME = "draft_fortress_name"
        private const val KEY_DURATION = "draft_fortress_duration"
        private const val KEY_APP_MODE = "draft_fortress_app_mode"
        private const val KEY_INTERNET_CUT = "draft_fortress_internet_cut"
        private const val KEY_KIOSK_MODE = "draft_fortress_kiosk_mode"
        private const val KEY_STRICT_NO_EARLY_UNLOCK = "draft_fortress_strict_no_early_unlock"
        private const val KEY_ALLOWED = "draft_fortress_allowed"
        private const val KEY_BLOCKED = "draft_fortress_blocked"
        private const val KEY_VPN_BYPASS = "draft_fortress_vpn_bypass"
    }
}
