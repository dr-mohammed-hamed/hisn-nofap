package com.drmohammed.antiporn.provisioning.ui

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator
import com.drmohammed.antiporn.databinding.ActivitySilentActivationUpgradeBinding
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningWifiWatcher
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Self-service screen allowing users to grant silent activation permissions
 * via Wireless Debugging in two simple steps without touching Device Owner state.
 */
class SilentActivationUpgradeActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySilentActivationUpgradeBinding
    private val viewModel: SilentActivationUpgradeViewModel by viewModel()

    private var allowDirectEnable: Boolean = false
    private var hasFinishedWithResult: Boolean = false
    private var isReceiverRegistered: Boolean = false
    private var hasNotifPermissionRequested: Boolean = false
    private var permissionMonitorObserver: ContentObserver? = null

    private val wifiWatcher by lazy {
        ProvisioningWifiWatcher(this) { isConnected ->
            if (isFinishing || isDestroyed) return@ProvisioningWifiWatcher
            viewModel.updateWifiConnected(isConnected)
            if (isConnected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                !viewModel.uiState.value.isCompleted
            ) {
                startPairingServiceIfReady()
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isFinishing || isDestroyed) return@registerForActivityResult
        if (isGranted && viewModel.uiState.value.isWifiConnected && !viewModel.uiState.value.isCompleted) {
            startPairingServiceIfReady()
        }
    }

    private val silentUpgradeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isFinishing || isDestroyed || intent == null) return
            when (intent.action) {
                AdbPairingNotificationService.ACTION_PORTS_DISCOVERED -> {
                    val pairingPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, 0)
                    val connectPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, 0)
                    viewModel.updateDiscoveredPorts(pairingPort, connectPort)
                }
                PairingCodeReceiver.ACTION_PROVISIONING_RESULT -> {
                    if (WirelessAdbFlowMode.fromIntent(intent) != WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
                        return
                    }
                    val connectPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, 0)
                    if (connectPort > 0) {
                        viewModel.updateDiscoveredPorts(
                            viewModel.uiState.value.pairingPort,
                            connectPort
                        )
                    }
                    val success = intent.getBooleanExtra(PairingCodeReceiver.EXTRA_SUCCESS, false)
                    val oemType = intent.getStringExtra(PairingCodeReceiver.EXTRA_OEM_PERMISSION_TYPE)
                        ?.let { raw -> runCatching { OemPermissionType.valueOf(raw) }.getOrNull() }
                    val errorMsg = intent.getStringExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE)
                    viewModel.onExternalResult(success, oemType, errorMsg)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySilentActivationUpgradeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        allowDirectEnable = savedInstanceState?.getBoolean(KEY_ALLOW_DIRECT_ENABLE)
            ?: WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, defaultValue = false)

        applyWindowInsets()
        setupListeners()
        setupSplitScreenResultListener()
        observeViewModel()

        viewModel.updateSplitScreen(isInMultiWindowMode)
        viewModel.refreshEnvironmentState(this)
        if (savedInstanceState == null) {
            handleOutcomeIntentExtras(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_ALLOW_DIRECT_ENABLE, allowDirectEnable)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE)) {
            allowDirectEnable = WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, allowDirectEnable)
        }
        handleOutcomeIntentExtras(intent)
    }

    override fun onStart() {
        super.onStart()
        registerSilentUpgradeReceiver()
        registerPermissionMonitorObserver()
        wifiWatcher.startWatching()
    }

    override fun onResume() {
        super.onResume()
        viewModel.updateSplitScreen(isInMultiWindowMode)
        viewModel.refreshEnvironmentState(this)
        viewModel.updateDiscoveredPorts(
            AdbPairingNotificationService.capturedPairingPort,
            AdbPairingNotificationService.capturedConnectPort
        )
        val wifiConnected = wifiWatcher.isWifiConnectedAndValidated()
        viewModel.updateWifiConnected(wifiConnected)

        if (!viewModel.uiState.value.isPromoting && !DeviceOwnerPromoter.isPromotionActive) {
            lifecycleScope.launch {
                val alreadyGranted = withContext(Dispatchers.IO) {
                    AccessibilitySelfActivator.canWriteSecureSettings(applicationContext)
                }
                if (isFinishing || isDestroyed) return@launch
                if (alreadyGranted) {
                    completeSuccessfully()
                    return@launch
                }
                reconcilePendingStickyOemOutcome()
                if (wifiConnected && !viewModel.uiState.value.isCompleted) {
                    requestNotificationPermissionIfNeeded()
                    startPairingServiceIfReady()
                }
            }
        } else if (wifiConnected && !viewModel.uiState.value.isCompleted) {
            requestNotificationPermissionIfNeeded()
            startPairingServiceIfReady()
        }
    }

    private fun reconcilePendingStickyOemOutcome() {
        val pending = AdbPairingNotificationService.pendingStickyOutcome
        if (pending is AdbPairingNotificationService.StickyOutcomePayload.OemPermission &&
            pending.flowMode == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE &&
            !viewModel.uiState.value.isPromoting &&
            !DeviceOwnerPromoter.isPromotionActive
        ) {
            if (pending.connectPort > 0) {
                viewModel.updateDiscoveredPorts(viewModel.uiState.value.pairingPort, pending.connectPort)
            }
            runCatching { OemPermissionType.valueOf(pending.oemTypeName) }.getOrNull()?.let { oemType ->
                viewModel.onExternalResult(success = false, oemType = oemType, errorMsg = null)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        wifiWatcher.stopWatching()
        unregisterPermissionMonitorObserver()
        unregisterSilentUpgradeReceiver()
    }

    override fun onDestroy() {
        val promoting = viewModel.uiState.value.isPromoting || DeviceOwnerPromoter.isPromotionActive
        if (!isChangingConfigurations && !promoting && !hasFinishedWithResult) {
            AdbPairingNotificationService.stop(this)
        }
        super.onDestroy()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        viewModel.updateSplitScreen(isInMultiWindowMode)
        if (isInMultiWindowMode) {
            SplitScreenGuideDialogHelper.dismissIfShowing(this)
        }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSilentUpgrade) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = systemBars.left,
                top = systemBars.top,
                right = systemBars.right
            )
            binding.scrollSilentUpgrade.updatePadding(
                bottom = maxOf(systemBars.bottom, ime.bottom)
            )
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarSilentUpgrade.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        binding.btnConnectWifi.setOnClickListener { openWifiSettings() }

        binding.btnOpenDevOrAbout.setOnClickListener {
            if (viewModel.uiState.value.isDeveloperOptionsEnabled) {
                OemDeveloperSettingNavigator.openWirelessDebuggingHighlighted(this)
            } else {
                launchAboutPhoneSettings()
            }
        }

        binding.btnJumpToPermissionMonitor.setOnClickListener {
            OemDeveloperSettingNavigator.openPermissionMonitorSetting(
                this,
                viewModel.uiState.value.oemPreFlight.oemType
            )
        }

        binding.btnSplitScreen.setOnClickListener {
            if (isInMultiWindowMode) {
                OemDeveloperSettingNavigator.openWirelessDebuggingHighlighted(this)
            } else {
                SplitScreenGuideDialogHelper.show(this)
            }
        }

        binding.btnFastPathActivate.setOnClickListener {
            viewModel.clearError()
            viewModel.retryWithExistingPairing(this, allowDirectEnable)
        }

        binding.btnToggleManualPorts.setOnClickListener {
            viewModel.toggleManualPortsExpanded()
        }

        binding.etPairingCode.doAfterTextChanged {
            viewModel.clearError()
            updateSubmitButtonState(viewModel.uiState.value)
        }

        binding.etManualPairingPort.doAfterTextChanged { syncManualPortsFromInputs() }
        binding.etManualConnectPort.doAfterTextChanged { syncManualPortsFromInputs() }

        binding.btnSubmitPairing.setOnClickListener {
            val code = binding.etPairingCode.text?.toString().orEmpty()
            viewModel.submitPairingCode(this, code, allowDirectEnable)
        }

        binding.btnOemOpenDevOptions.setOnClickListener {
            OemDeveloperSettingNavigator.openPermissionMonitorSetting(
                this,
                viewModel.uiState.value.oemGuidance
            )
        }

        binding.btnOemRetryNow.setOnClickListener {
            AdbPairingNotificationService.clearStickyOutcome(this, suppressReprompt = true)
            viewModel.clearOemGuidance()
            viewModel.retryWithExistingPairing(this, allowDirectEnable)
        }
    }

    private fun setupSplitScreenResultListener() {
        supportFragmentManager.setFragmentResultListener(
            SplitScreenGuideDialogHelper.REQ_SPLIT_SCREEN_GUIDE,
            this
        ) { _, bundle ->
            val action = bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION)
            if (action == FeatureGuideBottomSheet.ACTION_SECONDARY) {
                if (viewModel.uiState.value.isDeveloperOptionsEnabled) {
                    OemDeveloperSettingNavigator.openWirelessDebuggingHighlighted(this)
                } else {
                    launchAboutPhoneSettings()
                }
            }
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (isFinishing || isDestroyed) return@collect
                        renderState(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        if (isFinishing || isDestroyed) return@collect
                        when (event) {
                            is SilentUpgradeEvent.Completed -> completeSuccessfully()
                            is SilentUpgradeEvent.ShowError -> {
                                Toast.makeText(
                                    this@SilentActivationUpgradeActivity,
                                    event.message,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: SilentUpgradeUiState) {
        binding.progressPromoting.isVisible = state.isPromoting
        binding.cardWifiWarning.isVisible = !state.isWifiConnected

        val errorMsg = state.errorMessage
        binding.cardErrorBanner.isVisible = !errorMsg.isNullOrBlank()
        if (!errorMsg.isNullOrBlank()) {
            binding.tvErrorBanner.text = errorMsg
        }

        renderOemPreStepCard(state)
        renderStep1Card(state)
        renderOemGuidanceCard(state)
        renderStep2Card(state)
    }

    private fun renderOemPreStepCard(state: SilentUpgradeUiState) {
        val preFlight = state.oemPreFlight
        val showPreStep = state.isDeveloperOptionsEnabled &&
            preFlight.status != OemPreFlightStatus.NOT_APPLICABLE
        binding.cardOemPreStep.isVisible = showPreStep
        if (!showPreStep) return

        val isReady = preFlight.status == OemPreFlightStatus.READY
        val isXiaomi = preFlight.oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS
        binding.layoutOemPreStepAction.isVisible = !isReady
        binding.layoutOemPreStepReady.isVisible = isReady

        val bgColorAttr = if (isReady) R.attr.colorSuccessContainer else R.attr.colorCautionContainer
        binding.cardOemPreStep.setCardBackgroundColor(
            MaterialColors.getColor(binding.cardOemPreStep, bgColorAttr)
        )

        if (isReady) {
            binding.tvOemPreStepReady.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_ready
                else R.string.silent_upgrade_prestep_realme_ready
            )
        } else {
            binding.tvOemPreStepTitle.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_title
                else R.string.silent_upgrade_prestep_realme_title
            )
            binding.tvOemPreStepDesc.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_desc
                else R.string.silent_upgrade_prestep_realme_desc
            )
            binding.btnJumpToPermissionMonitor.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_btn
                else R.string.silent_upgrade_prestep_realme_btn
            )
        }
    }

    private fun renderStep1Card(state: SilentUpgradeUiState) {
        binding.tvStep1Desc.setText(
            when {
                !state.isDeveloperOptionsEnabled -> R.string.silent_upgrade_step1_desc_dev_off
                state.isWirelessDebuggingEnabled -> R.string.silent_upgrade_step1_desc_wireless_on
                else -> R.string.silent_upgrade_step1_desc_dev_on
            }
        )
        binding.btnOpenDevOrAbout.setText(
            if (state.isDeveloperOptionsEnabled) {
                R.string.silent_upgrade_btn_open_dev_options
            } else {
                R.string.silent_upgrade_btn_about_phone
            }
        )
        val preStepActive = state.isDeveloperOptionsEnabled &&
            state.oemPreFlight.status != OemPreFlightStatus.NOT_APPLICABLE
        when {
            preStepActive -> binding.tvStep1OemHint.isVisible = false
            OemProvisioningHelper.isXiaomi() -> {
                binding.tvStep1OemHint.isVisible = true
                binding.tvStep1OemHint.setText(R.string.silent_upgrade_oem_hint_xiaomi)
            }
            OemProvisioningHelper.isRealmeOrOppo() -> {
                binding.tvStep1OemHint.isVisible = true
                binding.tvStep1OemHint.setText(R.string.silent_upgrade_oem_hint_realme)
            }
            else -> binding.tvStep1OemHint.isVisible = false
        }
        binding.btnSplitScreen.isVisible = !state.isInSplitScreen
    }

    private fun renderOemGuidanceCard(state: SilentUpgradeUiState) {
        val oemType = state.oemGuidance
        if (oemType == null) {
            binding.cardOemPermission.isVisible = false
            return
        }
        binding.cardOemPermission.isVisible = true
        binding.tvOemPermissionDesc.setText(
            when (oemType) {
                OemPermissionType.XIAOMI_SECURITY_SETTINGS -> R.string.silent_upgrade_oem_card_xiaomi_desc
                OemPermissionType.REALME_OPPO_PERMISSION_MONITORING -> {
                    if (state.oemPreFlight.status == OemPreFlightStatus.READY) {
                        R.string.silent_upgrade_oem_card_realme_reboot_hint
                    } else {
                        R.string.silent_upgrade_oem_card_realme_desc
                    }
                }
            }
        )
        binding.btnOemRetryNow.isEnabled = !state.isPromoting
        binding.btnOemOpenDevOptions.isEnabled = !state.isPromoting
    }

    private fun renderStep2Card(state: SilentUpgradeUiState) {
        val showFastPath = state.hasSavedPairingKey && state.effectiveConnectPort() > 0 && !state.isPromoting
        binding.layoutFastPath.isVisible = showFastPath
        binding.btnFastPathActivate.isEnabled = state.canFastPathRetry()

        val effectivePairing = state.effectivePairingPort()
        if (effectivePairing in 1..65535) {
            binding.tvRadarStatus.text = getString(R.string.silent_upgrade_radar_ready, effectivePairing)
        } else {
            binding.tvRadarStatus.setText(R.string.silent_upgrade_radar_waiting)
        }

        binding.layoutManualPorts.isVisible = state.isManualPortsExpanded
        binding.etPairingCode.isEnabled = !state.isPromoting
        binding.etManualPairingPort.isEnabled = !state.isPromoting
        binding.etManualConnectPort.isEnabled = !state.isPromoting
        binding.btnToggleManualPorts.isEnabled = !state.isPromoting

        binding.btnSubmitPairing.setText(
            if (state.isPromoting) R.string.silent_upgrade_btn_activating
            else R.string.silent_upgrade_btn_submit
        )
        updateSubmitButtonState(state)
    }

    private fun updateSubmitButtonState(state: SilentUpgradeUiState) {
        val code = binding.etPairingCode.text?.toString().orEmpty()
        binding.btnSubmitPairing.isEnabled = state.canSubmitPairingCode(code)
    }

    private fun syncManualPortsFromInputs() {
        val pairPort = PairingCodeReceiver.sanitizePairingCode(binding.etManualPairingPort.text?.toString()).toIntOrNull() ?: 0
        val connPort = PairingCodeReceiver.sanitizePairingCode(binding.etManualConnectPort.text?.toString()).toIntOrNull() ?: 0
        viewModel.updateManualPorts(pairPort, connPort)
    }

    private fun handleOutcomeIntentExtras(targetIntent: Intent?) {
        val connPort = targetIntent?.getIntExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, 0) ?: 0
        if (connPort > 0) {
            viewModel.updateDiscoveredPorts(viewModel.uiState.value.pairingPort, connPort)
            targetIntent?.removeExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT)
        }
        val oemName = targetIntent?.getStringExtra(ProvisioningWizardActivity.EXTRA_OEM_PERMISSION_TYPE)
        if (!oemName.isNullOrBlank()) {
            targetIntent.removeExtra(ProvisioningWizardActivity.EXTRA_OEM_PERMISSION_TYPE)
            val oemType = runCatching { OemPermissionType.valueOf(oemName) }.getOrNull()
            if (oemType != null) {
                viewModel.onExternalResult(success = false, oemType = oemType, errorMsg = null)
            }
        }
    }

    private fun completeSuccessfully() {
        if (hasFinishedWithResult || isFinishing || isDestroyed) return
        hasFinishedWithResult = true
        AdbPairingNotificationService.stop(this)
        Toast.makeText(this, R.string.silent_upgrade_success_toast, Toast.LENGTH_LONG).show()
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun startPairingServiceIfReady() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        AdbPairingNotificationService.start(
            context = this,
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            allowDirectEnable = allowDirectEnable
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (hasNotifPermissionRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            hasNotifPermissionRequested = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun registerSilentUpgradeReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(AdbPairingNotificationService.ACTION_PORTS_DISCOVERED)
            addAction(PairingCodeReceiver.ACTION_PROVISIONING_RESULT)
        }
        ContextCompat.registerReceiver(this, silentUpgradeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        isReceiverRegistered = true
    }

    private fun unregisterSilentUpgradeReceiver() {
        if (!isReceiverRegistered) return
        try {
            unregisterReceiver(silentUpgradeReceiver)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed unregistering silentUpgradeReceiver")
        }
        isReceiverRegistered = false
    }

    private fun openWifiSettings() {
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        launchSettingsWithFallback(listOf(primary, Intent(Settings.ACTION_WIFI_SETTINGS)))
    }

    private fun registerPermissionMonitorObserver() {
        if (permissionMonitorObserver != null) return
        val uri = Settings.Global.getUriFor(OemDeveloperSettingNavigator.KEY_DISABLE_PERMISSION_MONITOR) ?: return
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (isFinishing || isDestroyed) return
                viewModel.refreshOemPreFlight(this@SilentActivationUpgradeActivity)
            }
        }
        try {
            val resolver = contentResolver ?: return
            resolver.registerContentObserver(uri, false, observer)
            permissionMonitorObserver = observer
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed registering permission monitor ContentObserver")
        }
    }

    private fun unregisterPermissionMonitorObserver() {
        val observer = permissionMonitorObserver ?: return
        try {
            contentResolver?.unregisterContentObserver(observer)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed unregistering permission monitor ContentObserver")
        } finally {
            permissionMonitorObserver = null
        }
    }

    private fun launchAboutPhoneSettings() {
        launchSettingsWithFallback(
            listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK },
                Intent(Settings.ACTION_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
            )
        )
    }

    private fun launchSettingsWithFallback(candidates: List<Intent>) {
        for (candidate in candidates) {
            try {
                startActivity(candidate)
                return
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed launching settings intent: ${candidate.action}")
            }
        }
        Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AntiPorn_SilentUpgradeAct"
        private const val KEY_ALLOW_DIRECT_ENABLE = "state_allow_direct_enable"

        fun createIntent(context: Context, allowDirectEnable: Boolean = false): Intent =
            Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }
    }
}
