package com.drmohammed.antiporn.ui.home

import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.network.AppConnectivityProbe
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor.NetworkHealthIssue
import com.drmohammed.antiporn.core.network.OemNetworkSettingsRouter
import com.drmohammed.antiporn.core.network.dns.WifiRecoveryNotice
import com.drmohammed.antiporn.databinding.HomeWifiNoticeBinding
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Renders the unified network-health recovery banner (`home_wifi_notice`) and
 * handles OEM settings routing, manual guidance sheets, and post-OTA restart prompts.
 */
internal class HomeNetworkHealthRenderer(
    private val fragment: Fragment,
    private val card: HomeWifiNoticeBinding,
    private val isBindingAlive: () -> Boolean,
    private val onAfterRender: () -> Unit
) {

    private var lastHasUnifiedNotice: Boolean = false

    fun render(
        health: AppNetworkHealthMonitor.NetworkHealthSnapshot,
        incident: WifiRecoveryNotice.Incident?
    ) {
        if (!fragment.isAdded || !isBindingAlive()) return
        val issue = health.activeIssue ?: when (incident?.issue) {
            WifiRecoveryNotice.Issue.DATA_SAVER -> NetworkHealthIssue.DATA_SAVER_BLOCKED
            WifiRecoveryNotice.Issue.RESTRICTED -> NetworkHealthIssue.OEM_FIREWALL_BLOCKED
            WifiRecoveryNotice.Issue.UNCERTAIN -> NetworkHealthIssue.DNS_UNCERTAIN
            null -> null
        }

        card.root.isVisible = issue != null

        if (issue != null) {
            card.settingsButton.isEnabled = true
            val transport = health.transport ?: incident?.transport
            val cellular = transport == "CELLULAR"
            val isXiaomi = OemNetworkSettingsRouter.isXiaomiOrHyperOs()

            when (issue) {
                NetworkHealthIssue.POST_UPDATE_UID_LOCKOUT -> {
                    card.message.setText(R.string.network_health_post_update_restart)
                    card.settingsButton.isVisible = true
                    card.settingsButton.setText(R.string.btn_restart_phone_now)
                    card.settingsButton.setOnClickListener { showPostUpdateRestartConfirmation() }
                    card.retryButton.isVisible = true
                    card.retryButton.setText(R.string.network_health_check_again)
                }
                NetworkHealthIssue.EXTERNAL_VPN_CONFLICT -> {
                    card.message.setText(R.string.network_health_external_vpn)
                    card.settingsButton.isVisible = true
                    card.settingsButton.setText(R.string.btn_open_vpn_settings)
                    card.settingsButton.setOnClickListener { button ->
                        OemNetworkSettingsRouter.openVpnSettings(button.context)
                    }
                    card.retryButton.isVisible = true
                    card.retryButton.setText(R.string.network_health_check_again)
                }
                NetworkHealthIssue.DATA_SAVER_BLOCKED -> {
                    val messageRes = when {
                        isXiaomi -> R.string.network_health_data_saver_xiaomi
                        cellular -> R.string.cellular_recovery_data_saver
                        transport == "WIFI" -> R.string.wifi_recovery_data_saver
                        else -> R.string.network_health_data_saver_generic
                    }
                    card.message.setText(messageRes)
                    card.settingsButton.isVisible = true
                    card.settingsButton.setText(R.string.btn_network_fix_now)
                    card.settingsButton.setOnClickListener { button ->
                        if (isXiaomi) {
                            NetworkManualGuidanceHelper.show(
                                fragment = fragment,
                                isXiaomi = true,
                                useDataSaverRouter = true
                            )
                        } else {
                            val opened = OemNetworkSettingsRouter.openDataSaverOrAppSettings(button.context)
                            if (!opened) {
                                NetworkManualGuidanceHelper.show(
                                    fragment = fragment,
                                    isXiaomi = false,
                                    useDataSaverRouter = true
                                )
                            }
                        }
                    }
                    card.retryButton.isVisible = true
                    card.retryButton.setText(R.string.network_health_check_again)
                }
                NetworkHealthIssue.OEM_FIREWALL_BLOCKED -> {
                    val messageRes = when {
                        cellular -> R.string.cellular_recovery_restricted
                        isXiaomi -> R.string.network_health_oem_firewall_xiaomi
                        else -> R.string.wifi_recovery_restricted
                    }
                    card.message.setText(messageRes)
                    card.settingsButton.isVisible = true
                    card.settingsButton.setText(R.string.btn_network_fix_now)
                    card.settingsButton.setOnClickListener {
                        NetworkManualGuidanceHelper.show(
                            fragment = fragment,
                            isXiaomi = isXiaomi,
                            useDataSaverRouter = false
                        )
                    }
                    card.retryButton.isVisible = true
                    card.retryButton.setText(R.string.network_health_check_again)
                }
                NetworkHealthIssue.DNS_UNCERTAIN -> {
                    card.message.setText(
                        if (cellular) R.string.cellular_recovery_uncertain else R.string.wifi_recovery_uncertain
                    )
                    card.settingsButton.isVisible = false
                    card.settingsButton.setOnClickListener(null)
                    card.retryButton.isVisible = true
                    card.retryButton.setText(R.string.wifi_recovery_retry)
                }
            }

            card.retryButton.setOnClickListener { button ->
                button.isEnabled = false
                val app = button.context.applicationContext
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            if (incident != null) {
                                WifiRecoveryNotice.retry(app, incident)
                            }
                            AppConnectivityProbe.probeAndUpdateHealth(app)
                            AppNetworkHealthMonitor.evaluate(app)
                        }
                        delay(2_000)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Network retry failed")
                    } finally {
                        if (isBindingAlive()) {
                            button.isEnabled = true
                        }
                    }
                }
            }
        } else {
            card.settingsButton.setOnClickListener(null)
            card.retryButton.setOnClickListener(null)
        }

        val hasUnifiedNotice = issue != null || WifiRecoveryNotice.state.value != null
        if (lastHasUnifiedNotice != hasUnifiedNotice) {
            lastHasUnifiedNotice = hasUnifiedNotice
            onAfterRender()
        }
    }

    private fun showPostUpdateRestartConfirmation() {
        if (!fragment.isAdded || !isBindingAlive()) return
        val ctx = fragment.context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_post_update_restart_title)
            .setMessage(R.string.dialog_post_update_restart_message)
            .setPositiveButton(R.string.btn_restart_phone_now) { _, _ ->
                executeDeviceRestart()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun executeDeviceRestart() {
        if (!fragment.isAdded || !isBindingAlive()) return
        val appCtx = fragment.context?.applicationContext ?: return
        card.settingsButton.isEnabled = false
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    SafeDpmGateway.rebootDeviceBlocking(appCtx)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Device reboot failed")
                SafeDpmGateway.RebootOutcome.FAILED
            } finally {
                if (isBindingAlive()) {
                    card.settingsButton.isEnabled = true
                }
            }
            if (!fragment.isAdded || !isBindingAlive()) return@launch
            when (outcome) {
                SafeDpmGateway.RebootOutcome.INITIATED -> Unit
                SafeDpmGateway.RebootOutcome.CALL_IN_PROGRESS -> {
                    Toast.makeText(appCtx, R.string.toast_restart_call_in_progress, Toast.LENGTH_LONG).show()
                }
                SafeDpmGateway.RebootOutcome.NOT_DEVICE_OWNER,
                SafeDpmGateway.RebootOutcome.FAILED -> {
                    val ctx = fragment.context ?: return@launch
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.dialog_manual_restart_title)
                        .setMessage(R.string.dialog_manual_restart_message)
                        .setPositiveButton(R.string.btn_feature_guide_got_it, null)
                        .show()
                }
            }
        }
    }

    private companion object {
        const val TAG = "HomeNetworkHealthRenderer"
    }
}
