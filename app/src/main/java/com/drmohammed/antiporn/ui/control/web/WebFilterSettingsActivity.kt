package com.drmohammed.antiporn.ui.control.web

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.WebFilterCapabilityResult
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserSummaryCardBinder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.SecondaryProfileResolutionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

class WebFilterSettingsActivity : AppCompatActivity() {

    private val policyRepository: PolicyRepository by inject()
    private val viewModel: WebFilterViewModel by viewModel()
    private lateinit var binding: ActivityWebFilterSettingsBinding

    private enum class VpnConsentSource { FULL_SYSTEM, AD_BLOCKING, LOCAL_VPN_FALLBACK, EXTERNAL_VPN_ALLOW, DNS_HOST_LOCAL_VPN }

    private var isProgrammaticUiUpdate = false
    private var pendingVpnConsentSource: VpnConsentSource? = null
    private var pendingDnsHostForConsent: String? = null
    private var pendingDnsValidatedForConsent: Boolean = false
    private var latestLocalHiddenBrowserConfig: HiddenBrowserShieldConfig? = null

    private val hiddenBrowserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val updatedPolicy = HiddenBrowserSummaryCardBinder.extractUpdatedPolicy(result.data)
            if (updatedPolicy != null && viewModel.uiState.value.isRemote) {
                viewModel.syncRemoteHiddenBrowserPolicy(updatedPolicy)
            }
        }
    }

    private val vpnConsentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val source = pendingVpnConsentSource ?: VpnConsentSource.FULL_SYSTEM
        val pendingHost = pendingDnsHostForConsent
        val pendingValidated = pendingDnsValidatedForConsent
        pendingVpnConsentSource = null
        pendingDnsHostForConsent = null
        pendingDnsValidatedForConsent = false
        if (isFinishing || isDestroyed || viewModel.uiState.value.isRemote) return@registerForActivityResult
        val granted = runCatching { VpnService.prepare(this) == null }.getOrDefault(false)
        when (source) {
            VpnConsentSource.FULL_SYSTEM -> {
                viewModel.setFullSystemFiltering(granted)
                if (granted) {
                    requestBatteryExemptionForLocalVpnIfNeeded()
                    val updated = viewModel.uiState.value
                    if (updated.isWhitelistOnlyMode) {
                        showAlert(getString(R.string.dialog_whitelist_full_system_warning_title), getString(R.string.dialog_whitelist_full_system_warning_msg))
                    } else if (!updated.isBlockExternalVpn) {
                        showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
                    }
                }
            }
            VpnConsentSource.AD_BLOCKING -> {
                viewModel.setAdBlocking(granted)
                if (granted) requestBatteryExemptionForLocalVpnIfNeeded()
            }
            VpnConsentSource.LOCAL_VPN_FALLBACK -> {
                viewModel.setLocalVpnFallbackEnabled(granted)
                if (granted) requestBatteryExemptionForLocalVpnIfNeeded()
            }
            VpnConsentSource.EXTERNAL_VPN_ALLOW -> {
                if (granted) {
                    viewModel.setBlockExternalVpn(false)
                    if (viewModel.uiState.value.isFullSystemFiltering) {
                        showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
                    }
                } else {
                    viewModel.setBlockExternalVpn(true)
                }
            }
            VpnConsentSource.DNS_HOST_LOCAL_VPN -> {
                if (granted && !pendingHost.isNullOrBlank()) {
                    viewModel.updateDnsHost(pendingHost, pendingValidated)
                    requestBatteryExemptionForLocalVpnIfNeeded()
                }
            }
        }
        if (!granted) Toast.makeText(this, R.string.vpn_permission_denied_msg, Toast.LENGTH_SHORT).show()
    }

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val state = viewModel.uiState.value
            if (state.isSaving) return
            if (state.hasUnsavedChanges()) showDiscardConfirmationDialog() else finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityWebFilterSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutRootWebFilterSettings) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        val isRemote = intent.getBooleanExtra(EXTRA_IS_REMOTE, false)
        val wardId = intent.getStringExtra(EXTRA_WARD_ID).orEmpty()
        val policyJson = intent.getStringExtra(EXTRA_POLICY_JSON)
        if (!isRemote && !hasSelfControlAccess()) {
            Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val initialPolicy = resolveInitialPolicy(isRemote, wardId, policyJson) ?: return
        val newlyInitialized = viewModel.initialize(isRemote, wardId, initialPolicy)
        savedInstanceState?.let {
            if (it.containsKey(STATE_PENDING_VPN_CONSENT_SOURCE)) {
                pendingVpnConsentSource = VpnConsentSource.entries.getOrNull(it.getInt(STATE_PENDING_VPN_CONSENT_SOURCE, -1))
            }
            pendingDnsHostForConsent = it.getString(STATE_PENDING_DNS_HOST)
            pendingDnsValidatedForConsent = it.getBoolean(STATE_PENDING_DNS_VALIDATED, false)
            if (newlyInitialized) viewModel.restoreFromSavedState(it)
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    private fun resolveInitialPolicy(isRemote: Boolean, wardId: String, policyJson: String?): DevicePolicyBundle? {
        if (!isRemote) return policyRepository.getCurrentPolicy()
        val parsed = if (wardId.isNotBlank() && !policyJson.isNullOrBlank()) DevicePolicyBundle.fromJsonOrNull(policyJson) else null
        if (parsed == null) {
            Timber.e("Refusing remote launch: missing/invalid wardId or EXTRA_POLICY_JSON")
            Toast.makeText(applicationContext, R.string.toast_guardian_policy_save_failed, Toast.LENGTH_LONG).show()
            finish()
        }
        return parsed
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        viewModel.writeToSavedState(outState)
        pendingVpnConsentSource?.let { outState.putInt(STATE_PENDING_VPN_CONSENT_SOURCE, it.ordinal) }
        pendingDnsHostForConsent?.let {
            outState.putString(STATE_PENDING_DNS_HOST, it)
            outState.putBoolean(STATE_PENDING_DNS_VALIDATED, pendingDnsValidatedForConsent)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!viewModel.uiState.value.isRemote) {
            if (!hasSelfControlAccess()) {
                Toast.makeText(this, R.string.self_control_section_locked_by_guardian, Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            viewModel.refreshUnaffiliatedStatusAsync()
        }
        renderHiddenBrowserSummaryCard(viewModel.uiState.value)
    }

    private fun hasSelfControlAccess(): Boolean =
        SelfControlAccessGateRegistry.getActiveGate().canAccess(this) &&
            SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.WEB_FILTER)

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(DnsPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val host = bundle.getString(DnsPickerBottomSheet.RESULT_DNS_HOST) ?: return@setFragmentResultListener
            val validated = bundle.getBoolean(DnsPickerBottomSheet.RESULT_VALIDATED, false)
            val state = viewModel.uiState.value
            val wasLocalVpnForAds = state.needsLocalVpnForAdBlocking
            val willNeedLocalVpnForAds = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                .requiresLocalVpnForAdBlocking(state.isAdBlocking, host)
            if (!state.isRemote && !wasLocalVpnForAds && willNeedLocalVpnForAds) {
                if (isBlockedByDataSaverForLocalVpn()) {
                    return@setFragmentResultListener
                }
                pendingDnsHostForConsent = host
                pendingDnsValidatedForConsent = validated
                if (!ensureVpnConsentOrPrompt(VpnConsentSource.DNS_HOST_LOCAL_VPN)) {
                    return@setFragmentResultListener
                }
                pendingDnsHostForConsent = null
                pendingDnsValidatedForConsent = false
                requestBatteryExemptionForLocalVpnIfNeeded()
            }
            viewModel.updateDnsHost(host, validated)
        }
        supportFragmentManager.setFragmentResultListener(WebsiteRulesBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val blocked = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_BLOCKED_URLS)?.toSet() ?: emptySet()
            val allowed = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_ALLOWED_URLS)?.toSet() ?: emptySet()
            viewModel.updateWebsiteRules(blocked, allowed)
        }
        supportFragmentManager.setFragmentResultListener(SecondaryProfileResolutionDialogFragment.REQUEST_KEY, this) { _, bundle ->
            when (bundle.getString(SecondaryProfileResolutionDialogFragment.RESULT_ACTION)) {
                SecondaryProfileResolutionDialogFragment.ACTION_OPEN_SETTINGS -> openCloneSettingsFallback()
                SecondaryProfileResolutionDialogFragment.ACTION_CONFIRM_REMOVE -> {
                    val profile = SecondaryProfileResolutionDialogFragment.extractConfirmedProfile(bundle)
                        ?: return@setFragmentResultListener
                    executeSingleProfileRemovalFromWebFilter(profile)
                }
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_CAPABILITY_BLOCKED, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                openSelectiveProfileResolutionFromWebFilter()
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false
                finish()
            }
        }
        supportFragmentManager.setFragmentResultListener(REQ_DATA_SAVER_GUARD, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                com.drmohammed.antiporn.core.network.DataSaverGuard.openUnrestrictedDataSettings(this)
            }
        }
    }

    private fun setupListeners() = with(binding) {
        toolbarWebFilter.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        val openDnsPicker = View.OnClickListener {
            supportFragmentManager.showSafely(DnsPickerBottomSheet.TAG) {
                DnsPickerBottomSheet.newInstance(viewModel.uiState.value.dnsHost)
            }
        }
        layoutDnsSummaryRow.setOnClickListener(openDnsPicker)
        btnChangeDns.setOnClickListener(openDnsPicker)
        switchBlockExternalVpn.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            val state = viewModel.uiState.value
            if (!isChecked) {
                val needsLocalVpnConsentCheck = !state.isRemote &&
                    (state.isFullSystemFiltering ||
                        com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                            .requiresLocalVpnForAdBlocking(state.isAdBlocking, state.dnsHost) ||
                        state.isLocalVpnFallbackEnabled)
                if (needsLocalVpnConsentCheck && !ensureVpnConsentOrPrompt(VpnConsentSource.EXTERNAL_VPN_ALLOW)) {
                    isProgrammaticUiUpdate = true
                    switchBlockExternalVpn.isChecked = true
                    isProgrammaticUiUpdate = false
                    return@setOnCheckedChangeListener
                }
                viewModel.setBlockExternalVpn(false)
                if (state.isFullSystemFiltering) {
                    showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
                }
            } else {
                viewModel.setBlockExternalVpn(true)
            }
        }
        switchBlockIncognito.setOnCheckedChangeListener { _, c -> if (!isProgrammaticUiUpdate) viewModel.setIncognitoBlocked(c) }
        switchBlockTelegramWeb.setOnCheckedChangeListener { _, c -> if (!isProgrammaticUiUpdate) viewModel.setTelegramWebBlocked(c) }
        switchYouTubeRestricted.setOnCheckedChangeListener { _, c -> if (!isProgrammaticUiUpdate) viewModel.setYouTubeRestricted(c) }
        toggleGroupSiteMode.addOnButtonCheckedListener { _, id, c ->
            if (!isProgrammaticUiUpdate && c) {
                viewModel.setWhitelistOnlyMode(id == R.id.btnModeWhitelist, promptIfEmpty = true)
            }
        }
        btnManageWebsites.setOnClickListener {
            supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
                val s = viewModel.uiState.value
                WebsiteRulesBottomSheet.newInstance(
                    blockedUrls = s.blockedUrls,
                    allowedUrls = s.allowedUrls,
                    initialTabIsAllowed = s.isWhitelistOnlyMode,
                    isWhitelistMode = s.isWhitelistOnlyMode
                )
            }
        }
        headerAdvancedSettings.setOnClickListener { viewModel.toggleAdvancedExpanded() }
        btnDisableFullSystemFromWarning.setOnClickListener { viewModel.setFullSystemFiltering(false) }
        switchFullSystemFilter.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (isChecked && isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            val state = viewModel.uiState.value
            if (isChecked && !state.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.FULL_SYSTEM)) {
                resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            viewModel.setFullSystemFiltering(isChecked)
            if (isChecked) requestBatteryExemptionForLocalVpnIfNeeded()
            if (isChecked && state.isWhitelistOnlyMode) {
                showAlert(getString(R.string.dialog_whitelist_full_system_warning_title), getString(R.string.dialog_whitelist_full_system_warning_msg))
            } else if (isChecked && !state.isBlockExternalVpn) {
                showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
            }
        }
        switchBlockAds.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            val state = viewModel.uiState.value
            val needsLocalVpn = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                .requiresLocalVpnForAdBlocking(isChecked, state.dnsHost)
            if (isChecked && needsLocalVpn && isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            if (needsLocalVpn && !state.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.AD_BLOCKING)) {
                resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            viewModel.setAdBlocking(isChecked)
            if (needsLocalVpn) requestBatteryExemptionForLocalVpnIfNeeded()
        }
        switchLocalVpnFallback.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (isChecked && isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            if (isChecked && !viewModel.uiState.value.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.LOCAL_VPN_FALLBACK)) {
                resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            viewModel.setLocalVpnFallbackEnabled(isChecked)
            if (isChecked) requestBatteryExemptionForLocalVpnIfNeeded()
        }
        btnResolveSecondaryProfile.setOnClickListener { if (!viewModel.uiState.value.isRemote) openSelectiveProfileResolutionFromWebFilter() }
        btnSaveWebFilterChanges.setOnClickListener { viewModel.saveChanges() }
    }

    private fun isBlockedByDataSaverForLocalVpn(): Boolean {
        if (viewModel.uiState.value.isRemote) return false
        if (!com.drmohammed.antiporn.core.network.DataSaverGuard.isAppBlockedByDataSaver(this)) return false
        supportFragmentManager.showSafely(TAG_DATA_SAVER_GUARD) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DATA_SAVER_GUARD,
                titleRes = R.string.dialog_data_saver_local_vpn_title,
                messageText = getString(R.string.dialog_data_saver_local_vpn_msg),
                positiveRes = R.string.btn_fix_data_saver_now,
                negativeRes = R.string.btn_cancel
            )
        }
        return true
    }

    private fun requestBatteryExemptionForLocalVpnIfNeeded() {
        if (!viewModel.uiState.value.isRemote) {
            com.drmohammed.antiporn.core.util.BatteryExemptionHelper.requestExemptionIfNeeded(this)
        }
    }

    private fun resetSwitchUnchecked(sw: MaterialSwitch) {
        isProgrammaticUiUpdate = true; sw.isChecked = false; isProgrammaticUiUpdate = false
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderState(it) } }
                launch { viewModel.events.collect { handleEvent(it) } }
                if (!viewModel.uiState.value.isRemote) {
                    launch {
                        policyRepository.currentPolicyFlow.collect { policy ->
                            latestLocalHiddenBrowserConfig = policy.hiddenBrowserShieldConfig.normalized()
                            viewModel.syncRemoteHiddenBrowserPolicy(policy)
                            renderHiddenBrowserSummaryCard(viewModel.uiState.value)
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: WebFilterUiState) = with(binding) {
        renderEngineBanner(state)
        tvDnsActiveSummary.text = when (state.selectedDnsPreset) {
            DnsPreset.CLOUDFLARE -> getString(R.string.web_dns_summary_cloudflare)
            DnsPreset.ADGUARD -> getString(R.string.web_dns_summary_adguard)
            DnsPreset.CONTROLD -> getString(R.string.web_dns_summary_controld)
            DnsPreset.CLEANBROWSING -> getString(R.string.web_dns_summary_cleanbrowsing)
            DnsPreset.CUSTOM -> getString(R.string.web_dns_summary_custom_format, state.dnsHost)
        }
        tvDnsActiveHost.text = state.dnsHost.ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
        when (state.selectedDnsPreset) {
            DnsPreset.CLOUDFLARE -> {
                tvDnsActiveSpeed.visibility = View.VISIBLE
                tvDnsActiveSpeed.setText(R.string.dns_speed_cloudflare)
                tvDnsActiveSpeed.setTextColor(getColor(R.color.status_green))
            }
            DnsPreset.ADGUARD -> {
                tvDnsActiveSpeed.visibility = View.VISIBLE
                tvDnsActiveSpeed.setText(R.string.dns_speed_adguard)
                tvDnsActiveSpeed.setTextColor(
                    MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
            }
            DnsPreset.CONTROLD -> {
                tvDnsActiveSpeed.visibility = View.VISIBLE
                tvDnsActiveSpeed.setText(R.string.dns_speed_controld)
                tvDnsActiveSpeed.setTextColor(getColor(R.color.status_orange))
            }
            DnsPreset.CLEANBROWSING -> {
                tvDnsActiveSpeed.visibility = View.VISIBLE
                tvDnsActiveSpeed.setText(R.string.dns_speed_cleanbrowsing)
                tvDnsActiveSpeed.setTextColor(getColor(R.color.status_green))
            }
            DnsPreset.CUSTOM -> {
                tvDnsActiveSpeed.visibility = View.GONE
            }
        }

        val scopeRes = if (state.isFullSystemFiltering) R.string.web_scope_badge_all_device else R.string.web_scope_badge_browsers
        tvWebsiteRulesScopeBadge.setText(scopeRes)
        tvBadgeTelegramScope.setText(scopeRes)
        tvBadgeYouTubeScope.setText(scopeRes)

        isProgrammaticUiUpdate = true
        switchBlockExternalVpn.isChecked = state.isBlockExternalVpn
        switchBlockIncognito.isChecked = state.isIncognitoBlocked
        switchBlockTelegramWeb.isChecked = state.isTelegramWebBlocked
        switchYouTubeRestricted.isChecked = state.isYouTubeRestricted
        switchFullSystemFilter.isChecked = state.isFullSystemFiltering
        switchBlockAds.isChecked = state.isAdBlocking
        switchLocalVpnFallback.isChecked = state.isLocalVpnFallbackEnabled
        toggleGroupSiteMode.check(if (state.isWhitelistOnlyMode) R.id.btnModeWhitelist else R.id.btnModeBlocklist)
        isProgrammaticUiUpdate = false

        tvWebsitesSummary.text = if (state.isWhitelistOnlyMode) {
            getString(R.string.web_sites_summary_allowed_only, state.allowedUrls.size)
        } else {
            getString(R.string.web_sites_summary_blocked_only, state.blockedUrls.size)
        }
        tvWebsiteRulesFullFilterHint.visibility = if (state.showFullFilterUpsellHint) View.VISIBLE else View.GONE
        layoutWhitelistWarning.visibility = if (state.showWhitelistFullSystemWarning) View.VISIBLE else View.GONE
        layoutUnaffiliatedWarning.visibility = if (state.showUnaffiliatedLocalWarning) View.VISIBLE else View.GONE

        if (state.isAdsHandledNativelyByDns) {
            tvBlockAdsBadge.setText(R.string.web_badge_via_dns)
            tvAdsDnsHint.visibility = View.GONE
        } else {
            tvBlockAdsBadge.setText(R.string.web_badge_local_vpn)
            if (state.adBlockDnsHint == AdBlockDnsHint.POSSIBLE_CUSTOM_DNS) {
                tvAdsDnsHint.visibility = View.VISIBLE
                tvAdsDnsHint.setText(R.string.web_ads_dns_custom_hint)
            } else {
                tvAdsDnsHint.visibility = View.GONE
            }
        }

        containerAdvancedContent.visibility = if (state.isAdvancedExpanded) View.VISIBLE else View.GONE
        ivAdvancedArrow.rotation = if (state.isAdvancedExpanded) 180f else 0f

        val dirty = state.hasUnsavedChanges()
        tvUnsavedChangesHint.visibility = if (dirty) View.VISIBLE else View.GONE
        btnSaveWebFilterChanges.isEnabled = dirty && !state.isSaving
        btnSaveWebFilterChanges.alpha = if (dirty && !state.isSaving) 1.0f else 0.5f
        backPressedCallback.isEnabled = dirty || state.isSaving
        renderHiddenBrowserSummaryCard(state)
        listOf(
            layoutDnsSummaryRow, btnChangeDns, switchBlockExternalVpn, switchBlockIncognito,
            switchBlockTelegramWeb, switchYouTubeRestricted, btnModeBlocklist, btnModeWhitelist,
            btnManageWebsites, btnDisableFullSystemFromWarning, switchFullSystemFilter,
            switchBlockAds, switchLocalVpnFallback, btnResolveSecondaryProfile,
            includeHiddenBrowserSummary.root
        ).forEach { it.isEnabled = !state.isSaving }
    }

    private fun renderHiddenBrowserSummaryCard(state: WebFilterUiState) {
        val isLockedByGuardian = !state.isRemote &&
            !SelfControlAccessGateRegistry.isSectionPermitted(this, SelfControlSection.HIDDEN_BROWSER_SHIELD)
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
                val intent = HiddenBrowserSummaryCardBinder.createLaunchIntent(
                    context = this,
                    isRemote = state.isRemote,
                    wardId = state.wardId,
                    policy = state.initialPolicy
                )
                hiddenBrowserLauncher.launch(intent)
            }
        )
    }

    private fun renderEngineBanner(state: WebFilterUiState) = with(binding) {
        val isLight = state.engineMode == EngineMode.LIGHT_PRIVATE_DNS
        val bg = if (isLight) getColor(R.color.status_green_bg) else MaterialColors.getColor(root, com.google.android.material.R.attr.colorSecondaryContainer)
        val accent = if (isLight) getColor(R.color.status_green) else MaterialColors.getColor(root, com.google.android.material.R.attr.colorSecondary)
        cardEngineStatus.setCardBackgroundColor(bg)
        cardEngineStatus.strokeColor = accent
        ivEngineStatusIcon.setImageResource(if (isLight) R.drawable.ic_shield_dns else R.drawable.ic_shield_vpn)
        ivEngineStatusIcon.setColorFilter(accent)
        tvEngineStatusTitle.setText(if (isLight) R.string.web_engine_status_light_title else R.string.web_engine_status_vpn_title)
        tvEngineStatusDesc.setText(if (isLight) R.string.web_engine_status_light_desc else R.string.web_engine_status_vpn_desc)
    }

    private fun handleEvent(event: WebFilterUiEvent) {
        when (event) {
            is WebFilterUiEvent.SaveSuccess -> {
                val res = if (viewModel.uiState.value.isRemote) R.string.toast_guardian_policy_saved else R.string.toast_self_policy_saved
                Toast.makeText(applicationContext, res, Toast.LENGTH_SHORT).show()
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_UPDATED_POLICY_JSON, event.policyJson))
                backPressedCallback.isEnabled = false
                finish()
            }
            is WebFilterUiEvent.SaveFailed -> Toast.makeText(applicationContext, if (event.isRemote) R.string.toast_guardian_policy_save_failed else R.string.toast_self_policy_save_failed, Toast.LENGTH_LONG).show()
            is WebFilterUiEvent.ValidationErrorDns -> showAlert(event.title ?: getString(R.string.dns_probe_dialog_failed_title), event.message)
            is WebFilterUiEvent.InvalidDnsHostFormat -> Toast.makeText(this, R.string.error_invalid_dns_host, Toast.LENGTH_SHORT).show()
            is WebFilterUiEvent.CapabilityBlocked -> if (!viewModel.uiState.value.isRemote) showWebFilterSaveBlockedDialog(event.capability)
            is WebFilterUiEvent.EmptyWhitelistError -> showAlert(getString(R.string.dialog_empty_whitelist_title), getString(R.string.dialog_empty_whitelist_desc))
            is WebFilterUiEvent.OpenAllowedRulesForStudyMode -> {
                supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
                    val s = viewModel.uiState.value
                    WebsiteRulesBottomSheet.newInstance(
                        blockedUrls = s.blockedUrls,
                        allowedUrls = s.allowedUrls,
                        initialTabIsAllowed = true,
                        isWhitelistMode = true
                    )
                }
            }
        }
    }

    private fun ensureVpnConsentOrPrompt(source: VpnConsentSource): Boolean {
        if (source != VpnConsentSource.EXTERNAL_VPN_ALLOW &&
            SafeDpmGateway.isDeviceOwner(this) &&
            viewModel.uiState.value.isBlockExternalVpn
        ) return true
        if (pendingVpnConsentSource != null) return false
        val prepareIntent = runCatching { VpnService.prepare(this) }.getOrElse {
            Timber.w(it, "VpnService.prepare failed")
            Toast.makeText(this, R.string.vpn_permission_denied_msg, Toast.LENGTH_SHORT).show()
            return false
        }
        if (prepareIntent != null) {
            pendingVpnConsentSource = source
            runCatching { vpnConsentLauncher.launch(prepareIntent) }.onFailure {
                Timber.w(it, "Failed launching VPN consent activity")
                pendingVpnConsentSource = null
                Toast.makeText(this, R.string.vpn_permission_denied_msg, Toast.LENGTH_SHORT).show()
            }
            return false
        }
        return true
    }

    private fun showWebFilterSaveBlockedDialog(capability: WebFilterCapabilityResult) {
        if (isFinishing || isDestroyed) return
        val message = when (capability) {
            is WebFilterCapabilityResult.BlockedDnsHostChange -> getString(R.string.dialog_web_filter_save_blocked_dns_msg, capability.requestedHost, capability.lockedHost)
            is WebFilterCapabilityResult.BlockedLocalFilterByLockedDot -> getString(R.string.dialog_web_filter_save_blocked_filter_msg, capability.lockedHost)
            is WebFilterCapabilityResult.BlockedHostilePrivateDns -> getString(R.string.dialog_web_filter_save_blocked_hostile_msg, capability.hostileHost)
            is WebFilterCapabilityResult.Allowed -> return
        }
        supportFragmentManager.showSafely(TAG_CAPABILITY_BLOCKED) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CAPABILITY_BLOCKED,
                titleRes = R.string.dialog_web_filter_save_blocked_title,
                messageText = message,
                positiveRes = R.string.btn_resolve_secondary_profile_now,
                negativeRes = android.R.string.cancel
            )
        }
    }

    private fun openSelectiveProfileResolutionFromWebFilter() {
        val appCtx = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val secondaries = SecondaryProfileDetector.getSecondaryProfiles(appCtx)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (secondaries.isEmpty()) { openCloneSettingsFallback(); return@withContext }
                    supportFragmentManager.showSafely(SecondaryProfileResolutionDialogFragment.TAG_SELECT) {
                        SecondaryProfileResolutionDialogFragment.newSelectionInstance(secondaries)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.e(e, "Failed loading secondary profiles from WebFilterSettingsActivity")
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) openCloneSettingsFallback()
                }
            }
        }
    }

    private fun openCloneSettingsFallback() = runCatching { startActivity(SecondaryProfileDetector.resolveCloneSettingsIntent(this)) }
        .onFailure {
            Timber.w(it, "Failed opening clone settings fallback")
            Toast.makeText(applicationContext, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
        }

    private fun executeSingleProfileRemovalFromWebFilter(profile: SecondaryProfileDetector.UnaffiliatedProfileInfo) {
        val appCtx = applicationContext
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO + NonCancellable) {
                    val removal = SecondaryProfileDetector.removeSecondaryProfileAndAwait(appCtx, profile)
                    if (removal.allSecondariesCleared) CurfewVpnDnsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(appCtx, false)
                    if (removal.removedTarget) ProtectionEngine.applyAll(appCtx)
                    viewModel.refreshUnaffiliatedStatusAsync()
                    removal
                }
                if (isFinishing || isDestroyed) return@launch
                val msgRes = when {
                    result.allSecondariesCleared -> R.string.msg_cloned_app_removed_success
                    result.removedTarget -> R.string.msg_profile_removed_more_remaining
                    else -> R.string.msg_cloned_app_remove_failed
                }
                Toast.makeText(appCtx, msgRes, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.e(e, "Failed removing secondary profile userId=%d", profile.userId)
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(appCtx, R.string.msg_cloned_app_remove_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showDiscardConfirmationDialog() {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISCARD_CHANGES,
                titleRes = R.string.dialog_unsaved_changes_title,
                messageRes = R.string.dialog_unsaved_changes_msg,
                positiveRes = R.string.btn_discard_changes,
                negativeRes = R.string.btn_keep_editing
            )
        }
    }

    private fun showAlert(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        supportFragmentManager.showSafely(TAG_ALERT) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_ALERT,
                titleText = title,
                messageText = message,
                positiveRes = android.R.string.ok
            )
        }
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"
        private const val STATE_PENDING_VPN_CONSENT_SOURCE = "state_pending_vpn_consent_source"
        private const val STATE_PENDING_DNS_HOST = "state_pending_dns_host"
        private const val STATE_PENDING_DNS_VALIDATED = "state_pending_dns_validated"
        private const val REQ_CAPABILITY_BLOCKED = "req_wf_capability_blocked"
        private const val TAG_CAPABILITY_BLOCKED = "tag_wf_capability_blocked"
        private const val REQ_DISCARD_CHANGES = "req_wf_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_wf_discard_changes"
        private const val REQ_ALERT = "req_wf_alert"
        private const val TAG_ALERT = "tag_wf_alert"
        private const val REQ_DATA_SAVER_GUARD = "req_web_filter_data_saver_guard"
        private const val TAG_DATA_SAVER_GUARD = "tag_web_filter_data_saver_guard"
    }
}
