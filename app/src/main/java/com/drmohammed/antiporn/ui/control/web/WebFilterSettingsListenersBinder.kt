package com.drmohammed.antiporn.ui.control.web

import android.view.View
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.web.WebFilterCapabilityAndProfileHandler.VpnConsentSource
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Attaches all click and switch listeners for [WebFilterSettingsActivity],
 * delegating lock interception, VPN consent, and data-saver checks.
 */
internal class WebFilterSettingsListenersBinder(
    private val activity: WebFilterSettingsActivity,
    private val binding: ActivityWebFilterSettingsBinding,
    private val viewModel: WebFilterViewModel,
    private val lockDelegate: WebFilterOptionLockDelegate,
    private val renderer: WebFilterSettingsRenderer,
    private val capabilityHandler: WebFilterCapabilityAndProfileHandler
) {
    fun setupListeners() = with(binding) {
        toolbarWebFilter.setNavigationOnClickListener { activity.onBackPressedDispatcher.onBackPressed() }
        val openDnsPicker = View.OnClickListener {
            val state = viewModel.uiState.value
            val showPicker = {
                activity.supportFragmentManager.showSafely(DnsPickerBottomSheet.TAG) {
                    DnsPickerBottomSheet.newInstance(viewModel.uiState.value.dnsHost)
                }
            }
            if (!state.isRemote && lockDelegate.isLocalTargetLocked(LockTargetIds.WEB_DNS) && !lockDelegate.dnsPickerUnlockedOnce) {
                lockDelegate.interceptAction(LockTargetIds.WEB_DNS, REQ_UNLOCK_WEB_DNS) {
                    lockDelegate.dnsPickerUnlockedOnce = true
                    showPicker()
                }
            } else {
                showPicker()
            }
        }
        layoutDnsSummaryRow.setOnClickListener(openDnsPicker)
        btnChangeDns.setOnClickListener(openDnsPicker)

        switchBlockExternalVpn.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(switchBlockExternalVpn, LockTargetIds.WEB_EXTERNAL_VPN, REQ_UNLOCK_WEB_EXTERNAL_VPN) {
                    val current = viewModel.uiState.value
                    val needsVpnCheck = !current.isRemote && (
                        current.isFullSystemFiltering ||
                            CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(current.isAdBlocking, current.dnsHost, current.isFullSystemFiltering) ||
                            current.isLocalVpnFallbackEnabled
                        )
                    if (needsVpnCheck && !capabilityHandler.ensureVpnConsentOrPrompt(VpnConsentSource.EXTERNAL_VPN_ALLOW)) {
                        renderer.setSwitchCheckedSilently(switchBlockExternalVpn, true)
                        return@handleSwitchWeakening
                    }
                    viewModel.setBlockExternalVpn(false)
                    if (current.isFullSystemFiltering) {
                        capabilityHandler.showAlert(
                            activity.getString(R.string.dialog_external_vpn_coexistence_title),
                            activity.getString(R.string.dialog_external_vpn_coexistence_msg)
                        )
                    }
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_EXTERNAL_VPN)
                viewModel.setBlockExternalVpn(true)
            }
        }

        bindSimpleProtectionSwitch(switchBlockIncognito, LockTargetIds.WEB_INCOGNITO, REQ_UNLOCK_WEB_INCOGNITO, viewModel::setIncognitoBlocked)
        bindSimpleProtectionSwitch(switchYouTubeRestricted, LockTargetIds.WEB_YOUTUBE_RESTRICTED, REQ_UNLOCK_WEB_YOUTUBE, viewModel::setYouTubeRestricted)
        bindSimpleProtectionSwitch(switchForceGoogleSearch, LockTargetIds.WEB_FORCE_GOOGLE, REQ_UNLOCK_WEB_FORCE_GOOGLE, viewModel::setForceGoogleSearchEnabled)
        switchFreezeNewUnmanagedBrowsers.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (viewModel.uiState.value.isFreezeNewBrowsersLockedByAllMode) {
                renderer.setSwitchCheckedSilently(switchFreezeNewUnmanagedBrowsers, true)
                return@setOnCheckedChangeListener
            }
            if (!isChecked) {
                handleSwitchWeakening(switchFreezeNewUnmanagedBrowsers, LockTargetIds.APP_NEW_INSTALLS, REQ_UNLOCK_FREEZE_NEW_BROWSERS) {
                    viewModel.setFreezeUnmanagedBrowsers(false)
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.APP_NEW_INSTALLS)
                viewModel.setFreezeUnmanagedBrowsers(true)
            }
        }

        val openRulesSheet = View.OnClickListener { openWebsiteRulesSheet() }
        cardWebsiteRules.setOnClickListener(openRulesSheet)
        btnManageWhitelistSites.setOnClickListener(openRulesSheet)

        switchWhitelistOnlyMode.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (isChecked) {
                renderer.setSwitchCheckedSilently(switchWhitelistOnlyMode, false)
                activity.supportFragmentManager.showSafely(TAG_CONFIRM_SWITCH_WHITELIST) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_CONFIRM_SWITCH_WHITELIST,
                        titleRes = R.string.web_whitelist_confirm_title,
                        messageRes = R.string.web_whitelist_confirm_msg,
                        positiveRes = R.string.web_whitelist_confirm_positive,
                        negativeRes = R.string.btn_cancel
                    )
                }
                return@setOnCheckedChangeListener
            }
            handleSwitchWeakening(switchWhitelistOnlyMode, LockTargetIds.WEB_SITE_MODE, REQ_UNLOCK_WEB_SITE_MODE) {
                viewModel.setWhitelistOnlyMode(false, promptIfEmpty = false)
            }
        }
        headerAdvancedSettings.setOnClickListener { viewModel.toggleAdvancedExpanded() }
        btnDisableFullSystemFromWarning.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.isRemote &&
                LockTargetIds.WEB_FULL_SYSTEM !in lockDelegate.authorizedInDraft &&
                lockDelegate.isLocalTargetLocked(LockTargetIds.WEB_FULL_SYSTEM)
            ) {
                lockDelegate.interceptAction(LockTargetIds.WEB_FULL_SYSTEM, REQ_UNLOCK_WEB_FULL_SYSTEM) {
                    lockDelegate.authorizedInDraft += LockTargetIds.WEB_FULL_SYSTEM
                    viewModel.setFullSystemFiltering(false)
                }
            } else {
                viewModel.setFullSystemFiltering(false)
            }
        }

        switchFullSystemFilter.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(switchFullSystemFilter, LockTargetIds.WEB_FULL_SYSTEM, REQ_UNLOCK_WEB_FULL_SYSTEM) {
                    viewModel.setFullSystemFiltering(false)
                }
                return@setOnCheckedChangeListener
            }
            if (capabilityHandler.isBlockedByDataSaverForLocalVpn()) {
                renderer.resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            val state = viewModel.uiState.value
            if (!state.isRemote && !capabilityHandler.ensureVpnConsentOrPrompt(VpnConsentSource.FULL_SYSTEM)) {
                renderer.resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_FULL_SYSTEM)
            viewModel.setFullSystemFiltering(true)
            capabilityHandler.requestBatteryExemptionIfNeeded()
            if (state.isWhitelistOnlyMode) {
                capabilityHandler.showAlert(activity.getString(R.string.dialog_whitelist_full_system_warning_title), activity.getString(R.string.dialog_whitelist_full_system_warning_msg))
            } else if (!state.isBlockExternalVpn) {
                capabilityHandler.showAlert(activity.getString(R.string.dialog_external_vpn_coexistence_title), activity.getString(R.string.dialog_external_vpn_coexistence_msg))
            }
        }

        switchBlockAds.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            val state = viewModel.uiState.value
            if (!state.isFullSystemFiltering) {
                renderer.resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            if (!isChecked) {
                handleSwitchWeakening(switchBlockAds, LockTargetIds.WEB_BLOCK_ADS, REQ_UNLOCK_WEB_BLOCK_ADS) {
                    viewModel.setAdBlocking(false)
                }
                return@setOnCheckedChangeListener
            }
            val needsLocalVpn = CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(true, state.dnsHost, state.isFullSystemFiltering)
            if (needsLocalVpn && capabilityHandler.isBlockedByDataSaverForLocalVpn()) {
                renderer.resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            if (needsLocalVpn && !state.isRemote && !capabilityHandler.ensureVpnConsentOrPrompt(VpnConsentSource.AD_BLOCKING)) {
                renderer.resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_BLOCK_ADS)
            viewModel.setAdBlocking(true)
            if (needsLocalVpn) capabilityHandler.requestBatteryExemptionIfNeeded()
        }

        switchLocalVpnFallback.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(switchLocalVpnFallback, LockTargetIds.WEB_LOCAL_VPN_FALLBACK, REQ_UNLOCK_WEB_LOCAL_VPN_FALLBACK) {
                    viewModel.setLocalVpnFallbackEnabled(false)
                }
                return@setOnCheckedChangeListener
            }
            if (capabilityHandler.isBlockedByDataSaverForLocalVpn()) {
                renderer.resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            if (!viewModel.uiState.value.isRemote && !capabilityHandler.ensureVpnConsentOrPrompt(VpnConsentSource.LOCAL_VPN_FALLBACK)) {
                renderer.resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_LOCAL_VPN_FALLBACK)
            viewModel.setLocalVpnFallbackEnabled(true)
            capabilityHandler.requestBatteryExemptionIfNeeded()
        }

        btnResolveSecondaryProfile.setOnClickListener {
            if (!viewModel.uiState.value.isRemote) capabilityHandler.openSelectiveProfileResolution()
        }
        btnSaveWebFilterChanges.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.isRemote && !DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(activity)) return@setOnClickListener
            lockDelegate.interceptSaveIfWeakened(state) { viewModel.saveChanges() }
        }
    }

    private fun openWebsiteRulesSheet() {
        activity.supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
            val s = viewModel.uiState.value
            WebsiteRulesBottomSheet.newInstance(
                blockedUrls = s.blockedUrls,
                allowedUrls = s.allowedUrls,
                initialTabIsAllowed = s.isWhitelistOnlyMode,
                isWhitelistMode = s.isWhitelistOnlyMode,
                isRemote = s.isRemote
            )
        }
    }

    private fun bindSimpleProtectionSwitch(
        sw: MaterialSwitch,
        targetId: String,
        reqKey: String,
        setter: (Boolean) -> Unit
    ) {
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (renderer.isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(sw, targetId, reqKey) { setter(false) }
            } else {
                lockDelegate.authorizedInDraft.remove(targetId)
                setter(true)
            }
        }
    }

    private fun handleSwitchWeakening(
        sw: MaterialSwitch,
        targetId: String,
        reqKey: String,
        onAllowed: () -> Unit
    ) {
        lockDelegate.interceptSwitchWeakening(
            sw = sw,
            targetId = targetId,
            reqKey = reqKey,
            setSwitchCheckedSilently = renderer::setSwitchCheckedSilently,
            onAllowed = onAllowed
        )
    }

    companion object {
        const val REQ_CONFIRM_SWITCH_WHITELIST = "req_wf_confirm_switch_whitelist"
        private const val TAG_CONFIRM_SWITCH_WHITELIST = "tag_wf_confirm_switch_whitelist"
        private const val REQ_UNLOCK_WEB_DNS = "req_wf_unlock_dns"
        private const val REQ_UNLOCK_WEB_SITE_MODE = "req_wf_unlock_site_mode"
        private const val REQ_UNLOCK_WEB_EXTERNAL_VPN = "req_wf_unlock_external_vpn"
        private const val REQ_UNLOCK_WEB_INCOGNITO = "req_wf_unlock_incognito"
        private const val REQ_UNLOCK_WEB_YOUTUBE = "req_wf_unlock_youtube"
        private const val REQ_UNLOCK_WEB_FORCE_GOOGLE = "req_wf_unlock_force_google"
        private const val REQ_UNLOCK_WEB_FULL_SYSTEM = "req_wf_unlock_full_system"
        private const val REQ_UNLOCK_WEB_BLOCK_ADS = "req_wf_unlock_block_ads"
        private const val REQ_UNLOCK_WEB_LOCAL_VPN_FALLBACK = "req_wf_unlock_local_vpn_fallback"
        private const val REQ_UNLOCK_FREEZE_NEW_BROWSERS = "req_wf_unlock_freeze_new_browsers"
    }
}
