package com.drmohammed.antiporn.ui.control.web

import android.content.res.ColorStateList
import android.view.View
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserSummaryCardBinder
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Renders [WebFilterUiState], engine status banner, and browser summary cards
 * for [WebFilterSettingsActivity].
 */
internal class WebFilterSettingsRenderer(
    private val activity: WebFilterSettingsActivity,
    private val binding: ActivityWebFilterSettingsBinding,
    private val viewModel: WebFilterViewModel,
    private val policyRepository: PolicyRepository,
    private val lockDelegate: WebFilterOptionLockDelegate,
    private val ensureSelfControlAccess: () -> Boolean,
    private val onLaunchHiddenBrowser: () -> Unit,
    private val onBackEnabledChanged: (Boolean) -> Unit
) {
    var isProgrammaticUiUpdate = false
    var latestLocalHiddenBrowserConfig: HiddenBrowserShieldConfig? = null
    private var lastRenderedGuardianLocks: Map<String, String>? = null

    val installedBrowsersCardBinder by lazy {
        InstalledBrowsersSummaryCardBinder(
            context = activity,
            scope = activity.lifecycleScope,
            tvSummary = binding.tvInstalledBrowsersSummary,
            btnManage = binding.btnManageInstalledBrowsers,
            iconsCluster = binding.layoutBrowserIconsCluster,
            onManageClick = {
                val state = viewModel.uiState.value
                if (!state.isRemote && !ensureSelfControlAccess()) return@InstalledBrowsersSummaryCardBinder
                activity.supportFragmentManager.showSafely(InstalledBrowsersBottomSheet.TAG) {
                    InstalledBrowsersBottomSheet.newInstance(
                        isRemote = state.isRemote,
                        config = state.unmanagedBrowserGuardConfig
                    )
                }
            }
        )
    }

    fun setSwitchCheckedSilently(sw: MaterialSwitch, checked: Boolean) {
        isProgrammaticUiUpdate = true
        try {
            sw.isChecked = checked
        } finally {
            isProgrammaticUiUpdate = false
        }
    }

    fun resetSwitchUnchecked(sw: MaterialSwitch) = setSwitchCheckedSilently(sw, false)

    fun renderState(state: WebFilterUiState) = with(binding) {
        renderEngineBanner(state)
        tvDnsActiveSummary.text = when (state.selectedDnsPreset) {
            DnsPreset.CLOUDFLARE -> activity.getString(R.string.web_dns_summary_cloudflare)
            DnsPreset.ADGUARD -> activity.getString(R.string.web_dns_summary_adguard)
            DnsPreset.CONTROLD -> activity.getString(R.string.web_dns_summary_controld)
            DnsPreset.CLEANBROWSING -> activity.getString(R.string.web_dns_summary_cleanbrowsing)
            DnsPreset.CUSTOM -> activity.getString(R.string.web_dns_summary_custom_format, state.dnsHost)
        }
        tvDnsActiveHost.text = state.dnsHost.ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        tvDnsActiveHost.visibility = if (state.selectedDnsPreset == DnsPreset.CUSTOM) View.VISIBLE else View.GONE
        cardDnsAdblockBadge.isVisible = state.showDnsAdblockBadge

        isProgrammaticUiUpdate = true
        try {
            switchBlockExternalVpn.isChecked = state.isBlockExternalVpn
            switchBlockIncognito.isChecked = state.isIncognitoBlocked
            switchYouTubeRestricted.isChecked = state.isYouTubeRestricted
            switchForceGoogleSearch.isChecked = state.isForceGoogleSearchEnabled
            switchWhitelistOnlyMode.isChecked = state.isWhitelistOnlyMode
            switchFullSystemFilter.isChecked = state.isFullSystemFiltering
            switchBlockAds.isChecked = state.isAdBlocking
            switchLocalVpnFallback.isChecked = state.isLocalVpnFallbackEnabled
            switchFreezeNewUnmanagedBrowsers.isChecked = state.isFreezeNewBrowsersEnabled
        } finally {
            isProgrammaticUiUpdate = false
        }

        val isWhitelist = state.isWhitelistOnlyMode
        tvWebsiteRulesTitle.setText(
            if (isWhitelist) R.string.web_sites_card_title_whitelist_active
            else R.string.web_sites_card_title_blocked
        )
        val iconTintAttr = if (isWhitelist) R.attr.colorCaution else androidx.appcompat.R.attr.colorPrimary
        ivWebsiteRulesIcon.imageTintList = ColorStateList.valueOf(
            MaterialColors.getColor(root, iconTintAttr)
        )
        val baseSummary = if (isWhitelist) {
            if (state.allowedUrls.isEmpty()) activity.getString(R.string.web_sites_card_empty_allowed)
            else activity.resources.getQuantityString(R.plurals.web_sites_summary_allowed_plural, state.allowedUrls.size, state.allowedUrls.size)
        } else {
            if (state.blockedUrls.isEmpty()) activity.getString(R.string.web_sites_card_empty_blocked)
            else activity.resources.getQuantityString(R.plurals.web_sites_summary_blocked_plural, state.blockedUrls.size, state.blockedUrls.size)
        }
        val scopeLabel = activity.getString(
            if (state.isFullSystemFiltering) R.string.web_scope_badge_all_device else R.string.web_scope_badge_browsers
        )
        tvWebsitesSummary.text = "$baseSummary · $scopeLabel"
        btnManageWhitelistSites.isVisible = isWhitelist
        layoutWhitelistWarning.visibility = if (state.showWhitelistFullSystemWarning) View.VISIBLE else View.GONE
        layoutUnaffiliatedWarning.visibility = if (state.showUnaffiliatedLocalWarning) View.VISIBLE else View.GONE
        layoutBlockAdsRow.visibility = if (state.showBlockAdsToggle) View.VISIBLE else View.GONE

        containerAdvancedContent.visibility = if (state.isAdvancedExpanded) View.VISIBLE else View.GONE
        ivAdvancedArrow.rotation = if (state.isAdvancedExpanded) 180f else 0f

        val dirty = state.hasUnsavedChanges()
        cardBottomBarWebFilter.isVisible = dirty
        tvUnsavedChangesHint.isVisible = dirty
        btnSaveWebFilterChanges.isEnabled = dirty && !state.isSaving
        btnSaveWebFilterChanges.alpha = if (dirty && !state.isSaving) 1.0f else 0.5f
        onBackEnabledChanged(dirty || state.isSaving)

        renderHiddenBrowserSummaryCard(state)
        renderInstalledBrowsersSummaryCard(state)
        if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            lockDelegate.refreshAllAttachedPills()
        }
        listOf(
            layoutDnsSummaryRow, btnChangeDns, switchBlockExternalVpn, switchBlockIncognito,
            switchYouTubeRestricted, switchForceGoogleSearch, cardWebsiteRules,
            switchWhitelistOnlyMode, btnManageWhitelistSites, btnDisableFullSystemFromWarning,
            switchFullSystemFilter, switchBlockAds, switchLocalVpnFallback, btnResolveSecondaryProfile,
            btnManageInstalledBrowsers, includeHiddenBrowserSummary.root
        ).forEach { it.isEnabled = !state.isSaving }
        switchFreezeNewUnmanagedBrowsers.isEnabled = !state.isSaving && !state.isFreezeNewBrowsersLockedByAllMode
    }

    fun renderInstalledBrowsersSummaryCard(state: WebFilterUiState) {
        installedBrowsersCardBinder.render(state)
    }

    fun renderHiddenBrowserSummaryCard(state: WebFilterUiState) {
        val isLockedByGuardian = !state.isRemote &&
            !SelfControlAccessGateRegistry.isSectionPermitted(activity, SelfControlSection.HIDDEN_BROWSER_SHIELD)
        val config = if (state.isRemote) {
            state.initialPolicy.hiddenBrowserShieldConfig.normalized()
        } else {
            latestLocalHiddenBrowserConfig ?: policyRepository.getCurrentPolicy().hiddenBrowserShieldConfig.normalized()
        }
        HiddenBrowserSummaryCardBinder.bind(
            binding = binding.includeHiddenBrowserSummary,
            config = config,
            isLockedByGuardian = isLockedByGuardian,
            onOpenSettings = {
                if (state.isRemote) onLaunchHiddenBrowser()
                else lockDelegate.requestOpenHiddenBrowser(onLaunchHiddenBrowser)
            }
        )
    }

    private fun renderEngineBanner(state: WebFilterUiState) = with(binding) {
        if (!state.isRemote && state.isPreviewMode) {
            val bg = MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurfaceContainerHigh)
            val stroke = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant)
            val onSurface = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface)
            val onSurfaceVariant = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val caution = MaterialColors.getColor(root, R.attr.colorCaution)
            cardEngineStatus.setCardBackgroundColor(bg)
            cardEngineStatus.strokeColor = stroke
            ivEngineStatusIcon.setImageResource(R.drawable.ic_shield_dns)
            ivEngineStatusIcon.setColorFilter(onSurfaceVariant)
            tvEngineStatusTitle.setText(R.string.web_engine_status_preview_title)
            tvEngineStatusTitle.setTextColor(onSurface)
            tvRemoteFallbackTelemetry.isVisible = true
            tvRemoteFallbackTelemetry.setText(R.string.web_engine_status_preview_desc)
            tvRemoteFallbackTelemetry.setTextColor(onSurfaceVariant)
            cardEngineStatusBadge.setCardBackgroundColor(caution)
            tvEngineStatusBadge.setText(R.string.status_preview_badge)
            tvEngineStatusBadge.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface))
            return@with
        }

        val isLight = state.engineMode == EngineMode.LIGHT_PRIVATE_DNS
        val bg = MaterialColors.getColor(root, if (isLight) R.attr.colorSuccessContainer else R.attr.colorCautionContainer)
        val accent = MaterialColors.getColor(root, if (isLight) R.attr.colorSuccess else R.attr.colorCaution)
        val onContainer = MaterialColors.getColor(root, if (isLight) R.attr.colorOnSuccessContainer else R.attr.colorOnCautionContainer)
        cardEngineStatus.setCardBackgroundColor(bg)
        cardEngineStatus.strokeColor = accent
        ivEngineStatusIcon.setImageResource(if (isLight) R.drawable.ic_shield_dns else R.drawable.ic_shield_vpn)
        ivEngineStatusIcon.setColorFilter(accent)
        cardEngineStatusBadge.setCardBackgroundColor(accent)
        tvEngineStatusBadge.setText(if (isLight) R.string.web_engine_status_light_badge else R.string.web_engine_status_vpn_badge)
        tvEngineStatusBadge.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface))
        tvEngineStatusTitle.setTextColor(onContainer)

        if (state.isRemote) {
            tvEngineStatusTitle.setText(
                if (isLight) R.string.web_engine_status_remote_selected_light
                else R.string.web_engine_status_remote_selected_vpn
            )
            val fallbackActive = state.initialPolicy.wardLocalVpnFallbackActive
            tvRemoteFallbackTelemetry.isVisible = true
            when (fallbackActive) {
                true -> {
                    tvRemoteFallbackTelemetry.setText(R.string.web_remote_telemetry_fallback_active)
                    tvRemoteFallbackTelemetry.setTextColor(MaterialColors.getColor(root, R.attr.colorCaution))
                }
                false -> {
                    tvRemoteFallbackTelemetry.setText(R.string.web_remote_telemetry_primary_active)
                    tvRemoteFallbackTelemetry.setTextColor(onContainer)
                }
                null -> {
                    tvRemoteFallbackTelemetry.setText(R.string.web_remote_telemetry_unavailable)
                    tvRemoteFallbackTelemetry.setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant))
                }
            }
        } else {
            tvEngineStatusTitle.setText(
                if (isLight) R.string.web_engine_status_light_title else R.string.web_engine_status_vpn_title
            )
            tvRemoteFallbackTelemetry.isVisible = false
        }
    }
}
