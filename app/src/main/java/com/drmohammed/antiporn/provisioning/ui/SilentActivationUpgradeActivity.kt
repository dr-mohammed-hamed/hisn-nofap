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
import android.text.InputType
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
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
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.databinding.ActivitySilentActivationUpgradeBinding
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.CancelRequestResult
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.DiscoveryAccessPolicy
import com.drmohammed.antiporn.provisioning.engine.LocalNetworkPermissionHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningNotificationHealthChecker
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemPreFlightStatus
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningWifiWatcher
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostProcessor
import com.drmohammed.antiporn.provisioning.engine.SilentUpgradePostResult
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private var adbWifiObserver: ContentObserver? = null
    private var oemObserverSetupJob: Job? = null
    private var resumeReconcileJob: Job? = null
    private var activeCancelOperationId: Long = 0L
    private var lastLoggedDisabledReasonKey: String? = null
    private var pendingManualFocus: PendingManualFocus = PendingManualFocus.NONE
    private val devOptionsHandler = SilentUpgradeDevOptionsHandler(::finishWithSuccessResult)

    private enum class PendingManualFocus { NONE, PAIRING_PORT, CONNECT_PORT }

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
                DeviceOwnerPromoter.ACTION_CONNECT_DISCOVERY_ATTEMPT -> {
                    if (WirelessAdbFlowMode.fromIntentOrNull(intent) != WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
                        return
                    }
                    viewModel.setConnectDiscoveryAttempt(
                        intent.getIntExtra(DeviceOwnerPromoter.EXTRA_CONNECT_DISCOVERY_ATTEMPT, 0)
                    )
                }
                AdbPairingNotificationService.ACTION_FGS_START_FAILED -> {
                    val msg = intent.getStringExtra(AdbPairingNotificationService.EXTRA_FGS_ERROR_MESSAGE)
                        ?: getString(R.string.provisioning_fgs_start_failed)
                    Toast.makeText(this@SilentActivationUpgradeActivity, msg, Toast.LENGTH_LONG).show()
                }
                AdbPairingNotificationService.ACTION_PORTS_DISCOVERED -> {
                    val pairingPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, 0)
                    val connectPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, 0)
                    val connectServiceLost = intent.getBooleanExtra(
                        AdbPairingNotificationService.EXTRA_CONNECT_SERVICE_LOST,
                        false
                    )
                    viewModel.updateDiscoveredPorts(
                        pairingPort = pairingPort,
                        connectPort = connectPort,
                        connectServiceLost = connectServiceLost
                    )
                }
                PairingCodeReceiver.ACTION_PROVISIONING_RESULT -> {
                    if (WirelessAdbFlowMode.fromIntentOrNull(intent) != WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) {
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
                    val connectRecovery = intent.getBooleanExtra(
                        PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY,
                        false
                    )
                    val externalPostResult = if (success) {
                        AdbPairingOutcomeDispatcher.consumeCompletedSilentPostResult() ?: run {
                            val outcomeName = intent.getStringExtra(AdbPairingOutcomeDispatcher.EXTRA_POST_UPGRADE_OUTCOME)
                            val parsedOutcome = outcomeName?.let { raw ->
                                runCatching { AccessibilityActivationOutcome.valueOf(raw) }.getOrNull()
                            } ?: AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION
                            SilentUpgradePostResult(
                                activationOutcome = parsedOutcome,
                                wirelessAdbDisabled = true,
                                freezeLedgerPending = intent.getBooleanExtra(
                                    AdbPairingOutcomeDispatcher.EXTRA_FREEZE_LEDGER_PENDING,
                                    false
                                ),
                                shouldPromptDisableDevOptions = intent.getBooleanExtra(
                                    AdbPairingOutcomeDispatcher.EXTRA_PROMPT_DISABLE_DEV_OPTIONS,
                                    false
                                )
                            )
                        }
                    } else {
                        null
                    }
                    viewModel.onExternalResult(
                        success = success,
                        oemType = oemType,
                        errorMsg = errorMsg,
                        connectRecovery = connectRecovery,
                        externalPostResult = externalPostResult
                    )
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
        if (savedInstanceState != null) {
            devOptionsHandler.restoreState(savedInstanceState)
        }

        applyWindowInsets()
        setupListeners()
        if (savedInstanceState != null) {
            // Inputs use saveEnabled="false"; align ViewModel validation and restore valid manual ports.
            val restored = viewModel.uiState.value
            viewModel.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
            if (restored.manualPairingPort in 1..65535 && binding.etManualPairingPort.text.isNullOrEmpty()) {
                binding.etManualPairingPort.setText(restored.manualPairingPort.toString())
            }
            if (restored.manualConnectPort in 1..65535 && binding.etManualConnectPort.text.isNullOrEmpty()) {
                binding.etManualConnectPort.setText(restored.manualConnectPort.toString())
            }
        }
        setupSplitScreenResultListener()
        devOptionsHandler.registerResultListeners(this)
        observeViewModel()

        viewModel.updateSplitScreen(isInMultiWindowMode)
        viewModel.refreshEnvironmentState(this)
        if (savedInstanceState == null) {
            handleOutcomeIntentExtras(intent)
            val appCtx = applicationContext ?: this
            val targetSdk = appCtx.applicationInfo?.targetSdkVersion ?: 0
            val notifTag = ProvisioningNotificationHealthChecker.inspect(this).readinessTag()
            val localNetPermStatus = LocalNetworkPermissionHelper.policyStatus(appCtx).name
            BlackBoxRecorder.recordPairing(
                context = appCtx,
                action = "WIZARD_OPENED",
                isSuccess = true,
                details = "schema=v2, flow=SILENT_PERMISSION_UPGRADE, sdk=${Build.VERSION.SDK_INT}, targetSdk=$targetSdk, notif=$notifTag, localNetPerm=$localNetPermStatus"
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_ALLOW_DIRECT_ENABLE, allowDirectEnable)
        devOptionsHandler.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // W08: Always reset allowDirectEnable from incoming caller so a stale true never leaks to a false caller.
        allowDirectEnable = WirelessAdbFlowMode.allowDirectEnableFromIntent(intent, defaultValue = false)
        handleOutcomeIntentExtras(intent)
    }

    override fun onStart() {
        super.onStart()
        isForegroundActive = !isFinishing && !isDestroyed
        registerSilentUpgradeReceiver()
        registerPermissionMonitorObserver()
        if (!devOptionsHandler.isReviewingDevOptions && !viewModel.uiState.value.isPromoting && !DeviceOwnerPromoter.isPromotionActive) {
            viewModel.loadConnectRecoveryStateAsync(this)
        }
        wifiWatcher.startWatching()
    }

    override fun onResume() {
        super.onResume()
        isForegroundActive = !isFinishing && !isDestroyed
        if (devOptionsHandler.hasActiveReviewFlow(this)) return
        viewModel.updateSplitScreen(isInMultiWindowMode)
        viewModel.refreshEnvironmentState(this)
        val liveConnectPort = AdbPairingNotificationService.capturedConnectPort
        val connectLost = liveConnectPort == 0 &&
            viewModel.uiState.value.connectPort > 0 &&
            AdbPairingNotificationService.isServiceActive()
        viewModel.updateDiscoveredPorts(
            pairingPort = AdbPairingNotificationService.capturedPairingPort,
            connectPort = liveConnectPort,
            connectServiceLost = connectLost
        )
        val wifiConnected = wifiWatcher.isWifiConnectedAndValidated()
        viewModel.updateWifiConnected(wifiConnected)

        if (!viewModel.uiState.value.isPromoting && !DeviceOwnerPromoter.isPromotionActive) {
            if (resumeReconcileJob?.isActive == true) return
            resumeReconcileJob = lifecycleScope.launch {
                val alreadyGranted = withContext(Dispatchers.IO) {
                    AccessibilitySelfActivator.canWriteSecureSettings(applicationContext)
                }
                if (isFinishing || isDestroyed || devOptionsHandler.isReviewingDevOptions) return@launch
                if (alreadyGranted) {
                    // W06: Do not double-run post-processor if already completed via broadcast, ViewModel, or background service reply.
                    val existingPost = viewModel.uiState.value.postUpgradeResult
                    val bgPost = AdbPairingOutcomeDispatcher.consumeCompletedSilentPostResult()
                    when {
                        viewModel.uiState.value.isCompleted -> handlePostUpgradeFlow(existingPost)
                        bgPost != null -> handlePostUpgradeFlow(bgPost)
                        else -> {
                            val postResult = withContext(Dispatchers.IO) {
                                SilentUpgradePostProcessor.applyPostUpgradeActions(applicationContext, allowDirectEnable)
                            }
                            if (isFinishing || isDestroyed) return@launch
                            handlePostUpgradeFlow(postResult)
                        }
                    }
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
        isForegroundActive = false
        super.onStop()
        wifiWatcher.stopWatching()
        unregisterPermissionMonitorObserver()
        unregisterSilentUpgradeReceiver()
    }

    override fun onDestroy() {
        isForegroundActive = false
        resumeReconcileJob?.cancel()
        resumeReconcileJob = null
        devOptionsHandler.cancelJobs()
        val promoting = viewModel.uiState.value.isPromoting || DeviceOwnerPromoter.isPromotionActive
        if (!isChangingConfigurations && !promoting && !hasFinishedWithResult) {
            AdbPairingNotificationService.stopIfOwnedBy(this, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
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
            val state = effectiveUiState()
            val opState = viewModel.operationState.value
            val decision = evaluateActionDecision(state, opState)
            if (decision.isBusy) return@setOnClickListener
            val inConnectRecovery = state.isConnectRecovery || state.resumeConnectDiscoveryAttempt != null
            if (inConnectRecovery) {
                if (!decision.primaryActionEnabled) return@setOnClickListener
                viewModel.clearError()
                viewModel.retryWithExistingPairing(this, allowDirectEnable)
                return@setOnClickListener
            }
            if (!decision.fastPathEnabled) return@setOnClickListener
            when (decision.fastPathMode) {
                FastPathActionMode.TRY_CONNECT -> {
                    viewModel.clearError()
                    viewModel.retryWithExistingPairing(this, allowDirectEnable)
                }
                FastPathActionMode.OPEN_WIRELESS_DEBUGGING -> {
                    OemDeveloperSettingNavigator.openWirelessDebuggingHighlighted(this)
                }
                FastPathActionMode.OPEN_DEV_OPTIONS -> launchAboutPhoneSettings()
                FastPathActionMode.HIDDEN -> Unit
            }
        }

        binding.btnFastPathManualPort.setOnClickListener {
            if (effectiveUiState().isPromoting) return@setOnClickListener
            viewModel.setManualPortsExpanded(true)
            requestManualPortFocus(PendingManualFocus.CONNECT_PORT)
        }

        binding.btnToggleManualPorts.setOnClickListener {
            if (effectiveUiState().isPromoting) return@setOnClickListener
            viewModel.toggleManualPortsExpanded()
        }

        binding.btnCancelOperation.setOnClickListener {
            val opId = activeCancelOperationId
            if (opId > 0L) {
                val res = viewModel.requestCancelActiveOperation(opId)
                if (res is CancelRequestResult.Cancelled) {
                    HisnFeedback.show(
                        anchorContainer = binding.rootSilentUpgrade,
                        messageRes = R.string.provisioning_cancel_requested,
                        severity = HisnFeedback.Severity.INFO
                    )
                }
            }
        }

        listOf(binding.etPairingCode, binding.etManualPairingPort, binding.etManualConnectPort).forEach { field ->
            field.setRawInputType(InputType.TYPE_CLASS_NUMBER)
        }

        binding.etPairingCode.doAfterTextChanged {
            viewModel.clearError()
            updateSubmitButtonState(effectiveUiState(), viewModel.operationState.value)
        }

        binding.etManualPairingPort.doAfterTextChanged { syncManualPortsFromInputs() }
        binding.etManualConnectPort.doAfterTextChanged { syncManualPortsFromInputs() }

        binding.btnSubmitPairing.setOnClickListener {
            val state = effectiveUiState()
            val opState = viewModel.operationState.value
            val decision = evaluateActionDecision(state, opState)
            if (!decision.primaryActionEnabled) {
                val reasonRes = ActivationActionUiStrings.disabledReasonMessage(
                    decision.primaryDisabledReason,
                    opState.stage
                ) ?: R.string.silent_upgrade_error_invalid_code
                HisnFeedback.show(
                    anchorContainer = binding.rootSilentUpgrade,
                    messageRes = reasonRes,
                    severity = HisnFeedback.Severity.WARNING
                )
                return@setOnClickListener
            }
            val code = decision.validation.codeResult.validCodeOrNull
                ?: binding.etPairingCode.text?.toString().orEmpty()
            val pairingPortSource = when {
                decision.validation.isEffectivePairingPortManual -> "MANUAL"
                state.pairingPort > 0 -> "MDNS"
                else -> "NONE"
            }
            val connectPortSource = when {
                decision.validation.isEffectiveConnectPortManual -> "MANUAL"
                state.connectPort > 0 -> "MDNS"
                else -> "NONE"
            }
            BlackBoxRecorder.recordPairing(
                context = this,
                action = "PAIR_SUBMITTED",
                isSuccess = true,
                details = "schema=v2, flow=SILENT_PERMISSION_UPGRADE, pairingPortSource=$pairingPortSource, connectPortSource=$connectPortSource, pairPortAvailable=${decision.validation.effectivePairingPort > 0}, connectPortAvailable=${decision.validation.effectiveConnectPort > 0}"
            )
            viewModel.submitPairingCode(this, code, allowDirectEnable)
        }

        binding.btnOemOpenDevOptions.setOnClickListener {
            if (effectiveUiState().isPromoting) return@setOnClickListener
            OemDeveloperSettingNavigator.openPermissionMonitorSetting(
                this,
                viewModel.uiState.value.oemGuidance
            )
        }

        binding.btnOemRetryNow.setOnClickListener {
            if (effectiveUiState().isPromoting) return@setOnClickListener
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
                    viewModel.operationState.collect { opState ->
                        if (isFinishing || isDestroyed) return@collect
                        if (DiscoveryAccessPolicy.isTerminalStopReason(opState.pairingDiscoveryStopReason) ||
                            DiscoveryAccessPolicy.isTerminalStopReason(opState.connectDiscoveryStopReason)
                        ) {
                            viewModel.onDiscoveryTerminallyStopped()
                        }
                        renderState(effectiveUiState(viewModel.uiState.value, opState), opState)
                    }
                }
                launch {
                    viewModel.uiState.collect { state ->
                        if (isFinishing || isDestroyed) return@collect
                        val opState = viewModel.operationState.value
                        renderState(effectiveUiState(state, opState), opState)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        if (isFinishing || isDestroyed) return@collect
                        when (event) {
                            is SilentUpgradeEvent.Completed -> handlePostUpgradeFlow(event.postResult)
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

    private fun effectiveUiState(
        state: SilentUpgradeUiState = viewModel.uiState.value,
        opState: ActivationOperationState = viewModel.operationState.value
    ): SilentUpgradeUiState = state.copy(isPromoting = state.isPromoting || opState.isActive)

    private fun renderState(
        state: SilentUpgradeUiState,
        opState: ActivationOperationState = viewModel.operationState.value
    ) {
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
        renderStep2Card(state, opState)
    }

    private fun renderOemPreStepCard(state: SilentUpgradeUiState) {
        val preFlight = state.oemPreFlight
        val isSamsungAutoBlocker = preFlight.oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER
        // W09: Never show two contradictory OEM cards simultaneously.
        // Samsung Auto Blocker blocks Wireless Debugging even before Developer Options is enabled;
        // once turned OFF (READY), auto-collapse the card cleanly.
        val showPreStep = if (isSamsungAutoBlocker) {
            state.oemGuidance == null && preFlight.status == OemPreFlightStatus.NEEDS_ACTION
        } else {
            state.oemGuidance == null &&
                state.isDeveloperOptionsEnabled &&
                preFlight.status != OemPreFlightStatus.NOT_APPLICABLE
        }
        binding.cardOemPreStep.isVisible = showPreStep
        if (!showPreStep) return

        val isReady = preFlight.status == OemPreFlightStatus.READY
        val isUnknown = preFlight.status == OemPreFlightStatus.UNKNOWN
        val isXiaomi = preFlight.oemType == OemPermissionType.XIAOMI_SECURITY_SETTINGS
        binding.layoutOemPreStepAction.isVisible = !isReady
        binding.layoutOemPreStepReady.isVisible = isReady

        val bgColorAttr = if (isReady) R.attr.colorSuccessContainer else R.attr.colorCautionContainer
        binding.cardOemPreStep.setCardBackgroundColor(
            MaterialColors.getColor(binding.cardOemPreStep, bgColorAttr)
        )

        if (isSamsungAutoBlocker) {
            binding.tvOemPreStepTitle.setText(R.string.provisioning_oem_samsung_autoblocker_title)
            binding.tvOemPreStepDesc.setText(R.string.provisioning_oem_samsung_autoblocker_desc)
            binding.btnJumpToPermissionMonitor.setText(R.string.provisioning_oem_btn_jump_samsung_autoblocker)
        } else if (isReady) {
            binding.tvOemPreStepReady.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_ready
                else R.string.silent_upgrade_prestep_realme_ready
            )
        } else if (isUnknown) {
            binding.tvOemPreStepTitle.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_unknown_title
                else R.string.silent_upgrade_prestep_realme_unknown_title
            )
            binding.tvOemPreStepDesc.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_unknown_desc
                else R.string.silent_upgrade_prestep_realme_unknown_desc
            )
            binding.btnJumpToPermissionMonitor.setText(
                if (isXiaomi) R.string.silent_upgrade_prestep_xiaomi_btn
                else R.string.silent_upgrade_prestep_realme_btn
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
        val isSamsungAutoBlocker = state.oemPreFlight.oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER
        val preStepActive = if (isSamsungAutoBlocker) {
            state.oemGuidance == null && state.oemPreFlight.status == OemPreFlightStatus.NEEDS_ACTION
        } else {
            state.oemGuidance == null &&
                state.isDeveloperOptionsEnabled &&
                state.oemPreFlight.status != OemPreFlightStatus.NOT_APPLICABLE
        }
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
        val isSamsungAutoBlocker = oemType == OemPermissionType.SAMSUNG_AUTO_BLOCKER
        binding.tvOemPermissionTitle.setText(
            if (isSamsungAutoBlocker) R.string.provisioning_oem_samsung_autoblocker_title
            else R.string.silent_upgrade_oem_card_title
        )
        binding.btnOemOpenDevOptions.setText(
            if (isSamsungAutoBlocker) R.string.provisioning_oem_btn_jump_samsung_autoblocker
            else R.string.silent_upgrade_btn_open_dev_options
        )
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
                OemPermissionType.SAMSUNG_AUTO_BLOCKER -> R.string.provisioning_oem_dialog_samsung_autoblocker_desc
            }
        )
        binding.btnOemRetryNow.isEnabled = !state.isPromoting
        binding.btnOemOpenDevOptions.isEnabled = !state.isPromoting
    }

    private fun evaluateActionDecision(
        state: SilentUpgradeUiState,
        opState: ActivationOperationState
    ): ActivationActionDecision = ActivationActionPolicy.evaluate(
        ActivationActionInput(
            flowMode = WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE,
            screenOwner = ActivationOperationOwner.SILENT_UPGRADE_UI,
            isWifiConnected = state.isWifiConnected,
            isDevOptionsEnabled = state.isDeveloperOptionsEnabled,
            isWirelessDebuggingEnabled = state.isWirelessDebuggingEnabled,
            hasSavedPairingKey = state.hasSavedPairingKey,
            isConnectRecovery = state.isConnectRecovery,
            resumeConnectDiscoveryAttempt = state.resumeConnectDiscoveryAttempt,
            hasPendingFreezeRecovery = false,
            discoveredPairingPort = state.pairingPort,
            discoveredConnectPort = state.connectPort,
            rawPairingCode = binding.etPairingCode.text?.toString().orEmpty(),
            rawManualPairingPort = binding.etManualPairingPort.text?.toString().orEmpty(),
            rawManualConnectPort = binding.etManualConnectPort.text?.toString().orEmpty(),
            isManualPortsExpanded = state.isManualPortsExpanded,
            isLocalPromoting = state.isPromoting,
            operationState = opState
        )
    )

    private fun renderStep2Card(
        state: SilentUpgradeUiState,
        opState: ActivationOperationState = viewModel.operationState.value
    ) {
        val decision = evaluateActionDecision(state, opState)
        val inConnectRecovery = state.isConnectRecovery || state.resumeConnectDiscoveryAttempt != null
        val showFastPath = !decision.isBusy && (inConnectRecovery || decision.showFastPathCard)
        binding.layoutFastPath.isVisible = showFastPath
        if (inConnectRecovery) {
            binding.tvFastPathTitle.setText(R.string.silent_upgrade_connect_recovery_title)
            binding.tvFastPathDesc.setText(R.string.silent_upgrade_connect_recovery_desc)
            binding.btnFastPathActivate.setText(R.string.silent_upgrade_connect_recovery_btn)
            binding.btnFastPathActivate.isEnabled = decision.primaryActionEnabled
            binding.btnFastPathManualPort.isVisible = false
            val reasonRes = if (!decision.primaryActionEnabled) {
                ActivationActionUiStrings.disabledReasonMessage(decision.primaryDisabledReason, opState.stage)
            } else {
                null
            }
            applyReasonText(binding.tvFastPathDisabledReason, reasonRes)
        } else if (decision.fastPathMode == FastPathActionMode.TRY_CONNECT) {
            binding.tvFastPathTitle.setText(R.string.silent_upgrade_fast_path_title)
            binding.tvFastPathDesc.setText(R.string.silent_upgrade_fast_path_desc)
            binding.btnFastPathActivate.setText(R.string.silent_upgrade_btn_fast_path)
            binding.btnFastPathActivate.isEnabled = decision.fastPathEnabled
            binding.btnFastPathManualPort.isVisible = decision.showFastPathManualPortAction
            binding.btnFastPathManualPort.isEnabled = !decision.isBusy
            val reasonRes = if (!decision.fastPathEnabled) {
                ActivationActionUiStrings.disabledReasonMessage(decision.fastPathDisabledReason, opState.stage)
            } else {
                null
            }
            applyReasonText(binding.tvFastPathDisabledReason, reasonRes)
        } else {
            binding.tvFastPathTitle.setText(R.string.silent_upgrade_fast_path_title)
            binding.tvFastPathDesc.setText(
                if (state.isDeveloperOptionsEnabled) R.string.provisioning_fast_path_desc_enable_wireless
                else R.string.silent_upgrade_step1_desc_dev_off
            )
            binding.btnFastPathActivate.setText(
                if (state.isDeveloperOptionsEnabled) R.string.provisioning_fast_path_btn_enable_wireless
                else R.string.silent_upgrade_btn_about_phone
            )
            binding.btnFastPathActivate.isEnabled = decision.fastPathEnabled
            binding.btnFastPathManualPort.isVisible = decision.showFastPathManualPortAction
            binding.btnFastPathManualPort.isEnabled = !decision.isBusy
            applyReasonText(binding.tvFastPathDisabledReason, null)
        }

        // W03: When in connect-recovery mode after pairing succeeded, ask for connect port instead of 6-digit code.
        binding.tilPairingCode.isVisible = !inConnectRecovery
        binding.btnSubmitPairing.isVisible = !inConnectRecovery
        binding.tilManualPairingPort.isVisible = !inConnectRecovery

        // W04: Clearly distinguish auto-detected vs manually entered ports and surface discovery denial immediately.
        val effectivePort = if (inConnectRecovery) {
            decision.validation.effectiveConnectPort
        } else {
            decision.validation.effectivePairingPort
        }
        val isManualPort = if (inConnectRecovery) {
            decision.validation.isEffectiveConnectPortManual
        } else {
            decision.validation.isEffectivePairingPortManual
        }
        when {
            state.connectDiscoveryAttempt in 1..2 && !inConnectRecovery -> {
                binding.tvRadarStatus.text = getString(
                    R.string.provisioning_connect_discovery_attempt,
                    state.connectDiscoveryAttempt
                )
            }
            effectivePort in 1..65535 -> {
                binding.tvRadarStatus.text = getString(
                    if (isManualPort) R.string.silent_upgrade_radar_manual_ready
                    else R.string.silent_upgrade_radar_ready,
                    effectivePort
                )
            }
            decision.isPairingDiscoveryDenied || decision.isConnectDiscoveryDenied -> {
                binding.tvRadarStatus.setText(R.string.provisioning_radar_discovery_denied)
            }
            decision.isDiscoveryUnavailable -> {
                binding.tvRadarStatus.setText(R.string.provisioning_radar_discovery_unavailable)
            }
            else -> {
                binding.tvRadarStatus.setText(R.string.silent_upgrade_radar_waiting)
            }
        }

        val showManualPorts = decision.showManualPortsInputs
        binding.layoutManualPorts.isVisible = showManualPorts
        if (showManualPorts && pendingManualFocus != PendingManualFocus.NONE) {
            val target = when (pendingManualFocus) {
                PendingManualFocus.PAIRING_PORT -> binding.etManualPairingPort
                PendingManualFocus.CONNECT_PORT -> binding.etManualConnectPort
                PendingManualFocus.NONE -> null
            }
            pendingManualFocus = PendingManualFocus.NONE
            target?.post {
                if (target.isAttachedToWindow && target.isShown) {
                    target.requestFocus()
                }
            }
        }
        binding.etPairingCode.isEnabled = !decision.isBusy
        binding.etManualPairingPort.isEnabled = !decision.isBusy
        binding.etManualConnectPort.isEnabled = !decision.isBusy
        binding.btnToggleManualPorts.isVisible = !inConnectRecovery
        binding.btnToggleManualPorts.isEnabled = !decision.isBusy && !inConnectRecovery
        binding.btnToggleManualPorts.setText(
            if (showManualPorts) R.string.provisioning_manual_port_toggle_hide
            else R.string.silent_upgrade_btn_manual_ports
        )

        binding.btnSubmitPairing.setText(
            if (decision.isBusy) {
                ActivationActionUiStrings.stageLabel(opState.stage) ?: R.string.silent_upgrade_btn_activating
            } else {
                R.string.silent_upgrade_btn_submit
            }
        )
        updateSubmitButtonState(state, opState, decision)
    }

    private fun updateSubmitButtonState(
        state: SilentUpgradeUiState,
        opState: ActivationOperationState = viewModel.operationState.value,
        precomputedDecision: ActivationActionDecision? = null
    ) {
        val decision = precomputedDecision ?: evaluateActionDecision(state, opState)
        val inConnectRecovery = state.isConnectRecovery || state.resumeConnectDiscoveryAttempt != null

        val codeErr = if (inConnectRecovery) null else {
            ActivationActionUiStrings.pairingCodeFieldError(decision.validation.codeResult)?.let { getString(it) }
        }
        val pairingErr = if (inConnectRecovery) null else {
            ActivationActionUiStrings.portFieldError(decision.validation.manualPairingPortResult)?.let { getString(it) }
        }
        val connectErr = when {
            decision.validation.isManualConnectPortInvalid ->
                ActivationActionUiStrings.portFieldError(decision.validation.manualConnectPortResult)?.let { getString(it) }
            decision.validation.hasMatchingSessionPorts ->
                getString(R.string.provisioning_manual_ports_same_warning)
            else -> null
        }
        if (binding.tilPairingCode.error?.toString() != codeErr) binding.tilPairingCode.error = codeErr
        if (binding.tilManualPairingPort.error?.toString() != pairingErr) binding.tilManualPairingPort.error = pairingErr
        if (binding.tilManualConnectPort.error?.toString() != connectErr) binding.tilManualConnectPort.error = connectErr

        binding.btnSubmitPairing.isEnabled = !inConnectRecovery && decision.primaryActionEnabled
        val submitReasonRes = when {
            decision.showNonCancellableProgressNote -> R.string.provisioning_non_cancellable_note
            !inConnectRecovery && !decision.primaryActionEnabled ->
                ActivationActionUiStrings.disabledReasonMessage(decision.primaryDisabledReason, opState.stage)
            else -> null
        }
        applyReasonText(binding.tvSubmitDisabledReason, submitReasonRes)

        activeCancelOperationId = decision.cancelOperationId
        binding.btnCancelOperation.isVisible = decision.showCancelAction
        binding.btnCancelOperation.isEnabled = decision.showCancelAction

        val disableKey = "${decision.primaryDisabledReason.name}|${decision.fastPathDisabledReason.name}|${opState.owner.name}"
        if (disableKey != lastLoggedDisabledReasonKey) {
            lastLoggedDisabledReasonKey = disableKey
            BlackBoxRecorder.recordPairing(
                context = this,
                action = "BUTTON_DISABLED_STATE",
                isSuccess = decision.primaryActionEnabled || decision.fastPathEnabled,
                details = "flow=SILENT_PERMISSION_UPGRADE, reason=${decision.primaryDisabledReason.name}, fastPathReason=${decision.fastPathDisabledReason.name}, owner=${opState.owner.name}"
            )
        }
    }

    private fun applyReasonText(view: TextView, @StringRes resId: Int?) {
        if (resId == null) {
            view.isVisible = false
            view.text = ""
        } else {
            view.setText(resId)
            view.isVisible = true
        }
    }

    private fun syncManualPortsFromInputs() {
        val pairResult = ActivationInputValidator.validatePort(binding.etManualPairingPort.text?.toString())
        val connResult = ActivationInputValidator.validatePort(binding.etManualConnectPort.text?.toString())
        viewModel.updateManualPortValidation(
            pairingInvalid = pairResult.isInvalid,
            connectInvalid = connResult.isInvalid
        )
        viewModel.updateManualPorts(
            pairingPort = pairResult.validPortOrNull ?: 0,
            connectPort = connResult.validPortOrNull ?: 0
        )
    }

    private fun handleOutcomeIntentExtras(targetIntent: Intent?) {
        if (targetIntent == null) return
        val partialMsg = targetIntent.getStringExtra(AdbPairingOutcomeDispatcher.EXTRA_PARTIAL_SUCCESS_MESSAGE)
        if (!partialMsg.isNullOrBlank()) {
            targetIntent.removeExtra(AdbPairingOutcomeDispatcher.EXTRA_PARTIAL_SUCCESS_MESSAGE)
            targetIntent.removeExtra(AdbPairingOutcomeDispatcher.EXTRA_MISSING_WSS)
            Toast.makeText(this, partialMsg, Toast.LENGTH_LONG).show()
        }
        if (targetIntent.getBooleanExtra(EXTRA_REVIEW_DEV_OPTIONS, false)) {
            targetIntent.removeExtra(EXTRA_REVIEW_DEV_OPTIONS)
            val outcomeName = targetIntent.getStringExtra(EXTRA_POST_UPGRADE_OUTCOME)
            devOptionsHandler.lastPostUpgradeOutcomeName = outcomeName
            if (devOptionsHandler.showOptionalDisableDialog(this)) {
                AdbPairingOutcomeDispatcher.consumeCompletedSilentPostResult()
            }
            return
        }
        val connPort = targetIntent.getIntExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT, 0)
        if (connPort > 0) {
            viewModel.updateDiscoveredPorts(viewModel.uiState.value.pairingPort, connPort)
            targetIntent.removeExtra(ProvisioningWizardActivity.EXTRA_CONNECT_PORT)
        }
        if (targetIntent.getBooleanExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, false) ||
            targetIntent.getBooleanExtra(ProvisioningWizardActivity.EXTRA_OPEN_CONNECT_PORT, false)
        ) {
            targetIntent.removeExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY)
            targetIntent.removeExtra(ProvisioningWizardActivity.EXTRA_OPEN_CONNECT_PORT)
            viewModel.enterConnectRecovery()
            requestManualPortFocus(PendingManualFocus.CONNECT_PORT)
        } else if (targetIntent.getBooleanExtra(ProvisioningWizardActivity.EXTRA_OPEN_MANUAL_ENTRY, false)) {
            targetIntent.removeExtra(ProvisioningWizardActivity.EXTRA_OPEN_MANUAL_ENTRY)
            viewModel.setManualPortsExpanded(true)
            requestManualPortFocus(PendingManualFocus.PAIRING_PORT)
        }
        val oemName = targetIntent.getStringExtra(ProvisioningWizardActivity.EXTRA_OEM_PERMISSION_TYPE)
        if (!oemName.isNullOrBlank()) {
            targetIntent.removeExtra(ProvisioningWizardActivity.EXTRA_OEM_PERMISSION_TYPE)
            val oemType = runCatching { OemPermissionType.valueOf(oemName) }.getOrNull()
            if (oemType != null) {
                viewModel.onExternalResult(success = false, oemType = oemType, errorMsg = null)
            }
        }
    }

    private fun requestManualPortFocus(targetKind: PendingManualFocus) {
        val target = when (targetKind) {
            PendingManualFocus.PAIRING_PORT -> binding.etManualPairingPort
            PendingManualFocus.CONNECT_PORT -> binding.etManualConnectPort
            PendingManualFocus.NONE -> return
        }
        if (target.isShown) {
            pendingManualFocus = PendingManualFocus.NONE
            target.requestFocus()
        } else {
            pendingManualFocus = targetKind
        }
    }

    private fun handlePostUpgradeFlow(postResult: SilentUpgradePostResult?) {
        if (hasFinishedWithResult || isFinishing || isDestroyed || devOptionsHandler.isReviewingDevOptions) return
        AdbPairingNotificationService.stopIfOwnedBy(this, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
        devOptionsHandler.lastPostUpgradeOutcomeName = postResult?.activationOutcome?.name

        if (postResult?.freezeLedgerPending == true) {
            Toast.makeText(this, R.string.silent_upgrade_dev_opts_kept_for_recovery, Toast.LENGTH_LONG).show()
            finishWithSuccessResult(devOptionsHandler.lastPostUpgradeOutcomeName)
            return
        }

        val shouldPromptDevOptions = postResult?.shouldPromptDisableDevOptions
            ?: SilentUpgradePostProcessor.isDeveloperOptionsOrUsbDebuggingEnabled(applicationContext)
        if (shouldPromptDevOptions) {
            devOptionsHandler.showOptionalDisableDialog(this)
        } else {
            finishWithSuccessResult(devOptionsHandler.lastPostUpgradeOutcomeName)
        }
    }

    private fun finishWithSuccessResult(postUpgradeOutcomeName: String?) {
        if (hasFinishedWithResult || isFinishing || isDestroyed) return
        hasFinishedWithResult = true
        devOptionsHandler.cancelReviewNotification(this)
        AdbPairingNotificationService.stopIfOwnedBy(this, WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE)
        val toastRes = if (postUpgradeOutcomeName == AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION.name) {
            R.string.silent_upgrade_partial_success_manual_a11y
        } else {
            R.string.silent_upgrade_success_toast
        }
        Toast.makeText(this, toastRes, Toast.LENGTH_LONG).show()
        val resultIntent = Intent().apply {
            if (!postUpgradeOutcomeName.isNullOrBlank()) {
                putExtra(EXTRA_POST_UPGRADE_OUTCOME, postUpgradeOutcomeName)
            }
        }
        setResult(Activity.RESULT_OK, resultIntent)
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
            addAction(DeviceOwnerPromoter.ACTION_CONNECT_DISCOVERY_ATTEMPT)
            addAction(AdbPairingNotificationService.ACTION_FGS_START_FAILED)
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
        val resolver = contentResolver ?: return
        if (permissionMonitorObserver == null && oemObserverSetupJob?.isActive != true) {
            val appCtx = applicationContext ?: this
            oemObserverSetupJob = lifecycleScope.launch {
                try {
                    val profile = ActivationProfileRegistry.warmProfileAsync(appCtx)
                    if (isFinishing || isDestroyed ||
                        !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                        permissionMonitorObserver != null
                    ) {
                        return@launch
                    }
                    val gates = profile.preFlightGates
                    val observableSecureKeys = gates.flatMap { it.observableSecureKeys }
                    val observableGlobalKeys = gates.flatMap { it.observableGlobalKeys }
                    if (observableSecureKeys.isEmpty() && observableGlobalKeys.isEmpty()) {
                        return@launch
                    }
                    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
                            viewModel.refreshOemPreFlight(this@SilentActivationUpgradeActivity)
                        }
                    }
                    var registered = false
                    observableSecureKeys.forEach { key ->
                        val uri = Settings.Secure.getUriFor(key) ?: return@forEach
                        try {
                            resolver.registerContentObserver(uri, false, observer)
                            registered = true
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed registering secure observer for %s", key)
                        }
                    }
                    observableGlobalKeys.forEach { key ->
                        val uri = Settings.Global.getUriFor(key) ?: return@forEach
                        try {
                            resolver.registerContentObserver(uri, false, observer)
                            registered = true
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed registering global observer for %s", key)
                        }
                    }
                    if (registered) {
                        permissionMonitorObserver = observer
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed warming profile for permission monitor observer")
                } finally {
                    oemObserverSetupJob = null
                }
            }
        }
        if (adbWifiObserver == null) {
            val wifiUri = Settings.Global.getUriFor(KEY_ADB_WIFI_ENABLED)
            if (wifiUri != null) {
                val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
                        viewModel.refreshEnvironmentState(this@SilentActivationUpgradeActivity)
                    }
                }
                try {
                    resolver.registerContentObserver(wifiUri, false, observer)
                    adbWifiObserver = observer
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed registering adb_wifi_enabled ContentObserver")
                }
            }
        }
    }

    private fun unregisterPermissionMonitorObserver() {
        oemObserverSetupJob?.cancel()
        oemObserverSetupJob = null
        permissionMonitorObserver?.let { observer ->
            try {
                contentResolver?.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed unregistering permission monitor ContentObserver")
            } finally {
                permissionMonitorObserver = null
            }
        }
        adbWifiObserver?.let { observer ->
            try {
                contentResolver?.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed unregistering adb_wifi_enabled ContentObserver")
            } finally {
                adbWifiObserver = null
            }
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
        @Volatile
        internal var isForegroundActive: Boolean = false
        private const val TAG = "AntiPorn_SilentUpgradeAct"
        private const val KEY_ALLOW_DIRECT_ENABLE = "state_allow_direct_enable"
        private const val KEY_ADB_WIFI_ENABLED = "adb_wifi_enabled"

        const val EXTRA_POST_UPGRADE_OUTCOME = "extra_post_upgrade_outcome"
        const val EXTRA_REVIEW_DEV_OPTIONS = "extra_review_dev_options"

        fun createIntent(context: Context, allowDirectEnable: Boolean = false): Intent =
            Intent(context, SilentActivationUpgradeActivity::class.java).apply {
                putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            }

        fun createDevOptionsReviewIntent(
            context: Context,
            allowDirectEnable: Boolean = false,
            postUpgradeOutcome: String? = null
        ): Intent = Intent(context, SilentActivationUpgradeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WirelessAdbFlowMode.EXTRA_ALLOW_DIRECT_ENABLE, allowDirectEnable)
            putExtra(EXTRA_REVIEW_DEV_OPTIONS, true)
            if (!postUpgradeOutcome.isNullOrBlank()) {
                putExtra(EXTRA_POST_UPGRADE_OUTCOME, postUpgradeOutcome)
            }
        }
    }
}
