package com.drmohammed.antiporn.ui.control.web

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.network.DataSaverGuard
import com.drmohammed.antiporn.core.util.BatteryExemptionHelper
import com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge
import com.drmohammed.antiporn.curfew.WebFilterCapabilityResult
import com.drmohammed.antiporn.databinding.ActivityWebFilterSettingsBinding
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.SecondaryProfileResolutionDialogFragment
import com.drmohammed.antiporn.ui.common.showSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Handles VPN consent flows, data-saver/battery guards, secondary profile resolution,
 * and standard dialogs for [WebFilterSettingsActivity].
 */
internal class WebFilterCapabilityAndProfileHandler(
    private val activity: WebFilterSettingsActivity,
    private val binding: ActivityWebFilterSettingsBinding,
    private val viewModel: WebFilterViewModel,
    private val vpnConsentLauncher: ActivityResultLauncher<Intent>
) {
    enum class VpnConsentSource { FULL_SYSTEM, AD_BLOCKING, LOCAL_VPN_FALLBACK, EXTERNAL_VPN_ALLOW, DNS_HOST_LOCAL_VPN }

    private var pendingVpnConsentSource: VpnConsentSource? = null
    var pendingDnsHostForConsent: String? = null
    var pendingDnsValidatedForConsent: Boolean = false

    fun restoreState(savedInstanceState: Bundle?) {
        savedInstanceState ?: return
        if (savedInstanceState.containsKey(STATE_PENDING_VPN_CONSENT_SOURCE)) {
            pendingVpnConsentSource = VpnConsentSource.entries.getOrNull(
                savedInstanceState.getInt(STATE_PENDING_VPN_CONSENT_SOURCE, -1)
            )
        }
        pendingDnsHostForConsent = savedInstanceState.getString(STATE_PENDING_DNS_HOST)
        pendingDnsValidatedForConsent = savedInstanceState.getBoolean(STATE_PENDING_DNS_VALIDATED, false)
    }

    fun saveState(outState: Bundle) {
        pendingVpnConsentSource?.let { outState.putInt(STATE_PENDING_VPN_CONSENT_SOURCE, it.ordinal) }
        pendingDnsHostForConsent?.let {
            outState.putString(STATE_PENDING_DNS_HOST, it)
            outState.putBoolean(STATE_PENDING_DNS_VALIDATED, pendingDnsValidatedForConsent)
        }
    }

    fun onVpnConsentResult() {
        val source = pendingVpnConsentSource ?: VpnConsentSource.FULL_SYSTEM
        val pendingHost = pendingDnsHostForConsent
        val pendingValidated = pendingDnsValidatedForConsent
        pendingVpnConsentSource = null
        pendingDnsHostForConsent = null
        pendingDnsValidatedForConsent = false
        if (activity.isFinishing || activity.isDestroyed || viewModel.uiState.value.isRemote) return
        val granted = runCatching { VpnService.prepare(activity) == null }.getOrElse {
            Timber.w(it, "VpnService.prepare failed in consent result")
            false
        }
        when (source) {
            VpnConsentSource.FULL_SYSTEM -> {
                viewModel.setFullSystemFiltering(granted)
                if (granted) {
                    requestBatteryExemptionIfNeeded()
                    val updated = viewModel.uiState.value
                    if (updated.isWhitelistOnlyMode) {
                        showAlert(activity.getString(R.string.dialog_whitelist_full_system_warning_title), activity.getString(R.string.dialog_whitelist_full_system_warning_msg))
                    } else if (!updated.isBlockExternalVpn) {
                        showAlert(activity.getString(R.string.dialog_external_vpn_coexistence_title), activity.getString(R.string.dialog_external_vpn_coexistence_msg))
                    }
                }
            }
            VpnConsentSource.AD_BLOCKING -> {
                viewModel.setAdBlocking(granted)
                if (granted) requestBatteryExemptionIfNeeded()
            }
            VpnConsentSource.LOCAL_VPN_FALLBACK -> {
                viewModel.setLocalVpnFallbackEnabled(granted)
                if (granted) requestBatteryExemptionIfNeeded()
            }
            VpnConsentSource.EXTERNAL_VPN_ALLOW -> {
                if (granted) {
                    viewModel.setBlockExternalVpn(false)
                    if (viewModel.uiState.value.isFullSystemFiltering) {
                        showAlert(activity.getString(R.string.dialog_external_vpn_coexistence_title), activity.getString(R.string.dialog_external_vpn_coexistence_msg))
                    }
                } else {
                    viewModel.setBlockExternalVpn(true)
                }
            }
            VpnConsentSource.DNS_HOST_LOCAL_VPN -> {
                if (granted && !pendingHost.isNullOrBlank()) {
                    viewModel.updateDnsHost(pendingHost, pendingValidated)
                    requestBatteryExemptionIfNeeded()
                }
            }
        }
        if (!granted) {
            HisnFeedback.show(binding.layoutRootWebFilterSettings, R.string.vpn_permission_denied_msg, HisnFeedback.Severity.WARNING)
        }
    }

    fun isBlockedByDataSaverForLocalVpn(): Boolean {
        if (viewModel.uiState.value.isRemote) return false
        if (!DataSaverGuard.isAppBlockedByDataSaver(activity)) return false
        activity.supportFragmentManager.showSafely(TAG_DATA_SAVER_GUARD) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DATA_SAVER_GUARD,
                titleRes = R.string.dialog_data_saver_local_vpn_title,
                messageText = activity.getString(R.string.dialog_data_saver_local_vpn_msg),
                positiveRes = R.string.btn_fix_data_saver_now,
                negativeRes = R.string.btn_cancel
            )
        }
        return true
    }

    fun requestBatteryExemptionIfNeeded() {
        if (!viewModel.uiState.value.isRemote) BatteryExemptionHelper.requestExemptionIfNeeded(activity)
    }

    fun ensureVpnConsentOrPrompt(source: VpnConsentSource): Boolean {
        if (source != VpnConsentSource.EXTERNAL_VPN_ALLOW &&
            SafeDpmGateway.isDeviceOwner(activity) &&
            viewModel.uiState.value.isBlockExternalVpn
        ) return true
        if (pendingVpnConsentSource != null) return false
        val prepareIntent = runCatching { VpnService.prepare(activity) }.getOrElse {
            Timber.w(it, "VpnService.prepare failed")
            Toast.makeText(activity, R.string.vpn_permission_denied_msg, Toast.LENGTH_SHORT).show()
            return false
        }
        if (prepareIntent != null) {
            pendingVpnConsentSource = source
            runCatching { vpnConsentLauncher.launch(prepareIntent) }.onFailure {
                Timber.w(it, "Failed launching VPN consent activity")
                pendingVpnConsentSource = null
                Toast.makeText(activity, R.string.vpn_permission_denied_msg, Toast.LENGTH_SHORT).show()
            }
            return false
        }
        return true
    }

    fun showSaveBlockedDialog(capability: WebFilterCapabilityResult) {
        if (activity.isFinishing || activity.isDestroyed) return
        val message = when (capability) {
            is WebFilterCapabilityResult.BlockedDnsHostChange ->
                activity.getString(R.string.dialog_web_filter_save_blocked_dns_msg, capability.requestedHost, capability.lockedHost)
            is WebFilterCapabilityResult.BlockedLocalFilterByLockedDot ->
                activity.getString(R.string.dialog_web_filter_save_blocked_filter_msg, capability.lockedHost)
            is WebFilterCapabilityResult.BlockedHostilePrivateDns ->
                activity.getString(R.string.dialog_web_filter_save_blocked_hostile_msg, capability.hostileHost)
            is WebFilterCapabilityResult.Allowed -> return
        }
        activity.supportFragmentManager.showSafely(TAG_CAPABILITY_BLOCKED) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_CAPABILITY_BLOCKED,
                titleRes = R.string.dialog_web_filter_save_blocked_title,
                messageText = message,
                positiveRes = R.string.btn_resolve_secondary_profile_now,
                negativeRes = android.R.string.cancel
            )
        }
    }

    fun openSelectiveProfileResolution() {
        val appCtx = activity.applicationContext
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val secondaries = SecondaryProfileDetector.getSecondaryProfiles(appCtx)
                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    if (secondaries.isEmpty()) { openCloneSettingsFallback(); return@withContext }
                    activity.supportFragmentManager.showSafely(SecondaryProfileResolutionDialogFragment.TAG_SELECT) {
                        SecondaryProfileResolutionDialogFragment.newSelectionInstance(secondaries)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.e(e, "Failed loading secondary profiles from WebFilterSettingsActivity")
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) openCloneSettingsFallback()
                }
            }
        }
    }

    fun openCloneSettingsFallback() {
        runCatching { activity.startActivity(SecondaryProfileDetector.resolveCloneSettingsIntent(activity)) }
            .onFailure {
                Timber.w(it, "Failed opening clone settings fallback")
                HisnFeedback.show(binding.root, R.string.toast_open_settings_failed, HisnFeedback.Severity.ERROR)
            }
    }

    fun executeSingleProfileRemoval(profile: SecondaryProfileDetector.UnaffiliatedProfileInfo) {
        val appCtx = activity.applicationContext
        activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO + NonCancellable) {
                    val removal = SecondaryProfileDetector.removeSecondaryProfileAndAwait(appCtx, profile)
                    if (removal.allSecondariesCleared) CurfewVpnDnsBridge.updatePrivateDnsBlockedByUnaffiliatedUsers(appCtx, false)
                    if (removal.removedTarget) ProtectionEngine.applyAll(appCtx)
                    viewModel.refreshUnaffiliatedStatusAsync()
                    removal
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                val (msgRes, severity) = when {
                    result.allSecondariesCleared -> R.string.msg_cloned_app_removed_success to HisnFeedback.Severity.SUCCESS
                    result.removedTarget -> R.string.msg_profile_removed_more_remaining to HisnFeedback.Severity.WARNING
                    else -> R.string.msg_cloned_app_remove_failed to HisnFeedback.Severity.ERROR
                }
                HisnFeedback.show(binding.root, msgRes, severity)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.e(e, "Failed removing secondary profile userId=%d", profile.userId)
                if (!activity.isFinishing && !activity.isDestroyed) {
                    HisnFeedback.show(binding.root, R.string.msg_cloned_app_remove_failed, HisnFeedback.Severity.ERROR)
                }
            }
        }
    }

    fun showDiscardConfirmationDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.supportFragmentManager.showSafely(TAG_DISCARD_CHANGES) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_DISCARD_CHANGES,
                titleRes = R.string.dialog_unsaved_changes_title,
                messageRes = R.string.dialog_unsaved_changes_msg,
                positiveRes = R.string.btn_discard_changes,
                negativeRes = R.string.btn_keep_editing
            )
        }
    }

    fun showAlert(title: String, message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.supportFragmentManager.showSafely(TAG_ALERT) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_ALERT,
                titleText = title,
                messageText = message,
                positiveRes = android.R.string.ok
            )
        }
    }

    companion object {
        const val REQ_CAPABILITY_BLOCKED = "req_wf_capability_blocked"
        private const val TAG_CAPABILITY_BLOCKED = "tag_wf_capability_blocked"
        const val REQ_DISCARD_CHANGES = "req_wf_discard_changes"
        private const val TAG_DISCARD_CHANGES = "tag_wf_discard_changes"
        const val REQ_DATA_SAVER_GUARD = "req_web_filter_data_saver_guard"
        private const val TAG_DATA_SAVER_GUARD = "tag_web_filter_data_saver_guard"
        private const val REQ_ALERT = "req_wf_alert"
        private const val TAG_ALERT = "tag_wf_alert"
        private const val STATE_PENDING_VPN_CONSENT_SOURCE = "state_pending_vpn_consent_source"
        private const val STATE_PENDING_DNS_HOST = "state_pending_dns_host"
        private const val STATE_PENDING_DNS_VALIDATED = "state_pending_dns_validated"
    }
}
