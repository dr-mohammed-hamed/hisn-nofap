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
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.WebFilterCapabilityResult
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.hiddenbrowser.model.HiddenBrowserShieldConfig
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserSummaryCardBinder
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.SecondaryProfileResolutionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.Locale

class WebFilterSettingsActivity : AppCompatActivity() {

    private val policyRepository: PolicyRepository by inject()
    private val lockStore: SelfControlLockStore by inject()
    private val selfControlGuard: SelfControlGuard by inject()
    private val viewModel: WebFilterViewModel by viewModel()
    private lateinit var binding: ActivityWebFilterSettingsBinding
    private lateinit var lockDelegate: WebFilterOptionLockDelegate

    private enum class VpnConsentSource { FULL_SYSTEM, AD_BLOCKING, LOCAL_VPN_FALLBACK, EXTERNAL_VPN_ALLOW, DNS_HOST_LOCAL_VPN }

    private var isProgrammaticUiUpdate = false
    private var pendingVpnConsentSource: VpnConsentSource? = null
    private var pendingDnsHostForConsent: String? = null
    private var pendingDnsValidatedForConsent: Boolean = false
    private var latestLocalHiddenBrowserConfig: HiddenBrowserShieldConfig? = null
    private var lastRenderedGuardianLocks: Map<String, String>? = null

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
        val granted = runCatching { VpnService.prepare(this) == null }.getOrElse {
            Timber.w(it, "VpnService.prepare failed in consent result")
            false
        }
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
        if (!granted) {
            HisnFeedback.show(
                binding.layoutRootWebFilterSettings,
                R.string.vpn_permission_denied_msg,
                HisnFeedback.Severity.WARNING
            )
        }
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
        if (!isRemote && !ensureSelfControlAccess()) {
            finish()
            return
        }
        val initialPolicy = resolveInitialPolicy(isRemote, wardId) ?: return
        val newlyInitialized = viewModel.initialize(isRemote, wardId, initialPolicy)
        lockDelegate = WebFilterOptionLockDelegate(
            activity = this,
            lockStore = lockStore,
            selfControlGuard = selfControlGuard,
            policyRepository = policyRepository,
            isRemote = isRemote,
            viewModel = viewModel
        )
        lockDelegate.startObservingAndReattach(
            savedInstanceState = savedInstanceState,
            onSaveAllowed = { viewModel.saveChanges() },
            onSaveExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            },
            onOpenHiddenBrowserGranted = { launchHiddenBrowserSettings() }
        )
        if (!isRemote) {
            com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder(
                context = this,
                binding = binding.bannerLockStatus,
                lockStore = lockStore,
                lifecycleOwner = this
            ).bind(
                listOf(
                    LockTargetIds.PAGE_WEB_FILTER,
                    LockTargetIds.WEB_DNS,
                    LockTargetIds.WEB_SITE_MODE,
                    LockTargetIds.WEB_SITE_RULES,
                    LockTargetIds.WEB_EXTERNAL_VPN,
                    LockTargetIds.WEB_INCOGNITO,
                    LockTargetIds.WEB_YOUTUBE_RESTRICTED,
                    LockTargetIds.WEB_FORCE_GOOGLE,
                    LockTargetIds.WEB_FULL_SYSTEM,
                    LockTargetIds.WEB_BLOCK_ADS,
                    LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
                    LockTargetIds.PAGE_HIDDEN_BROWSER
                )
            )
        }
        savedInstanceState?.let {
            if (it.containsKey(STATE_PENDING_VPN_CONSENT_SOURCE)) {
                pendingVpnConsentSource = VpnConsentSource.entries.getOrNull(it.getInt(STATE_PENDING_VPN_CONSENT_SOURCE, -1))
            }
            pendingDnsHostForConsent = it.getString(STATE_PENDING_DNS_HOST)
            pendingDnsValidatedForConsent = it.getBoolean(STATE_PENDING_DNS_VALIDATED, false)
            if (newlyInitialized) viewModel.restoreFromSavedState(it)
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        lockDelegate.bindOptionLocks(binding)
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
    }

    private fun resolveInitialPolicy(isRemote: Boolean, wardId: String): DevicePolicyBundle? {
        if (!isRemote) return policyRepository.getCurrentPolicy()
        val parsed = if (wardId.isNotBlank()) RemotePolicyHandoffCache.resolveFromIntent(intent, EXTRA_POLICY_JSON) else null
        if (parsed == null) {
            Timber.e("Refusing remote launch: missing/invalid wardId or policy handoff")
            Toast.makeText(applicationContext, getString(R.string.toast_guardian_policy_save_failed), Toast.LENGTH_LONG).show()
            finish()
        }
        return parsed
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::lockDelegate.isInitialized) lockDelegate.exportPendingUnlocks(outState)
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
            if (!ensureSelfControlAccess()) {
                finish()
                return
            }
            viewModel.refreshUnaffiliatedStatusAsync()
        }
        if (::lockDelegate.isInitialized) lockDelegate.refreshAllAttachedPills()
        installedBrowsersCardBinder.refreshAsync(viewModel.uiState.value)
        renderHiddenBrowserSummaryCard(viewModel.uiState.value)
        renderInstalledBrowsersSummaryCard(viewModel.uiState.value)
    }

    private fun ensureSelfControlAccess(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WEB_FILTER)
        if (result != com.drmohammed.antiporn.ui.control.gate.LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(DnsPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val host = bundle.getString(DnsPickerBottomSheet.RESULT_DNS_HOST) ?: return@setFragmentResultListener
            val validated = bundle.getBoolean(DnsPickerBottomSheet.RESULT_VALIDATED, false)
            val state = viewModel.uiState.value
            if (!state.isRemote) {
                val cleanInitialDns = state.initialPolicy.dnsHost.trim()
                    .ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
                val cleanHost = host.trim()
                val wasUnlocked = lockDelegate.dnsPickerUnlockedOnce
                lockDelegate.dnsPickerUnlockedOnce = false
                if (cleanHost.equals(cleanInitialDns, ignoreCase = true)) {
                    lockDelegate.authorizedDnsHost = null
                } else if (wasUnlocked) {
                    lockDelegate.authorizedDnsHost = cleanHost.lowercase(Locale.ROOT)
                }
            }
            val wasLocalVpnForAds = state.needsLocalVpnForAdBlocking
            val willNeedLocalVpnForAds = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                .requiresLocalVpnForAdBlocking(state.isAdBlocking, host, state.isFullSystemFiltering)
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
            val weakeningAuthorized = bundle.getBoolean(WebsiteRulesBottomSheet.RESULT_WEAKENING_AUTHORIZED, false)
            if (weakeningAuthorized && !viewModel.uiState.value.isRemote) {
                lockDelegate.authorizedSiteRulesSnapshot = blocked to allowed
            }
            viewModel.updateWebsiteRules(blocked, allowed)
        }
        supportFragmentManager.setFragmentResultListener(InstalledBrowsersBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val json = bundle.getString(InstalledBrowsersBottomSheet.RESULT_CONFIG_JSON)
                ?: return@setFragmentResultListener
            val updated = runCatching {
                com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
                    .fromJson(org.json.JSONObject(json))
            }.onFailure {
                Timber.tag("WebFilterSettings").w(it, "Failed parsing UnmanagedBrowserGuardConfig result")
            }.getOrNull() ?: return@setFragmentResultListener
            viewModel.updateUnmanagedBrowserGuardConfig(updated)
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
        supportFragmentManager.setFragmentResultListener(REQ_CONFIRM_SWITCH_WHITELIST, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_SITE_MODE)
                viewModel.setWhitelistOnlyMode(true, promptIfEmpty = true)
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
            val state = viewModel.uiState.value
            val showPicker = {
                supportFragmentManager.showSafely(DnsPickerBottomSheet.TAG) {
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
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            val state = viewModel.uiState.value
            if (!isChecked) {
                handleSwitchWeakening(switchBlockExternalVpn, LockTargetIds.WEB_EXTERNAL_VPN, REQ_UNLOCK_WEB_EXTERNAL_VPN) {
                    val current = viewModel.uiState.value
                    val needsLocalVpnConsentCheck = !current.isRemote &&
                        (current.isFullSystemFiltering ||
                            com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                                .requiresLocalVpnForAdBlocking(current.isAdBlocking, current.dnsHost, current.isFullSystemFiltering) ||
                            current.isLocalVpnFallbackEnabled)
                    if (needsLocalVpnConsentCheck && !ensureVpnConsentOrPrompt(VpnConsentSource.EXTERNAL_VPN_ALLOW)) {
                        isProgrammaticUiUpdate = true
                        switchBlockExternalVpn.isChecked = true
                        isProgrammaticUiUpdate = false
                        return@handleSwitchWeakening
                    }
                    viewModel.setBlockExternalVpn(false)
                    if (current.isFullSystemFiltering) {
                        showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
                    }
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_EXTERNAL_VPN)
                viewModel.setBlockExternalVpn(true)
            }
        }
        switchBlockIncognito.setOnCheckedChangeListener { _, c ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!c) {
                handleSwitchWeakening(switchBlockIncognito, LockTargetIds.WEB_INCOGNITO, REQ_UNLOCK_WEB_INCOGNITO) {
                    viewModel.setIncognitoBlocked(false)
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_INCOGNITO)
                viewModel.setIncognitoBlocked(true)
            }
        }
        switchYouTubeRestricted.setOnCheckedChangeListener { _, c ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!c) {
                handleSwitchWeakening(switchYouTubeRestricted, LockTargetIds.WEB_YOUTUBE_RESTRICTED, REQ_UNLOCK_WEB_YOUTUBE) {
                    viewModel.setYouTubeRestricted(false)
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_YOUTUBE_RESTRICTED)
                viewModel.setYouTubeRestricted(true)
            }
        }
        switchForceGoogleSearch.setOnCheckedChangeListener { _, c ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!c) {
                handleSwitchWeakening(switchForceGoogleSearch, LockTargetIds.WEB_FORCE_GOOGLE, REQ_UNLOCK_WEB_FORCE_GOOGLE) {
                    viewModel.setForceGoogleSearchEnabled(false)
                }
            } else {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_FORCE_GOOGLE)
                viewModel.setForceGoogleSearchEnabled(true)
            }
        }
        btnSwitchToWhitelistMode.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.isWhitelistOnlyMode) {
                supportFragmentManager.showSafely(TAG_CONFIRM_SWITCH_WHITELIST) {
                    ConfirmActionDialogFragment.newInstance(
                        requestKey = REQ_CONFIRM_SWITCH_WHITELIST,
                        titleRes = R.string.web_whitelist_confirm_title,
                        messageRes = R.string.web_whitelist_confirm_msg,
                        positiveRes = R.string.web_whitelist_confirm_positive,
                        negativeRes = R.string.btn_cancel
                    )
                }
                return@setOnClickListener
            }
            if (!state.isRemote &&
                LockTargetIds.WEB_SITE_MODE !in lockDelegate.authorizedInDraft &&
                lockDelegate.isLocalTargetLocked(LockTargetIds.WEB_SITE_MODE)
            ) {
                lockDelegate.interceptAction(LockTargetIds.WEB_SITE_MODE, REQ_UNLOCK_WEB_SITE_MODE) {
                    lockDelegate.authorizedInDraft += LockTargetIds.WEB_SITE_MODE
                    viewModel.setWhitelistOnlyMode(false, promptIfEmpty = false)
                }
                return@setOnClickListener
            }
            viewModel.setWhitelistOnlyMode(false, promptIfEmpty = false)
        }
        btnManageWebsites.setOnClickListener {
            supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
                val s = viewModel.uiState.value
                WebsiteRulesBottomSheet.newInstance(
                    blockedUrls = s.blockedUrls,
                    allowedUrls = s.allowedUrls,
                    initialTabIsAllowed = s.isWhitelistOnlyMode,
                    isWhitelistMode = s.isWhitelistOnlyMode,
                    isFullSystemFiltering = s.isFullSystemFiltering,
                    isRemote = s.isRemote
                )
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
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(switchFullSystemFilter, LockTargetIds.WEB_FULL_SYSTEM, REQ_UNLOCK_WEB_FULL_SYSTEM) {
                    viewModel.setFullSystemFiltering(false)
                }
                return@setOnCheckedChangeListener
            }
            if (isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            val state = viewModel.uiState.value
            if (!state.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.FULL_SYSTEM)) {
                resetSwitchUnchecked(switchFullSystemFilter)
                return@setOnCheckedChangeListener
            }
            lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_FULL_SYSTEM)
            viewModel.setFullSystemFiltering(true)
            requestBatteryExemptionForLocalVpnIfNeeded()
            if (state.isWhitelistOnlyMode) {
                showAlert(getString(R.string.dialog_whitelist_full_system_warning_title), getString(R.string.dialog_whitelist_full_system_warning_msg))
            } else if (!state.isBlockExternalVpn) {
                showAlert(getString(R.string.dialog_external_vpn_coexistence_title), getString(R.string.dialog_external_vpn_coexistence_msg))
            }
        }
        switchBlockAds.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            val state = viewModel.uiState.value
            if (!state.isFullSystemFiltering) {
                resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            if (!isChecked) {
                handleSwitchWeakening(switchBlockAds, LockTargetIds.WEB_BLOCK_ADS, REQ_UNLOCK_WEB_BLOCK_ADS) {
                    viewModel.setAdBlocking(false)
                }
                return@setOnCheckedChangeListener
            }
            val needsLocalVpn = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
                .requiresLocalVpnForAdBlocking(true, state.dnsHost, state.isFullSystemFiltering)
            if (needsLocalVpn && isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            if (needsLocalVpn && !state.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.AD_BLOCKING)) {
                resetSwitchUnchecked(switchBlockAds)
                return@setOnCheckedChangeListener
            }
            authorizedInDraftRemovedForAds()
            viewModel.setAdBlocking(true)
            if (needsLocalVpn) requestBatteryExemptionForLocalVpnIfNeeded()
        }
        switchLocalVpnFallback.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUiUpdate) return@setOnCheckedChangeListener
            if (!isChecked) {
                handleSwitchWeakening(switchLocalVpnFallback, LockTargetIds.WEB_LOCAL_VPN_FALLBACK, REQ_UNLOCK_WEB_LOCAL_VPN_FALLBACK) {
                    viewModel.setLocalVpnFallbackEnabled(false)
                }
                return@setOnCheckedChangeListener
            }
            if (isBlockedByDataSaverForLocalVpn()) {
                resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            if (!viewModel.uiState.value.isRemote && !ensureVpnConsentOrPrompt(VpnConsentSource.LOCAL_VPN_FALLBACK)) {
                resetSwitchUnchecked(switchLocalVpnFallback)
                return@setOnCheckedChangeListener
            }
            lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_LOCAL_VPN_FALLBACK)
            viewModel.setLocalVpnFallbackEnabled(true)
            requestBatteryExemptionForLocalVpnIfNeeded()
        }
        btnResolveSecondaryProfile.setOnClickListener { if (!viewModel.uiState.value.isRemote) openSelectiveProfileResolutionFromWebFilter() }
        btnSaveWebFilterChanges.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.isRemote && !com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(this@WebFilterSettingsActivity)) {
                return@setOnClickListener
            }
            lockDelegate.interceptSaveIfWeakened(state) { viewModel.saveChanges() }
        }
    }

    private fun authorizedInDraftRemovedForAds() {
        lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_BLOCK_ADS)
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
            setSwitchCheckedSilently = { s, checked ->
                isProgrammaticUiUpdate = true
                try {
                    s.isChecked = checked
                } finally {
                    isProgrammaticUiUpdate = false
                }
            },
            onAllowed = onAllowed
        )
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
        isProgrammaticUiUpdate = true
        try {
            sw.isChecked = false
        } finally {
            isProgrammaticUiUpdate = false
        }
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
                            renderInstalledBrowsersSummaryCard(viewModel.uiState.value)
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
        tvDnsActiveHost.visibility = if (state.selectedDnsPreset == DnsPreset.CUSTOM) View.VISIBLE else View.GONE
        cardDnsAdblockBadge.isVisible = state.showDnsAdblockBadge

        val scopeRes = if (state.isFullSystemFiltering) R.string.web_scope_badge_all_device else R.string.web_scope_badge_browsers
        tvWebsiteRulesScopeBadge.setText(scopeRes)

        isProgrammaticUiUpdate = true
        try {
            switchBlockExternalVpn.isChecked = state.isBlockExternalVpn
            switchBlockIncognito.isChecked = state.isIncognitoBlocked
            switchYouTubeRestricted.isChecked = state.isYouTubeRestricted
            switchForceGoogleSearch.isChecked = state.isForceGoogleSearchEnabled
            switchFullSystemFilter.isChecked = state.isFullSystemFiltering
            switchBlockAds.isChecked = state.isAdBlocking
            switchLocalVpnFallback.isChecked = state.isLocalVpnFallbackEnabled
        } finally {
            isProgrammaticUiUpdate = false
        }

        tvSiteModeStatusLabel.setText(
            if (state.isWhitelistOnlyMode) {
                R.string.web_sites_active_whitelist_label
            } else {
                R.string.web_sites_active_blocklist_label
            }
        )
        cardActiveWhitelistBadge.isVisible = state.isWhitelistOnlyMode
        btnSwitchToWhitelistMode.setText(
            if (state.isWhitelistOnlyMode) {
                R.string.web_sites_btn_back_to_blocklist
            } else {
                R.string.web_whitelist_switch_cta
            }
        )
        tvWhitelistSwitchHint.isVisible = !state.isWhitelistOnlyMode

        tvWebsitesSummary.text = if (state.isWhitelistOnlyMode) {
            getString(R.string.web_sites_summary_allowed_only, state.allowedUrls.size)
        } else {
            getString(R.string.web_sites_summary_blocked_only, state.blockedUrls.size)
        }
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
        backPressedCallback.isEnabled = dirty || state.isSaving
        renderHiddenBrowserSummaryCard(state)
        renderInstalledBrowsersSummaryCard(state)
        if (state.isRemote && state.guardianLockedTargets != lastRenderedGuardianLocks) {
            lastRenderedGuardianLocks = state.guardianLockedTargets
            lockDelegate.refreshAllAttachedPills()
        }
        listOf(
            layoutDnsSummaryRow, btnChangeDns, switchBlockExternalVpn, switchBlockIncognito,
            switchYouTubeRestricted, switchForceGoogleSearch, btnSwitchToWhitelistMode,
            btnManageWebsites, btnDisableFullSystemFromWarning, switchFullSystemFilter,
            switchBlockAds, switchLocalVpnFallback, btnResolveSecondaryProfile,
            btnManageInstalledBrowsers, includeHiddenBrowserSummary.root
        ).forEach { it.isEnabled = !state.isSaving }
    }

    private val installedBrowsersCardBinder by lazy {
        InstalledBrowsersSummaryCardBinder(
            context = this,
            scope = lifecycleScope,
            tvSummary = binding.tvInstalledBrowsersSummary,
            btnManage = binding.btnManageInstalledBrowsers,
            iconsCluster = binding.layoutBrowserIconsCluster,
            onManageClick = {
                val state = viewModel.uiState.value
                if (!state.isRemote && !ensureSelfControlAccess()) return@InstalledBrowsersSummaryCardBinder
                supportFragmentManager.showSafely(InstalledBrowsersBottomSheet.TAG) {
                    InstalledBrowsersBottomSheet.newInstance(
                        isRemote = state.isRemote,
                        config = state.unmanagedBrowserGuardConfig
                    )
                }
            }
        )
    }

    private fun renderInstalledBrowsersSummaryCard(state: WebFilterUiState) {
        installedBrowsersCardBinder.render(state)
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
                if (state.isRemote) {
                    launchHiddenBrowserSettings()
                } else {
                    lockDelegate.requestOpenHiddenBrowser {
                        launchHiddenBrowserSettings()
                    }
                }
            }
        )
    }

    private fun launchHiddenBrowserSettings() {
        val state = viewModel.uiState.value
        val intent = HiddenBrowserSummaryCardBinder.createLaunchIntent(
            context = this,
            isRemote = state.isRemote,
            wardId = state.wardId,
            policy = state.initialPolicy
        )
        hiddenBrowserLauncher.launch(intent)
    }

    private fun renderEngineBanner(state: WebFilterUiState) = with(binding) {
        if (!state.isRemote && state.isPreviewMode) {
            val bg = MaterialColors.getColor(
                root,
                com.google.android.material.R.attr.colorSurfaceContainerHigh
            )
            val stroke = MaterialColors.getColor(
                root,
                com.google.android.material.R.attr.colorOutlineVariant
            )
            val onSurface = MaterialColors.getColor(
                root,
                com.google.android.material.R.attr.colorOnSurface
            )
            val onSurfaceVariant = MaterialColors.getColor(
                root,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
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
            tvEngineStatusBadge.setTextColor(
                MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface)
            )
            return@with
        }

        val isLight = state.engineMode == EngineMode.LIGHT_PRIVATE_DNS
        val bg = MaterialColors.getColor(
            root,
            if (isLight) R.attr.colorSuccessContainer else R.attr.colorCautionContainer
        )
        val accent = MaterialColors.getColor(
            root,
            if (isLight) R.attr.colorSuccess else R.attr.colorCaution
        )
        val onContainer = MaterialColors.getColor(
            root,
            if (isLight) R.attr.colorOnSuccessContainer else R.attr.colorOnCautionContainer
        )
        cardEngineStatus.setCardBackgroundColor(bg)
        cardEngineStatus.strokeColor = accent
        ivEngineStatusIcon.setImageResource(if (isLight) R.drawable.ic_shield_dns else R.drawable.ic_shield_vpn)
        ivEngineStatusIcon.setColorFilter(accent)
        cardEngineStatusBadge.setCardBackgroundColor(accent)
        tvEngineStatusBadge.setText(if (isLight) R.string.web_engine_status_light_badge else R.string.web_engine_status_vpn_badge)
        tvEngineStatusBadge.setTextColor(
            MaterialColors.getColor(root, com.google.android.material.R.attr.colorSurface)
        )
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
                    tvRemoteFallbackTelemetry.setTextColor(
                        MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    )
                }
            }
        } else {
            tvEngineStatusTitle.setText(
                if (isLight) R.string.web_engine_status_light_title else R.string.web_engine_status_vpn_title
            )
            tvRemoteFallbackTelemetry.isVisible = false
        }
    }

    private fun handleEvent(event: WebFilterUiEvent) {
        when (event) {
            is WebFilterUiEvent.SaveSuccess -> {
                lockDelegate.clearAllDraftAuthorizations()
                val res = if (viewModel.uiState.value.isRemote) R.string.toast_guardian_policy_saved else R.string.toast_self_policy_saved
                Toast.makeText(applicationContext, getString(res), Toast.LENGTH_SHORT).show()
                val resultIntent = Intent().apply {
                    val updated = event.updatedPolicy
                    if (updated != null) {
                        RemotePolicyHandoffCache.writeToIntent(this, updated, EXTRA_UPDATED_POLICY_JSON)
                    } else if (event.policyJson.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS) {
                        putExtra(EXTRA_UPDATED_POLICY_JSON, event.policyJson)
                    }
                }
                setResult(Activity.RESULT_OK, resultIntent)
                backPressedCallback.isEnabled = false
                finish()
            }
            is WebFilterUiEvent.SaveFailed -> {
                val isOfflineFail = event.isRemote && (
                    !NetworkConnectivityMonitor.isOnlineNow(this) ||
                        PolicyRepository.getInstance(this).lastRemotePushFailureWasOffline
                    )
                val failRes = when {
                    isOfflineFail -> R.string.toast_remote_save_offline_draft_kept
                    event.isRemote -> R.string.toast_guardian_policy_save_failed
                    else -> R.string.toast_self_policy_save_failed
                }
                HisnFeedback.show(
                    binding.layoutRootWebFilterSettings,
                    failRes,
                    if (isOfflineFail) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR
                )
            }
            is WebFilterUiEvent.ValidationErrorDns -> showAlert(event.title ?: getString(R.string.dns_probe_dialog_failed_title), event.message)
            is WebFilterUiEvent.InvalidDnsHostFormat -> HisnFeedback.show(
                binding.layoutRootWebFilterSettings,
                R.string.error_invalid_dns_host,
                HisnFeedback.Severity.WARNING
            )
            is WebFilterUiEvent.CapabilityBlocked -> if (!viewModel.uiState.value.isRemote) showWebFilterSaveBlockedDialog(event.capability)
            is WebFilterUiEvent.EmptyWhitelistError -> HisnFeedback.show(
                binding.layoutRootWebFilterSettings,
                R.string.dialog_empty_whitelist_desc,
                HisnFeedback.Severity.WARNING
            )
            is WebFilterUiEvent.OpenAllowedRulesForStudyMode -> {
                supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
                    val s = viewModel.uiState.value
                    WebsiteRulesBottomSheet.newInstance(
                        blockedUrls = s.blockedUrls,
                        allowedUrls = s.allowedUrls,
                        initialTabIsAllowed = true,
                        isWhitelistMode = true,
                        isFullSystemFiltering = s.isFullSystemFiltering,
                        isRemote = s.isRemote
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
            HisnFeedback.show(binding.root, R.string.toast_open_settings_failed, HisnFeedback.Severity.ERROR)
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
                val (msgRes, severity) = when {
                    result.allSecondariesCleared -> R.string.msg_cloned_app_removed_success to HisnFeedback.Severity.SUCCESS
                    result.removedTarget -> R.string.msg_profile_removed_more_remaining to HisnFeedback.Severity.WARNING
                    else -> R.string.msg_cloned_app_remove_failed to HisnFeedback.Severity.ERROR
                }
                HisnFeedback.show(binding.root, msgRes, severity)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Timber.e(e, "Failed removing secondary profile userId=%d", profile.userId)
                if (!isFinishing && !isDestroyed) {
                    HisnFeedback.show(binding.root, R.string.msg_cloned_app_remove_failed, HisnFeedback.Severity.ERROR)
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
        private const val REQ_CONFIRM_SWITCH_WHITELIST = "req_wf_confirm_switch_whitelist"
        private const val TAG_CONFIRM_SWITCH_WHITELIST = "tag_wf_confirm_switch_whitelist"
        private const val REQ_ALERT = "req_wf_alert"
        private const val TAG_ALERT = "tag_wf_alert"
        private const val REQ_DATA_SAVER_GUARD = "req_web_filter_data_saver_guard"
        private const val TAG_DATA_SAVER_GUARD = "tag_web_filter_data_saver_guard"
        private const val REQ_UNLOCK_WEB_DNS = "req_wf_unlock_dns"
        private const val REQ_UNLOCK_WEB_SITE_MODE = "req_wf_unlock_site_mode"
        private const val REQ_UNLOCK_WEB_EXTERNAL_VPN = "req_wf_unlock_external_vpn"
        private const val REQ_UNLOCK_WEB_INCOGNITO = "req_wf_unlock_incognito"
        private const val REQ_UNLOCK_WEB_YOUTUBE = "req_wf_unlock_youtube"
        private const val REQ_UNLOCK_WEB_FORCE_GOOGLE = "req_wf_unlock_force_google"
        private const val REQ_UNLOCK_WEB_FULL_SYSTEM = "req_wf_unlock_full_system"
        private const val REQ_UNLOCK_WEB_BLOCK_ADS = "req_wf_unlock_block_ads"
        private const val REQ_UNLOCK_WEB_LOCAL_VPN_FALLBACK = "req_wf_unlock_local_vpn_fallback"
    }
}
