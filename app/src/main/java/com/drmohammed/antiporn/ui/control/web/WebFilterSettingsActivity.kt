package com.drmohammed.antiporn.ui.control.web

import android.app.Activity
import android.content.Intent
import android.os.Bundle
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
import com.drmohammed.antiporn.browserguard.model.UnmanagedBrowserGuardConfig
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.DataSaverGuard
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserSummaryCardBinder
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.SecondaryProfileResolutionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.LocalAccessResult
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlGuard
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.LockStatusBannerBinder
import com.drmohammed.antiporn.ui.control.web.WebFilterCapabilityAndProfileHandler.VpnConsentSource
import kotlinx.coroutines.launch
import org.json.JSONObject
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
    private lateinit var renderer: WebFilterSettingsRenderer
    private lateinit var capabilityHandler: WebFilterCapabilityAndProfileHandler
    private lateinit var listenersBinder: WebFilterSettingsListenersBinder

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

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (::capabilityHandler.isInitialized) capabilityHandler.onVpnConsentResult()
    }

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val state = viewModel.uiState.value
            if (state.isSaving) return
            if (state.hasUnsavedChanges()) capabilityHandler.showDiscardConfirmationDialog() else finish()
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
            finish(); return
        }
        val initialPolicy = resolveInitialPolicy(isRemote, wardId) ?: return
        val newlyInitialized = viewModel.initialize(isRemote, wardId, initialPolicy)
        lockDelegate = WebFilterOptionLockDelegate(this, lockStore, selfControlGuard, policyRepository, isRemote, viewModel)
        capabilityHandler = WebFilterCapabilityAndProfileHandler(this, binding, viewModel, vpnConsentLauncher)
        renderer = WebFilterSettingsRenderer(
            activity = this,
            binding = binding,
            viewModel = viewModel,
            policyRepository = policyRepository,
            lockDelegate = lockDelegate,
            ensureSelfControlAccess = ::ensureSelfControlAccess,
            onLaunchHiddenBrowser = ::launchHiddenBrowserSettings,
            onBackEnabledChanged = { enabled -> backPressedCallback.isEnabled = enabled }
        )
        listenersBinder = WebFilterSettingsListenersBinder(this, binding, viewModel, lockDelegate, renderer, capabilityHandler)

        lockDelegate.startObservingAndReattach(
            savedInstanceState = savedInstanceState,
            onSaveAllowed = { viewModel.saveChanges() },
            onSaveExitRequested = {
                backPressedCallback.isEnabled = false
                finish()
            },
            onOpenHiddenBrowserGranted = ::launchHiddenBrowserSettings
        )
        if (!isRemote) {
            LockStatusBannerBinder(this, binding.bannerLockStatus, lockStore, this).bind(
                listOf(
                    LockTargetIds.PAGE_WEB_FILTER, LockTargetIds.WEB_DNS, LockTargetIds.WEB_SITE_MODE,
                    LockTargetIds.WEB_SITE_RULES, LockTargetIds.WEB_EXTERNAL_VPN, LockTargetIds.WEB_INCOGNITO,
                    LockTargetIds.WEB_YOUTUBE_RESTRICTED, LockTargetIds.WEB_FORCE_GOOGLE, LockTargetIds.WEB_FULL_SYSTEM,
                    LockTargetIds.WEB_BLOCK_ADS, LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
                    LockTargetIds.APP_NEW_INSTALLS, LockTargetIds.PAGE_HIDDEN_BROWSER
                )
            )
        }
        capabilityHandler.restoreState(savedInstanceState)
        if (savedInstanceState != null && newlyInitialized) viewModel.restoreFromSavedState(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
        lockDelegate.bindOptionLocks(binding)
        setupFragmentResultListeners()
        listenersBinder.setupListeners()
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
        if (::capabilityHandler.isInitialized) capabilityHandler.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!viewModel.uiState.value.isRemote) {
            if (!ensureSelfControlAccess()) { finish(); return }
            viewModel.refreshUnaffiliatedStatusAsync()
        }
        if (::lockDelegate.isInitialized) lockDelegate.refreshAllAttachedPills()
        if (::renderer.isInitialized) {
            renderer.installedBrowsersCardBinder.refreshAsync(viewModel.uiState.value)
            renderer.renderHiddenBrowserSummaryCard(viewModel.uiState.value)
            renderer.renderInstalledBrowsersSummaryCard(viewModel.uiState.value)
        }
    }

    private fun ensureSelfControlAccess(): Boolean {
        val result = SelfControlAccessGateRegistry.checkLocalSectionAccess(this, SelfControlSection.WEB_FILTER)
        if (result != LocalAccessResult.ALLOWED) {
            SelfControlAccessGateRegistry.showLocalAccessDeniedToast(this, result)
            return false
        }
        return true
    }

    private fun launchHiddenBrowserSettings() {
        val state = viewModel.uiState.value
        hiddenBrowserLauncher.launch(
            HiddenBrowserSummaryCardBinder.createLaunchIntent(this, state.isRemote, state.wardId, state.initialPolicy)
        )
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(DnsPickerBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val host = bundle.getString(DnsPickerBottomSheet.RESULT_DNS_HOST) ?: return@setFragmentResultListener
            val validated = bundle.getBoolean(DnsPickerBottomSheet.RESULT_VALIDATED, false)
            val state = viewModel.uiState.value
            if (!state.isRemote) {
                val cleanInitialDns = state.initialPolicy.dnsHost.trim().ifBlank { DevicePolicyBundle.CLOUDFLARE_FAMILY_DNS_HOST }
                val cleanHost = host.trim()
                val wasUnlocked = lockDelegate.dnsPickerUnlockedOnce
                lockDelegate.dnsPickerUnlockedOnce = false
                if (cleanHost.equals(cleanInitialDns, ignoreCase = true)) lockDelegate.authorizedDnsHost = null
                else if (wasUnlocked) lockDelegate.authorizedDnsHost = cleanHost.lowercase(Locale.ROOT)
            }
            val willNeedLocalVpn = CurfewVpnStateCoordinator.requiresLocalVpnForAdBlocking(state.isAdBlocking, host, state.isFullSystemFiltering)
            if (!state.isRemote && !state.needsLocalVpnForAdBlocking && willNeedLocalVpn) {
                if (capabilityHandler.isBlockedByDataSaverForLocalVpn()) return@setFragmentResultListener
                capabilityHandler.pendingDnsHostForConsent = host
                capabilityHandler.pendingDnsValidatedForConsent = validated
                if (!capabilityHandler.ensureVpnConsentOrPrompt(VpnConsentSource.DNS_HOST_LOCAL_VPN)) return@setFragmentResultListener
                capabilityHandler.pendingDnsHostForConsent = null
                capabilityHandler.pendingDnsValidatedForConsent = false
                capabilityHandler.requestBatteryExemptionIfNeeded()
            }
            viewModel.updateDnsHost(host, validated)
        }
        supportFragmentManager.setFragmentResultListener(WebsiteRulesBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val blocked = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_BLOCKED_URLS)?.toSet() ?: emptySet()
            val allowed = bundle.getStringArrayList(WebsiteRulesBottomSheet.RESULT_ALLOWED_URLS)?.toSet() ?: emptySet()
            if (bundle.getBoolean(WebsiteRulesBottomSheet.RESULT_WEAKENING_AUTHORIZED, false) && !viewModel.uiState.value.isRemote) {
                lockDelegate.authorizedSiteRulesSnapshot = blocked to allowed
            }
            viewModel.updateWebsiteRules(blocked, allowed)
        }
        supportFragmentManager.setFragmentResultListener(InstalledBrowsersBottomSheet.REQUEST_KEY, this) { _, bundle ->
            val json = bundle.getString(InstalledBrowsersBottomSheet.RESULT_CONFIG_JSON) ?: return@setFragmentResultListener
            runCatching { UnmanagedBrowserGuardConfig.fromJson(JSONObject(json)) }
                .onFailure { Timber.tag("WebFilterSettings").w(it, "Failed parsing UnmanagedBrowserGuardConfig result") }
                .getOrNull()?.let(viewModel::updateUnmanagedBrowserGuardConfig)
        }
        supportFragmentManager.setFragmentResultListener(SecondaryProfileResolutionDialogFragment.REQUEST_KEY, this) { _, bundle ->
            when (bundle.getString(SecondaryProfileResolutionDialogFragment.RESULT_ACTION)) {
                SecondaryProfileResolutionDialogFragment.ACTION_OPEN_SETTINGS -> capabilityHandler.openCloneSettingsFallback()
                SecondaryProfileResolutionDialogFragment.ACTION_CONFIRM_REMOVE ->
                    SecondaryProfileResolutionDialogFragment.extractConfirmedProfile(bundle)?.let(capabilityHandler::executeSingleProfileRemoval)
            }
        }
        supportFragmentManager.setFragmentResultListener(WebFilterCapabilityAndProfileHandler.REQ_CAPABILITY_BLOCKED, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                capabilityHandler.openSelectiveProfileResolution()
            }
        }
        supportFragmentManager.setFragmentResultListener(WebFilterCapabilityAndProfileHandler.REQ_DISCARD_CHANGES, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                backPressedCallback.isEnabled = false; finish()
            }
        }
        supportFragmentManager.setFragmentResultListener(WebFilterSettingsListenersBinder.REQ_CONFIRM_SWITCH_WHITELIST, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                lockDelegate.authorizedInDraft.remove(LockTargetIds.WEB_SITE_MODE)
                viewModel.setWhitelistOnlyMode(true, promptIfEmpty = true)
            }
        }
        supportFragmentManager.setFragmentResultListener(WebFilterCapabilityAndProfileHandler.REQ_DATA_SAVER_GUARD, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                DataSaverGuard.openUnrestrictedDataSettings(this)
            }
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(renderer::renderState) }
                launch { viewModel.events.collect(::handleEvent) }
                if (!viewModel.uiState.value.isRemote) {
                    launch {
                        policyRepository.currentPolicyFlow.collect { policy ->
                            renderer.latestLocalHiddenBrowserConfig = policy.hiddenBrowserShieldConfig.normalized()
                            viewModel.syncRemoteHiddenBrowserPolicy(policy)
                            renderer.renderHiddenBrowserSummaryCard(viewModel.uiState.value)
                            renderer.renderInstalledBrowsersSummaryCard(viewModel.uiState.value)
                        }
                    }
                }
            }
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
                    if (updated != null) RemotePolicyHandoffCache.writeToIntent(this, updated, EXTRA_UPDATED_POLICY_JSON)
                    else if (event.policyJson.length <= RemotePolicyHandoffCache.SAFE_INLINE_JSON_MAX_CHARS) putExtra(EXTRA_UPDATED_POLICY_JSON, event.policyJson)
                }
                setResult(Activity.RESULT_OK, resultIntent)
                backPressedCallback.isEnabled = false
                finish()
            }
            is WebFilterUiEvent.SaveFailed -> {
                val isOffline = event.isRemote && (!NetworkConnectivityMonitor.isOnlineNow(this) || PolicyRepository.getInstance(this).lastRemotePushFailureWasOffline)
                val failRes = when {
                    isOffline -> R.string.toast_remote_save_offline_draft_kept
                    event.isRemote -> R.string.toast_guardian_policy_save_failed
                    else -> R.string.toast_self_policy_save_failed
                }
                HisnFeedback.show(binding.layoutRootWebFilterSettings, failRes, if (isOffline) HisnFeedback.Severity.WARNING else HisnFeedback.Severity.ERROR)
            }
            is WebFilterUiEvent.ValidationErrorDns -> capabilityHandler.showAlert(event.title ?: getString(R.string.dns_probe_dialog_failed_title), event.message)
            is WebFilterUiEvent.InvalidDnsHostFormat -> HisnFeedback.show(binding.layoutRootWebFilterSettings, R.string.error_invalid_dns_host, HisnFeedback.Severity.WARNING)
            is WebFilterUiEvent.CapabilityBlocked -> if (!viewModel.uiState.value.isRemote) capabilityHandler.showSaveBlockedDialog(event.capability)
            is WebFilterUiEvent.EmptyWhitelistError -> HisnFeedback.show(binding.layoutRootWebFilterSettings, R.string.dialog_empty_whitelist_desc, HisnFeedback.Severity.WARNING)
            is WebFilterUiEvent.OpenAllowedRulesForStudyMode -> supportFragmentManager.showSafely(WebsiteRulesBottomSheet.TAG) {
                val s = viewModel.uiState.value
                WebsiteRulesBottomSheet.newInstance(
                    blockedUrls = s.blockedUrls, allowedUrls = s.allowedUrls, initialTabIsAllowed = true,
                    isWhitelistMode = true, isRemote = s.isRemote
                )
            }
        }
    }

    companion object {
        const val EXTRA_IS_REMOTE = "extra_is_remote"
        const val EXTRA_WARD_ID = "extra_ward_id"
        const val EXTRA_POLICY_JSON = "extra_policy_json"
        const val EXTRA_UPDATED_POLICY_JSON = "extra_updated_policy_json"
    }
}
