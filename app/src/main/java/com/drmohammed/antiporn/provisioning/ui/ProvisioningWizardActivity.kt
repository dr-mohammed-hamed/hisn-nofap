package com.drmohammed.antiporn.provisioning.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachErrorCode
import com.drmohammed.antiporn.provisioning.coach.overlay.CoachActionExecutor
import com.drmohammed.antiporn.provisioning.coach.pip.CoachPipController
import com.drmohammed.antiporn.provisioning.coach.ui.ActivationCoachWizardBridge
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.AdbSecondaryUserInspector
import com.drmohammed.antiporn.provisioning.engine.BlockingSecondaryUser
import com.drmohammed.antiporn.provisioning.engine.CancelRequestResult
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.engine.DiscoveryAccessPolicy
import com.drmohammed.antiporn.provisioning.engine.LedgerReadResult
import com.drmohammed.antiporn.provisioning.engine.LocalNetworkPermissionHelper
import com.drmohammed.antiporn.provisioning.engine.NotificationBlockReason
import com.drmohammed.antiporn.provisioning.engine.NotificationDiagnosticSnapshot
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.OemPermissionType
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.engine.ProvisioningAckStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningFreezeRecoveryStore
import com.drmohammed.antiporn.provisioning.engine.ProvisioningNotificationHealthChecker
import com.drmohammed.antiporn.provisioning.engine.ProvisioningWifiWatcher
import com.drmohammed.antiporn.provisioning.engine.UserRemovalTargetSnapshot
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.hasActiveOrPendingDialog
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.guide.FeatureGuideBottomSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

/**
 * Onboarding Setup Wizard for non-technical users to grant Device Owner permission
 * directly from the device with minimum friction.
 * Delegates view binding and dual-layout mirroring to [ProvisioningWizardViewBinder].
 */
class ProvisioningWizardActivity : AppCompatActivity() {

    private val viewModel: ProvisioningWizardViewModel by viewModel()
    private val coachStateStore: ActivationCoachStateStore by inject()
    private val coachRepository: ActivationCoachRepository by inject()
    private val coachBridge by lazy {
        ActivationCoachWizardBridge(this, coachStateStore, coachRepository) {
            viewBinder.focusPairingCodeInput()
        }
    }
    private val coachPipController by lazy {
        CoachPipController(this, coachStateStore, findViewById(R.id.layoutCoachPip))
    }
    private val viewBinder = ProvisioningWizardViewBinder()
    private val outcomeDialogs = ProvisioningOutcomeDialogCoordinator()
    private val recoveryCoordinator = ProvisioningRecoveryCoordinator()
    private val postSuccessHandler = ProvisioningPostSuccessHandler(
        onClearOutcomeDialogs = { outcomeDialogs.clearAll() }
    )

    private var isWifiValid = false
    private var hasAutoLaunchedAdjacent = false
    private var hasPromptedLocalNetworkPerm = false
    private var pendingLaunchWirelessDebuggingAfterPerm = false
    private var autoDiscoveryEscalationJob: Job? = null
    private var dangerAckCheckJob: Job? = null
    private var lastNotifDiagnostic: NotificationDiagnosticSnapshot? = null
    private var lastLoggedDisabledReasonKey: String? = null

    private val wifiWatcher by lazy {
        ProvisioningWifiWatcher(this) { isConnected -> onWifiStateChanged(isConnected) }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (LocalNetworkPermissionHelper.isGranted(this)) {
            if (isGranted) AdbPairingNotificationService.start(this)
        } else if (!hasPromptedLocalNetworkPerm) {
            launchLocalNetworkPermissionIfNeeded()
        }
        refreshNotificationHealthBanner()
    }

    private val localNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            val needsRecoveryAdb = recoveryCoordinator.hasPendingFreezeRecovery ||
                ProvisioningFreezeRecoveryStore.readPendingLedgerResult(this) !is LedgerReadResult.Empty
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (!ProtectionEngine.isDeviceOwner(this) || needsRecoveryAdb)) {
                AdbPairingNotificationService.start(this)
            }
        } else {
            showLocalNetworkPermissionDeniedFeedback()
        }
        syncAutoDiscoveryEscalation(viewModel.uiState.value)
        if (pendingLaunchWirelessDebuggingAfterPerm) {
            pendingLaunchWirelessDebuggingAfterPerm = false
            openWirelessDebuggingSettingsNow()
        }
    }

    private fun launchLocalNetworkPermissionIfNeeded(launchWirelessAfter: Boolean = false): Boolean {
        val permission = LocalNetworkPermissionHelper.requiredPermission(this) ?: return false
        hasPromptedLocalNetworkPerm = true
        if (launchWirelessAfter) pendingLaunchWirelessDebuggingAfterPerm = true
        return try {
            localNetworkPermissionLauncher.launch(permission)
            true
        } catch (e: Exception) {
            if (launchWirelessAfter) pendingLaunchWirelessDebuggingAfterPerm = false
            Timber.tag(TAG).w(e, "Failed launching local network permission prompt: $permission")
            false
        }
    }

    private fun showLocalNetworkPermissionDeniedFeedback() {
        val anchor = findViewById<android.view.View>(R.id.layoutWizardContent) ?: return
        HisnFeedback.show(
            anchorContainer = anchor,
            messageRes = R.string.provisioning_local_network_perm_denied,
            severity = HisnFeedback.Severity.WARNING,
            actionTextRes = R.string.provisioning_open_app_settings,
            onAction = { openAppSettings() }
        )
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", packageName, null)
                )
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening app details settings for local network permission")
            findViewById<android.view.View>(R.id.layoutWizardContent)?.let { anchor ->
                HisnFeedback.show(
                    anchorContainer = anchor,
                    messageRes = R.string.toast_open_settings_failed,
                    severity = HisnFeedback.Severity.ERROR
                )
            }
        }
    }

    private val provisioningReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                DeviceOwnerPromoter.ACTION_CONNECT_DISCOVERY_ATTEMPT -> {
                    if (WirelessAdbFlowMode.fromIntentOrNull(intent) == WirelessAdbFlowMode.SILENT_PERMISSION_UPGRADE) return
                    viewModel.setConnectDiscoveryAttempt(intent.getIntExtra(DeviceOwnerPromoter.EXTRA_CONNECT_DISCOVERY_ATTEMPT, 0))
                }
                AdbPairingNotificationService.ACTION_FGS_START_FAILED -> {
                    if (isFinishing || isDestroyed) return
                    val msg = intent.getStringExtra(AdbPairingNotificationService.EXTRA_FGS_ERROR_MESSAGE)
                        ?: getString(R.string.provisioning_fgs_start_failed)
                    Toast.makeText(this@ProvisioningWizardActivity, msg, Toast.LENGTH_LONG).show()
                }
                AdbPairingNotificationService.ACTION_PORTS_DISCOVERED -> {
                    val pairingPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_PAIRING_PORT, 0)
                    val connPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, 0)
                    val unsubmittedCount = intent.getIntExtra(
                        AdbPairingNotificationService.EXTRA_UNSUBMITTED_CAPTURE_COUNT,
                        -1
                    )
                    viewModel.updateDiscoveredPorts(
                        pairingPort = pairingPort,
                        connectPort = connPort,
                        unsubmittedCaptureCount = unsubmittedCount.takeIf { it >= 0 },
                        connectServiceLost = intent.getBooleanExtra(AdbPairingNotificationService.EXTRA_CONNECT_SERVICE_LOST, false)
                    )
                    syncCoachState()
                }
                PairingCodeReceiver.ACTION_PROVISIONING_RESULT -> {
                    if (WirelessAdbFlowMode.fromIntentOrNull(intent) != WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING) return
                    viewModel.setConnectDiscoveryAttempt(0)
                    if (isFinishing || isDestroyed) return
                    if (intent.getBooleanExtra(PairingCodeReceiver.EXTRA_SUCCESS, false)) {
                        viewModel.setPendingBlockingUsersJson(null)
                        val partialMsg = intent.getStringExtra(AdbPairingOutcomeDispatcher.EXTRA_PARTIAL_SUCCESS_MESSAGE)
                        if (!partialMsg.isNullOrBlank()) onProvisioningPartialSuccess(partialMsg, intent.getBooleanExtra(AdbPairingOutcomeDispatcher.EXTRA_MISSING_WSS, false))
                        else onProvisioningSuccessful()
                    } else {
                        val blockingJson = intent.getStringExtra(PairingCodeReceiver.EXTRA_BLOCKING_USERS_JSON)
                        val connPort = intent.getIntExtra(AdbPairingNotificationService.EXTRA_CONNECT_PORT, 0)
                        viewModel.updateConnectPort(connPort)
                        val blockingUsers = BlockingSecondaryUser.listFromJson(blockingJson)
                        val oemType = intent.getStringExtra(PairingCodeReceiver.EXTRA_OEM_PERMISSION_TYPE)
                            ?.let { runCatching { OemPermissionType.valueOf(it) }.getOrNull() }
                        val accountsPayload = BlockingAccountsPayload.fromJson(
                            intent.getStringExtra(PairingCodeReceiver.EXTRA_BLOCKING_ACCOUNTS_JSON)
                        )
                        val error = intent.getStringExtra(PairingCodeReceiver.EXTRA_ERROR_MESSAGE)
                        if (intent.getBooleanExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, false)) {
                            viewModel.enterConnectRecovery()
                            return
                        }
                        viewModel.onExternalBroadcastFailureWithOutcome(blockingUsers, oemType, accountsPayload, error)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_provisioning_wizard)

        viewBinder.bindViews(
            activity = this,
            onCodeChanged = ::validateInputs,
            onManualPortsChanged = { pairingPort, connectPort ->
                viewModel.updateManualPorts(pairingPort, connectPort)
                validateInputs()
            },
            onManualPortErrorsChanged = { pairingInvalid, connectInvalid ->
                viewModel.updateManualPortValidation(pairingInvalid, connectInvalid)
                validateInputs()
            },
            onBeforeOpenPermissionMonitor = {
                coachBridge.onLeavingToSettings { coachPipController.armForSettingsLaunch() }
            }
        )
        setupFragmentResultListeners()
        setupListeners()
        observeViewModel()
        viewBinder.setupOemGuidance(this)
        viewModel.warmProfileAndPreFlight(this)
        viewBinder.setupLegacyPureSite()
        coachBridge.bindHeaderChip(findViewById(R.id.chipCoachBubble))
        coachPipController.registerReceivers()

        if (isSplitScreenMode()) handleMultiWindowChange(true)
        if (savedInstanceState != null) {
            hasAutoLaunchedAdjacent = savedInstanceState.getBoolean(KEY_HAS_AUTO_LAUNCHED_ADJACENT, false)
            hasPromptedLocalNetworkPerm = savedInstanceState.getBoolean(KEY_HAS_PROMPTED_LOCAL_NETWORK_PERM, false)
            pendingLaunchWirelessDebuggingAfterPerm = savedInstanceState.getBoolean(KEY_PENDING_LAUNCH_WIRELESS_DEBUGGING, false)
            postSuccessHandler.restoreState(savedInstanceState)
            if (savedInstanceState.getBoolean(KEY_AUTO_DISCOVERY_EXHAUSTED, false)) viewModel.setAutoDiscoveryExhausted(true)
            if (savedInstanceState.getBoolean(KEY_MANUAL_PORT_EXPANDED, false)) viewModel.setManualPortExpanded(true)
            if (savedInstanceState.getBoolean(KEY_MANUAL_SECTION_EXPANDED, false)) viewBinder.setManualSectionExpanded(true)
            viewModel.restoreChecklistFlags(
                oemUnknownAcknowledged = savedInstanceState.getBoolean(KEY_OEM_UNKNOWN_ACK, false),
                alternativeMethodsExpanded = savedInstanceState.getBoolean(KEY_ALTERNATIVES_EXPANDED, false)
            )
            recoveryCoordinator.restoreState(savedInstanceState)
            outcomeDialogs.restoreState(savedInstanceState, this, ::executeRetryAlreadyPaired, coachBridge::askAiForError)
            // Fields set saveEnabled="false"; clear stale invalid-input flags after recreation
            // so blank/restored manual port boxes match ViewModel state.
            viewModel.updateManualPortValidation(pairingInvalid = false, connectInvalid = false)
        }

        val restoredJson = savedInstanceState?.getString(KEY_PENDING_BLOCKING_USERS_JSON) ?: viewModel.uiState.value.pendingBlockingUsersJson
        if (!restoredJson.isNullOrBlank()) {
            BlockingSecondaryUser.listFromJson(restoredJson).takeIf { it.isNotEmpty() }?.let(::showBlockingSecondaryUsersDialog)
        }
        if (savedInstanceState == null) {
            val appCtx = applicationContext ?: this
            val devOpts = isDevOptionsEnabled()
            val notifTag = ProvisioningNotificationHealthChecker.inspect(this).readinessTag()
            val targetSdk = appCtx.applicationInfo?.targetSdkVersion ?: 0
            val localNetPermStatus = LocalNetworkPermissionHelper.policyStatus(appCtx).name
            lifecycleScope.launch(Dispatchers.IO) {
                val hasConflict = OemProvisioningHelper.hasConflictingProfile(appCtx)
                coachBridge.updateConflictProfile(hasConflict)
                BlackBoxRecorder.recordPairing(
                    context = appCtx,
                    action = "WIZARD_OPENED",
                    isSuccess = true,
                    details = "schema=v2, flow=DEVICE_OWNER_PROVISIONING, sdk=${Build.VERSION.SDK_INT}, targetSdk=$targetSdk, samsung=${OemProvisioningHelper.isSamsung()}, conflictProfile=$hasConflict, devOpts=$devOpts, notif=$notifTag, localNetPerm=$localNetPermStatus"
                )
            }
            if (intent?.getBooleanExtra(EXTRA_REQUIRE_DANGER_ACK, false) == true) {
                intent?.removeExtra(EXTRA_REQUIRE_DANGER_ACK)
                ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_NONE) {}
            }
            handleBlockingUsersIntentExtra(intent)
            consumeOutcomeIntentExtras(intent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                coachBridge.onWizardEntered()
            }
            if (intent?.getBooleanExtra(CoachActionExecutor.EXTRA_OPEN_SPLIT_GUIDE, false) == true) {
                intent?.removeExtra(CoachActionExecutor.EXTRA_OPEN_SPLIT_GUIDE)
                onSplitScreenRequested()
            }
            handleManualEntryIntentExtras(intent)
        }
    }

    private fun handleManualEntryIntentExtras(targetIntent: Intent?) {
        if (targetIntent == null) return
        if (targetIntent.getBooleanExtra(EXTRA_OPEN_CONNECT_PORT, false) ||
            targetIntent.getBooleanExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY, false)
        ) {
            targetIntent.removeExtra(EXTRA_OPEN_CONNECT_PORT)
            targetIntent.removeExtra(PairingCodeReceiver.EXTRA_CONNECT_PORT_RECOVERY)
            viewModel.enterConnectRecovery()
            viewBinder.setManualSectionExpanded(true)
            viewBinder.focusConnectPortInput()
            return
        }
        if (targetIntent.getBooleanExtra(EXTRA_OPEN_MANUAL_ENTRY, false)) {
            targetIntent.removeExtra(EXTRA_OPEN_MANUAL_ENTRY)
            viewModel.setManualPortExpanded(true)
            viewBinder.setManualSectionExpanded(true)
            viewBinder.focusPairingPortInput()
        }
    }

    private fun consumeOutcomeIntentExtras(targetIntent: Intent?) {
        val partialMsg = targetIntent?.getStringExtra(AdbPairingOutcomeDispatcher.EXTRA_PARTIAL_SUCCESS_MESSAGE)
        if (!partialMsg.isNullOrBlank()) {
            val missingWss = targetIntent.getBooleanExtra(AdbPairingOutcomeDispatcher.EXTRA_MISSING_WSS, false)
            targetIntent.removeExtra(AdbPairingOutcomeDispatcher.EXTRA_PARTIAL_SUCCESS_MESSAGE)
            targetIntent.removeExtra(AdbPairingOutcomeDispatcher.EXTRA_MISSING_WSS)
            onProvisioningPartialSuccess(message = partialMsg, missingWriteSecureSettings = missingWss)
            return
        }
        outcomeDialogs.consumeIntentExtras(
            targetIntent, this,
            onRequireDangerAck = { ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_NONE) {} },
            onRetryAlreadyPaired = ::executeRetryAlreadyPaired,
            onRecoveryRequested = {
                recoveryCoordinator.markRequestedFromIntent()
                checkAndShowRecoveryDialogIfNeeded()
            },
            onAskAiForError = coachBridge::askAiForError
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = viewModel.uiState.value
        state.pendingBlockingUsersJson?.let {
            outState.putString(KEY_PENDING_BLOCKING_USERS_JSON, it)
        }
        outState.putBoolean(KEY_AUTO_DISCOVERY_EXHAUSTED, state.isAutoDiscoveryExhausted)
        outState.putBoolean(KEY_MANUAL_PORT_EXPANDED, state.isManualPortExpanded)
        outState.putBoolean(KEY_MANUAL_SECTION_EXPANDED, viewBinder.isManualSectionExpanded())
        outState.putBoolean(KEY_OEM_UNKNOWN_ACK, state.isOemUnknownAcknowledged)
        outState.putBoolean(KEY_ALTERNATIVES_EXPANDED, state.isAlternativeMethodsExpanded)
        outState.putBoolean(KEY_HAS_AUTO_LAUNCHED_ADJACENT, hasAutoLaunchedAdjacent)
        outState.putBoolean(KEY_HAS_PROMPTED_LOCAL_NETWORK_PERM, hasPromptedLocalNetworkPerm)
        outState.putBoolean(KEY_PENDING_LAUNCH_WIRELESS_DEBUGGING, pendingLaunchWirelessDebuggingAfterPerm)
        postSuccessHandler.saveState(outState)
        outcomeDialogs.saveState(outState)
        recoveryCoordinator.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_REQUIRE_DANGER_ACK, false)) {
            intent.removeExtra(EXTRA_REQUIRE_DANGER_ACK)
            ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_NONE) {}
        }
        handleBlockingUsersIntentExtra(intent)
        consumeOutcomeIntentExtras(intent)
        if (intent.getBooleanExtra(CoachActionExecutor.EXTRA_OPEN_SPLIT_GUIDE, false)) {
            intent.removeExtra(CoachActionExecutor.EXTRA_OPEN_SPLIT_GUIDE)
            onSplitScreenRequested()
        }
        handleManualEntryIntentExtras(intent)
    }

    private fun handleBlockingUsersIntentExtra(targetIntent: Intent?) {
        val extraConnPort = targetIntent?.getIntExtra(EXTRA_CONNECT_PORT, 0) ?: 0
        if (extraConnPort > 0) {
            viewModel.updateConnectPort(extraConnPort)
            targetIntent?.removeExtra(EXTRA_CONNECT_PORT)
        }
        val usersJson = targetIntent?.getStringExtra(EXTRA_BLOCKING_USERS_JSON)
        if (!usersJson.isNullOrBlank()) {
            targetIntent.removeExtra(EXTRA_BLOCKING_USERS_JSON)
            BlockingSecondaryUser.listFromJson(usersJson).takeIf { it.isNotEmpty() }?.let(::showBlockingSecondaryUsersDialog)
        }
    }

    private fun setupListeners() {
        viewBinder.bindListeners(
            WizardClickCallbacks(
                onConnectWifi = ::openWifiSettings,
                onOpenDevOptions = ::onOpenDevOptionsClicked,
                onFixNotificationSettings = ::onFixNotificationSettingsClicked,
                onSplitScreenRequested = ::onSplitScreenRequested,
                onDismissSplitScreenEscalation = { viewModel.dismissSplitScreenEscalation() },
                onToggleManualPorts = {
                    viewModel.setManualPortExpanded(!viewModel.uiState.value.isManualPortExpanded)
                },
                onPairAndActivate = { code ->
                    if (viewModel.uiState.value.isConnectRecovery || viewModel.uiState.value.resumeConnectDiscoveryAttempt != null) executeRetryAlreadyPaired()
                    else onPairAndActivateClicked(code)
                },
                onFastPathAction = {
                    val s = viewModel.uiState.value
                    val opState = viewModel.operationState.value
                    val decision = viewBinder.evaluateDecision(
                        state = s.copy(isPromoting = isOperationBusy(s, opState)),
                        opState = opState,
                        isWifiValid = isWifiValid,
                        hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
                    )
                    if (!decision.isBusy && decision.fastPathEnabled) {
                        when (decision.fastPathMode) {
                            FastPathActionMode.TRY_CONNECT -> executeRetryAlreadyPaired()
                            FastPathActionMode.OPEN_WIRELESS_DEBUGGING,
                            FastPathActionMode.OPEN_DEV_OPTIONS -> onOpenDevOptionsClicked(requireWifi = false)
                            FastPathActionMode.HIDDEN -> Unit
                        }
                    }
                },
                onFastPathManualPort = {
                    viewModel.setManualPortExpanded(true)
                    viewBinder.setManualSectionExpanded(true)
                    viewBinder.focusConnectPortInput()
                },
                onCancelOperation = { operationId ->
                    val cancelResult = viewModel.requestCancelActiveOperation(operationId)
                    if (cancelResult is CancelRequestResult.Cancelled) {
                        findViewById<android.view.View>(R.id.layoutWizardContent)?.let { anchor ->
                            HisnFeedback.show(
                                anchorContainer = anchor,
                                messageRes = R.string.provisioning_cancel_requested,
                                severity = HisnFeedback.Severity.INFO
                            )
                        }
                    }
                },
                onTestHeadsUpNotification = ::onTestHeadsUpNotificationClicked,
                onAcknowledgeUnknownOemStep = { viewModel.acknowledgeUnknownOemStep() },
                onToggleAlternativeMethods = { viewModel.toggleAlternativeMethods() },
                onNavigateBack = ::onNavigateBackClicked
            )
        )
    }

    private fun onNavigateBackClicked() {
        if (isTaskRoot) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
            finish()
        } else {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun onTestHeadsUpNotificationClicked() {
        val sent = ProvisioningNotificationHealthChecker.sendTestHeadsUpNotification(this)
        val msgRes = if (sent) R.string.provisioning_toast_test_heads_up_sent
        else R.string.provisioning_toast_test_heads_up_failed
        Toast.makeText(this, msgRes, Toast.LENGTH_SHORT).show()
    }

    private fun openWifiSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            else Intent(Settings.ACTION_WIFI_SETTINGS)
            startActivity(intent)
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            catch (_: Exception) { Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun onOpenDevOptionsClicked(requireWifi: Boolean = true) {
        if (requireWifi && !isWifiValid) {
            Toast.makeText(this, R.string.provisioning_wifi_required_title, Toast.LENGTH_SHORT).show()
            return
        }
        ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_DEV_OPTIONS) {
            if (!isDevOptionsEnabled()) {
                showEnableDevOptionsDialog()
            } else {
                coachBridge.onLeavingToSettings { coachPipController.armForSettingsLaunch() }
                launchWirelessDebuggingScreen()
            }
        }
    }

    private fun onPairAndActivateClicked(code: String) {
        val state = viewModel.uiState.value
        val opState = viewModel.operationState.value
        val decision = viewBinder.evaluateDecision(
            state = state.copy(isPromoting = isOperationBusy(state, opState)),
            opState = opState,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
        )
        if (!decision.primaryActionEnabled) {
            val reasonRes = ActivationActionUiStrings.disabledReasonMessage(
                decision.primaryDisabledReason,
                opState.stage
            ) ?: R.string.provisioning_input_label
            findViewById<android.view.View>(R.id.layoutWizardContent)?.let { anchor ->
                HisnFeedback.show(
                    anchorContainer = anchor,
                    messageRes = reasonRes,
                    severity = HisnFeedback.Severity.WARNING
                )
            }
            return
        }
        val normalizedCode = decision.validation.codeResult.validCodeOrNull ?: code
        ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_PAIR, normalizedCode) {
            executePairingAndPromotion(normalizedCode)
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    coachStateStore.state.collect { coachState ->
                        coachPipController.render(coachState)
                    }
                }
                launch {
                    viewModel.operationState.collect { opState ->
                        val uiState = viewModel.uiState.value
                        val effectiveState = uiState.copy(isPromoting = isOperationBusy(uiState, opState))
                        viewBinder.renderPromotionUi(
                            context = this@ProvisioningWizardActivity,
                            state = effectiveState,
                            opState = opState,
                            isWifiValid = isWifiValid,
                            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
                        )
                        applyChecklistPlan(effectiveState, opState)
                        syncAutoDiscoveryEscalation(effectiveState, opState)
                        validateInputs(uiState, opState)
                    }
                }
                launch {
                    viewModel.uiState.collect { state ->
                        val opState = viewModel.operationState.value
                        val effectiveState = state.copy(isPromoting = isOperationBusy(state, opState))
                        viewBinder.renderPromotionUi(
                            context = this@ProvisioningWizardActivity,
                            state = effectiveState,
                            opState = opState,
                            isWifiValid = isWifiValid,
                            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
                        )
                        applyChecklistPlan(effectiveState, opState)
                        syncAutoDiscoveryEscalation(effectiveState, opState)
                        validateInputs(state, opState)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        if (isFinishing || isDestroyed) return@collect
                        when (event) {
                            is ProvisioningWizardEvent.PromotionSucceeded -> onProvisioningSuccessful()
                            is ProvisioningWizardEvent.PromotionPartialSuccess -> onProvisioningPartialSuccess(event.message, event.missingWriteSecureSettings)
                            is ProvisioningWizardEvent.SecondaryUsersBlocking -> showBlockingSecondaryUsersDialog(event.users)
                            is ProvisioningWizardEvent.OemPermissionRequired -> {
                                outcomeDialogs.showOemPermission(this@ProvisioningWizardActivity, event.oemType, ::executeRetryAlreadyPaired, coachBridge::askAiForError)
                            }
                            is ProvisioningWizardEvent.AccountsBlocking -> {
                                outcomeDialogs.showAccountsBlocking(this@ProvisioningWizardActivity, event.payload, ::executeRetryAlreadyPaired, coachBridge::askAiForError)
                            }
                            is ProvisioningWizardEvent.PromotionFailed -> {
                                val reason = event.message.ifBlank { getString(R.string.provisioning_error_unknown) }
                                val msg = getString(R.string.toast_provisioning_failed, reason)
                                checkAndShowRecoveryDialogIfNeeded()
                                coachBridge.notifyErrorWithAiOption(CoachErrorCode.PAIRING_FAILED, msg, recoveryCoordinator.hasPendingFreezeRecovery)
                            }
                            is ProvisioningWizardEvent.UnexpectedError -> {
                                Timber.tag(TAG).w("Unexpected provisioning error (%s): %s", event.className, event.message)
                                val msg = getString(
                                    R.string.toast_provisioning_failed,
                                    getString(R.string.provisioning_error_unknown)
                                )
                                checkAndShowRecoveryDialogIfNeeded()
                                coachBridge.notifyErrorWithAiOption(CoachErrorCode.CONNECT_TIMEOUT, msg, recoveryCoordinator.hasPendingFreezeRecovery)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun executePairingAndPromotion(code: String) {
        val state = viewModel.uiState.value
        val decision = viewBinder.evaluateDecision(
            state = state,
            opState = viewModel.operationState.value,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
        )
        val pairingPortSource = when {
            decision.validation.isEffectivePairingPortManual -> "MANUAL"
            state.discoveredPairingPort > 0 -> "MDNS"
            else -> "NONE"
        }
        val connectPortSource = when {
            decision.validation.isEffectiveConnectPortManual -> "MANUAL"
            state.discoveredConnectPort > 0 -> "MDNS"
            else -> "NONE"
        }
        BlackBoxRecorder.recordPairing(
            context = this,
            action = "PAIR_SUBMITTED",
            isSuccess = true,
            details = "schema=v2, flow=DEVICE_OWNER_PROVISIONING, pairingPortSource=$pairingPortSource, connectPortSource=$connectPortSource, pairPortAvailable=${decision.validation.effectivePairingPort > 0}, connectPortAvailable=${decision.validation.effectiveConnectPort > 0}"
        )
        AdbPairingNotificationService.resetUnsubmittedCaptureCount()
        viewModel.startPairingAndPromotion(code)
    }

    private fun setupFragmentResultListeners() {
        supportFragmentManager.setFragmentResultListener(
            BlockingSecondaryUsersDialogFragment.REQUEST_KEY,
            this
        ) { _, bundle ->
            when (bundle.getString(BlockingSecondaryUsersDialogFragment.RESULT_ACTION)) {
                BlockingSecondaryUsersDialogFragment.ACTION_OPEN_SETTINGS -> {
                    val users = BlockingSecondaryUser.listFromJson(
                        bundle.getString(BlockingSecondaryUsersDialogFragment.RESULT_USERS_JSON)
                    )
                    try {
                        startActivity(AdbSecondaryUserInspector.resolveSettingsIntentForUsers(this, users))
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed opening settings for blocking secondary users")
                        Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                    }
                }
                BlockingSecondaryUsersDialogFragment.ACTION_CONFIRM -> {
                    ProvisioningAckStore.recordAck(this)
                    val approvedUserIds = bundle.getIntArray(BlockingSecondaryUsersDialogFragment.RESULT_USER_IDS)
                        ?.toSet()
                        ?: emptySet()
                    val snapshots = UserRemovalTargetSnapshot.mapFromJson(
                        bundle.getString(BlockingSecondaryUsersDialogFragment.RESULT_USER_SNAPSHOTS_JSON)
                    )
                    executeRemoveSecondaryUsersAndPromote(approvedUserIds, snapshots)
                }
                BlockingSecondaryUsersDialogFragment.ACTION_CANCEL -> viewModel.setPendingBlockingUsersJson(null)
            }
        }

        supportFragmentManager.setFragmentResultListener(
            DangerPrivateSpaceDialogFragment.REQUEST_KEY,
            this
        ) { _, bundle ->
            when (bundle.getString(DangerPrivateSpaceDialogFragment.RESULT_ACTION)) {
                DangerPrivateSpaceDialogFragment.ACTION_PROCEED -> {
                    ProvisioningAckStore.recordAck(this)
                    AdbPairingNotificationService.refreshNotificationState(this)
                    val pendingCode = viewModel.pendingPairingCodeForAck
                    viewModel.pendingPairingCodeForAck = null
                    when (bundle.getString(DangerPrivateSpaceDialogFragment.RESULT_ACTION_TYPE)) {
                        DANGER_ACTION_DEV_OPTIONS -> {
                            if (!isDevOptionsEnabled()) showEnableDevOptionsDialog() else launchWirelessDebuggingScreen()
                        }
                        DANGER_ACTION_ADJACENT -> launchAdjacentDevSettings()
                        DANGER_ACTION_SPLIT_GUIDE -> SplitScreenGuideDialogHelper.show(this)
                        DANGER_ACTION_RETRY_PAIRED -> {
                            val s = viewModel.uiState.value
                            val opState = viewModel.operationState.value
                            val decision = viewBinder.evaluateDecision(
                                state = s.copy(isPromoting = isOperationBusy(s, opState)),
                                opState = opState,
                                isWifiValid = isWifiValid,
                                hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
                            )
                            val allowed = if (s.isConnectRecovery || s.resumeConnectDiscoveryAttempt != null) {
                                decision.primaryActionEnabled
                            } else {
                                decision.fastPathEnabled && decision.fastPathMode == FastPathActionMode.TRY_CONNECT
                            }
                            if (allowed) doExecuteRetryAlreadyPaired()
                        }
                        DANGER_ACTION_PAIR -> {
                            val s = viewModel.uiState.value
                            val opState = viewModel.operationState.value
                            val fallbackCode = viewBinder.currentPairingCode().ifBlank { pendingCode.orEmpty() }
                            val decision = viewBinder.evaluateDecision(
                                state = s.copy(isPromoting = isOperationBusy(s, opState)),
                                opState = opState,
                                isWifiValid = isWifiValid,
                                hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery,
                                rawPairingCodeOverride = fallbackCode
                            )
                            val code = decision.validation.codeResult.validCodeOrNull
                            if (decision.primaryActionEnabled && code != null) {
                                executePairingAndPromotion(code)
                            } else if (code == null) {
                                HisnFeedback.show(
                                    findViewById(android.R.id.content),
                                    R.string.provisioning_disabled_enter_code,
                                    HisnFeedback.Severity.INFO
                                )
                                viewBinder.focusPairingCodeInput()
                            }
                        }
                    }
                }
                DangerPrivateSpaceDialogFragment.ACTION_CLEARED_PROFILE -> {
                    viewModel.pendingPairingCodeForAck = null
                    viewBinder.setupOemGuidance(this)
                }
                DangerPrivateSpaceDialogFragment.ACTION_CANCEL -> {
                    viewModel.pendingPairingCodeForAck = null
                    ProvisioningAckStore.clearAck(this)
                }
            }
        }

        supportFragmentManager.setFragmentResultListener(REQ_ENABLE_DEV_OPTIONS, this) { _, bundle ->
            if (bundle.getString(ConfirmActionDialogFragment.RESULT_BUTTON) == ConfirmActionDialogFragment.BUTTON_POSITIVE) {
                coachBridge.onLeavingToSettings { coachPipController.armForSettingsLaunch() }
                try { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }) }
                catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed opening device info settings, falling back to general settings")
                    try { startActivity(Intent(Settings.ACTION_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }) }
                    catch (fallbackEx: Exception) {
                        Timber.tag(TAG).w(fallbackEx, "Failed opening settings for dev options")
                        Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        postSuccessHandler.registerResultListeners(this)

        supportFragmentManager.setFragmentResultListener(
            SplitScreenGuideDialogHelper.REQ_SPLIT_SCREEN_GUIDE,
            this
        ) { _, bundle ->
            val action = bundle.getString(FeatureGuideBottomSheet.RESULT_ACTION)
            if (action == FeatureGuideBottomSheet.ACTION_SECONDARY) {
                if (!isDevOptionsEnabled()) showEnableDevOptionsDialog() else launchWirelessDebuggingScreen()
            }
        }
    }

    private fun showBlockingSecondaryUsersDialog(users: List<BlockingSecondaryUser>) {
        if (isFinishing || isDestroyed || users.isEmpty()) return
        if (supportFragmentManager.hasActiveOrPendingDialog(BlockingSecondaryUsersDialogFragment.TAG)) return
        viewModel.setPendingBlockingUsersJson(BlockingSecondaryUser.listToIpcSummaryJson(users))
        val shown = supportFragmentManager.showSafely(BlockingSecondaryUsersDialogFragment.TAG) {
            BlockingSecondaryUsersDialogFragment.newInstance(users)
        }
        if (shown && AdbPairingNotificationService.pendingStickyOutcome is AdbPairingNotificationService.StickyOutcomePayload.BlockingUsers) {
            AdbPairingNotificationService.pendingStickyOutcome = null
        } else if (!shown) {
            Timber.tag(TAG).w("Deferred BlockingSecondaryUsersDialogFragment because FragmentManager could not commit")
        }
    }

    private fun executeRemoveSecondaryUsersAndPromote(
        approvedUserIds: Set<Int>,
        expectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap()
    ) {
        AdbPairingNotificationService.clearStickyOutcome(this, suppressReprompt = true)
        AdbPairingNotificationService.resetUnsubmittedCaptureCount()
        viewModel.startRemoveSecondaryUsersAndPromote(approvedUserIds, expectedSnapshots)
    }

    private fun executeRetryAlreadyPaired() {
        if (isOperationBusy()) {
            Toast.makeText(this, R.string.provisioning_error_already_in_progress, Toast.LENGTH_SHORT).show()
            return
        }
        // N09: Check/open danger ack dialog before retry so an expired ack never fails silently.
        ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_RETRY_PAIRED) {
            doExecuteRetryAlreadyPaired()
        }
    }

    private fun doExecuteRetryAlreadyPaired() {
        if (isOperationBusy()) {
            Toast.makeText(this, R.string.provisioning_error_already_in_progress, Toast.LENGTH_SHORT).show()
            return
        }
        outcomeDialogs.clearAll()
        AdbPairingNotificationService.clearStickyOutcome(this, suppressReprompt = true)
        AdbPairingNotificationService.resetUnsubmittedCaptureCount()
        viewModel.retryAlreadyPaired()
    }

    private fun setPromotionButtonsBusy(textRes: Int?) {
        viewBinder.setPromotionButtonsBusy(textRes)
        if (textRes == null) validateInputs()
    }

    private fun checkAndShowRecoveryDialogIfNeeded() {
        recoveryCoordinator.checkAndShowIfNeeded(
            activity = this,
            canShowDialog = ::canShowRecoveryDialog,
            discoveredConnectPort = { viewModel.uiState.value.effectiveConnectPort() },
            onBusyChanged = ::setPromotionButtonsBusy,
            onValidationNeeded = ::validateInputs,
            onDeviceOwnerConfirmed = ::onProvisioningSuccessful,
            onPartialSuccessMissingWss = ::onPartialSuccessMissingWss
        )
    }

    private fun canShowRecoveryDialog(): Boolean =
        !viewModel.uiState.value.isPromoting &&
            !recoveryCoordinator.isHealing &&
            !DeviceOwnerPromoter.isPromotionActive &&
            !outcomeDialogs.isAnyShowing() &&
            !postSuccessHandler.hasActiveOrPendingDialog(supportFragmentManager) &&
            !supportFragmentManager.hasActiveOrPendingDialog(DangerPrivateSpaceDialogFragment.TAG) &&
            !supportFragmentManager.hasActiveOrPendingDialog(BlockingSecondaryUsersDialogFragment.TAG) &&
            !supportFragmentManager.hasActiveOrPendingDialog(TAG_ENABLE_DEV_OPTIONS) &&
            !recoveryCoordinator.recoveryDialogDismissedByUser

    private fun ensureDangerAcknowledgedBeforeAction(
        actionType: String,
        pairingCode: String? = null,
        onReady: () -> Unit
    ) {
        if (ProvisioningAckStore.hasValidAck(this)) {
            onReady()
            return
        }
        if (dangerAckCheckJob?.isActive == true) return
        val appCtx = applicationContext ?: this
        dangerAckCheckJob = lifecycleScope.launch {
            try {
                val snapshot = OemProvisioningHelper.inspectPreActivationRisk(appCtx)
                if (isFinishing || isDestroyed) return@launch
                if (!snapshot.requiresDangerAck || ProvisioningAckStore.hasValidAck(this@ProvisioningWizardActivity)) {
                    onReady()
                    return@launch
                }
                if (supportFragmentManager.isStateSaved) return@launch
                BlackBoxRecorder.recordPairing(
                    context = this@ProvisioningWizardActivity,
                    action = "DANGER_DIALOG_SHOWN",
                    isSuccess = true,
                    details = "action=$actionType, conflictProfile=${snapshot.hasConflictingProfile}"
                )
                // N18: Hold pending pairing code in memory only, never in Fragment arguments/results Bundles.
                if (actionType == DANGER_ACTION_PAIR) {
                    viewModel.pendingPairingCodeForAck = pairingCode
                }
                val shown = supportFragmentManager.showSafely(DangerPrivateSpaceDialogFragment.TAG) {
                    DangerPrivateSpaceDialogFragment.newInstance(actionType, snapshot.dangerDialogCopy)
                }
                if (!shown) {
                    Timber.tag(TAG).w("Could not show DangerPrivateSpaceDialogFragment for action=%s", actionType)
                    if (actionType == DANGER_ACTION_PAIR) viewModel.pendingPairingCodeForAck = null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed inspecting pre-activation risk for action=%s", actionType)
            }
        }
    }

    private fun launchWirelessDebuggingScreen() {
        if (!LocalNetworkPermissionHelper.isGranted(this)) {
            if (!hasPromptedLocalNetworkPerm) {
                if (launchLocalNetworkPermissionIfNeeded(launchWirelessAfter = true)) return
            } else {
                showLocalNetworkPermissionDeniedFeedback()
            }
        }
        openWirelessDebuggingSettingsNow()
    }

    private fun openWirelessDebuggingSettingsNow() {
        coachBridge.onLeavingToSettings { coachPipController.armForSettingsLaunch() }
        OemDeveloperSettingNavigator.openWirelessDebuggingHighlighted(this)
    }

    private fun onWifiStateChanged(isValid: Boolean) {
        if (isFinishing || isDestroyed) return
        isWifiValid = isValid
        viewBinder.updateWifiWarning(isValid)
        applyChecklistPlan()
        syncAutoDiscoveryEscalation(viewModel.uiState.value)
        syncCoachState()
        validateInputs()
    }

    private fun syncAutoDiscoveryEscalation(
        state: ProvisioningWizardUiState,
        opState: ActivationOperationState = viewModel.operationState.value
    ) {
        val discoveryTerminallyStopped =
            DiscoveryAccessPolicy.isTerminalStopReason(opState.pairingDiscoveryStopReason) ||
                DiscoveryAccessPolicy.isTerminalStopReason(opState.connectDiscoveryStopReason)
        if (discoveryTerminallyStopped) {
            cancelAutoDiscoveryEscalation()
            viewModel.onDiscoveryTerminallyStopped()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            ProtectionEngine.isDeviceOwner(this) ||
            !isWifiValid ||
            state.discoveredPairingPort > 0 ||
            state.isAutoDiscoveryExhausted
        ) {
            cancelAutoDiscoveryEscalation()
            return
        }
        if (autoDiscoveryEscalationJob?.isActive == true) return
        autoDiscoveryEscalationJob = lifecycleScope.launch {
            delay(AUTO_REFRESH_MDNS_DELAY_MS)
            if (isWifiValid &&
                viewModel.uiState.value.discoveredPairingPort <= 0 &&
                LocalNetworkPermissionHelper.isGranted(this@ProvisioningWizardActivity)
            ) {
                AdbPairingNotificationService.refreshMdns(this@ProvisioningWizardActivity)
            }
            delay(MANUAL_FALLBACK_REVEAL_DELAY_MS)
            if (isWifiValid && viewModel.uiState.value.discoveredPairingPort <= 0) {
                viewModel.setAutoDiscoveryExhausted(true)
            }
        }
    }

    private fun cancelAutoDiscoveryEscalation() {
        autoDiscoveryEscalationJob?.cancel()
        autoDiscoveryEscalationJob = null
    }

    override fun onStart() {
        super.onStart()
        isForegroundActive = !isFinishing && !isDestroyed
        if (!viewModel.uiState.value.isPromoting &&
            !DeviceOwnerPromoter.isPromotionActive && !ProtectionEngine.isDeviceOwner(this)
        ) {
            viewModel.loadConnectRecoveryStateAsync(this)
        }
        val filter = IntentFilter().apply {
            addAction(AdbPairingNotificationService.ACTION_PORTS_DISCOVERED)
            addAction(PairingCodeReceiver.ACTION_PROVISIONING_RESULT)
            addAction(DeviceOwnerPromoter.ACTION_CONNECT_DISCOVERY_ATTEMPT)
            addAction(AdbPairingNotificationService.ACTION_FGS_START_FAILED)
        }
        ContextCompat.registerReceiver(this, provisioningReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val needsRecoveryAdb = recoveryCoordinator.hasPendingFreezeRecovery ||
            ProvisioningFreezeRecoveryStore.readPendingLedgerResult(this) !is LedgerReadResult.Empty
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (!ProtectionEngine.isDeviceOwner(this) || needsRecoveryAdb)) {
            val launchedNotifPerm = checkNotificationPermission()
            if (LocalNetworkPermissionHelper.isGranted(this)) {
                AdbPairingNotificationService.start(this)
            } else if (!launchedNotifPerm && !hasPromptedLocalNetworkPerm) {
                launchLocalNetworkPermissionIfNeeded()
            }
        }
        isWifiValid = wifiWatcher.isWifiConnectedAndValidated()
        viewBinder.updateWifiWarning(isWifiValid)
        wifiWatcher.startWatching()
        viewBinder.startOemSettingsObserver(
            activity = this,
            onOemSettingsChanged = { viewModel.warmProfileAndPreFlight(this) },
            onAdbWifiChanged = { viewModel.refreshPairingReadiness(this) }
        )
    }

    override fun onResume() {
        super.onResume()
        coachPipController.disarm()
        if (postSuccessHandler.pendingPostProvisionDisableDevDialog && !isFinishing && !isDestroyed) {
            postSuccessHandler.showPostProvisionDisableDevDialog(this)
            return
        }
        if (ProtectionEngine.isDeviceOwner(this) && !DeviceOwnerPromoter.isPromotionActive &&
            !viewModel.uiState.value.isPromoting && !recoveryCoordinator.isHealing
        ) {
            recoveryCoordinator.reconcileOnDeviceOwnerResume(
                activity = this,
                canShowDialog = ::canShowRecoveryDialog,
                discoveredConnectPort = { viewModel.uiState.value.effectiveConnectPort() },
                onConnectPortDiscovered = { viewModel.updateConnectPort(it) },
                onBusyChanged = ::setPromotionButtonsBusy,
                onValidationNeeded = ::validateInputs,
                onDeviceOwnerConfirmed = ::onProvisioningSuccessful,
                onPartialSuccessMissingWss = ::onPartialSuccessMissingWss
            )
            return
        }
        viewModel.updateDiscoveredPorts(
            AdbPairingNotificationService.capturedPairingPort,
            AdbPairingNotificationService.capturedConnectPort,
            connectServiceLost = AdbPairingNotificationService.capturedConnectPort <= 0
        )
        viewModel.updateUnsubmittedPortCaptureCount(AdbPairingNotificationService.unsubmittedPortCaptureCount)
        refreshNotificationHealthBanner()
        viewModel.refreshPairingReadiness(this)
        viewModel.warmProfileAndPreFlight(this)
        viewBinder.setupOemGuidance(this)
        viewBinder.updateDevOptionsStatus(
            this,
            isDevOptionsEnabled(),
            viewModel.uiState.value.effectivePairingPort() > 0,
            isWirelessStepDone = isDevOptionsEnabled() && viewModel.uiState.value.isWirelessDebuggingEnabled
        )
        val resumeState = viewModel.uiState.value
        val resumeOpState = viewModel.operationState.value
        val resumeDecision = viewBinder.evaluateDecision(
            state = resumeState.copy(isPromoting = isOperationBusy(resumeState, resumeOpState)),
            opState = resumeOpState,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
        )
        viewBinder.updateRadarUi(
            this,
            resumeState,
            isDiscoveryDenied = resumeDecision.isPairingDiscoveryDenied || resumeDecision.isConnectDiscoveryDenied,
            isDiscoveryUnavailable = resumeDecision.isDiscoveryUnavailable
        )
        applyChecklistPlan()
        validateInputs()
        outcomeDialogs.reconcilePendingStickyOutcome(
            activity = this,
            isLocalPromoting = viewModel.uiState.value.isPromoting,
            onConnectPortDiscovered = { viewModel.updateConnectPort(it) },
            onRetryAlreadyPaired = ::executeRetryAlreadyPaired,
            onBlockingUsers = ::showBlockingSecondaryUsersDialog,
            onAskAiForError = coachBridge::askAiForError
        )
        coachBridge.onResume()
        syncCoachState()
        checkAndShowRecoveryDialogIfNeeded()
        if (isSplitScreenMode()) handleMultiWindowChange(true)
    }

    private fun syncCoachState() {
        val wizState = viewModel.uiState.value
        val activePairingPort = wizState.effectivePairingPort()
        coachBridge.syncWizardState(
            isWifiConnected = isWifiValid,
            isDevOptionsEnabled = isDevOptionsEnabled(),
            notifReadinessTag = lastNotifDiagnostic?.readinessTag() ?: "READY",
            hasConflictingProfile = coachStateStore.state.value.hasConflictingProfile,
            isPromoting = wizState.isPromoting,
            isConnectRecovery = wizState.isConnectRecovery,
            hasPairingPort = activePairingPort > 0,
            pairingPort = activePairingPort,
            connectPort = wizState.effectiveConnectPort()
        )
    }

    private fun isSplitScreenMode(): Boolean = isInMultiWindowMode && !isInPictureInPictureMode

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        coachPipController.tryEnterPipOnUserLeave()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        coachPipController.onPictureInPictureModeChanged(isInPictureInPictureMode, findViewById(R.id.layoutWizardContent), null)
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        handleMultiWindowChange(isInMultiWindowMode && !isInPictureInPictureMode)
    }

    private fun refreshNotificationHealthBanner() {
        if (isFinishing || isDestroyed) return
        val snapshot = ProvisioningNotificationHealthChecker.inspect(this)
        lastNotifDiagnostic = snapshot
        viewBinder.updateNotificationHealth(this, snapshot.readiness, snapshot.isMobileDataAlwaysOn)
        applyChecklistPlan()
    }

    private fun applyChecklistPlan(
        state: ProvisioningWizardUiState = viewModel.uiState.value,
        opState: ActivationOperationState = viewModel.operationState.value
    ) {
        val isNotifReady = (lastNotifDiagnostic?.readiness ?: NotificationReadiness.Ready) is NotificationReadiness.Ready
        val isDiscoveryDeniedOrUnavailable =
            DiscoveryAccessPolicy.isTerminalStopReason(opState.pairingDiscoveryStopReason) ||
                DiscoveryAccessPolicy.isTerminalStopReason(opState.connectDiscoveryStopReason)
        val plan = WizardChecklistPlanner.plan(
            WizardChecklistInput(
                profile = state.activationProfile,
                isWifiConnected = isWifiValid,
                isDevOptionsEnabled = state.isDevOptionsEnabled,
                isWirelessDebuggingEnabled = state.isWirelessDebuggingEnabled,
                isPairingPortFound = state.effectivePairingPort() > 0,
                isNotificationReady = isNotifReady,
                oemPreFlight = state.oemPreFlight,
                isOemUnknownAcknowledged = state.isOemUnknownAcknowledged,
                isAlternativeMethodsExpanded = state.isAlternativeMethodsExpanded,
                isConnectRecovery = state.isConnectRecovery,
                isFastPathReady = state.isFastPathReadyToActivate(),
                isPreFlightLoaded = state.isPreFlightLoaded,
                isDiscoveryDeniedOrUnavailable = isDiscoveryDeniedOrUnavailable,
                isManualPortsExpanded = state.isManualPortExpanded
            )
        )
        viewBinder.applyChecklistPlan(this, plan)
    }

    private fun onFixNotificationSettingsClicked() {
        val reason = (lastNotifDiagnostic?.readiness as? NotificationReadiness.Blocked)?.reason
            ?: NotificationBlockReason.APP_NOTIFICATIONS_DISABLED
        try {
            startActivity(ProvisioningNotificationHealthChecker.buildFixSettingsIntent(this, reason))
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed opening specific notification settings for reason=$reason")
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)
                    )
                )
            } catch (fallbackEx: Exception) {
                Timber.tag(TAG).w(fallbackEx, "Failed opening app notification settings fallback")
                Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onSplitScreenRequested() {
        if (isSplitScreenMode()) {
            ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_ADJACENT) {
                launchAdjacentDevSettings()
            }
        } else {
            ensureDangerAcknowledgedBeforeAction(DANGER_ACTION_SPLIT_GUIDE) {
                SplitScreenGuideDialogHelper.show(this)
            }
        }
    }

    private fun handleMultiWindowChange(isInMultiWindow: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // N15: On API 24–29 keep the legacy card visible even in multi-window mode.
            viewBinder.updateMultiWindowUi(this, false, viewModel.uiState.value, viewModel.operationState.value)
            viewBinder.setupLegacyPureSite()
            return
        }
        viewBinder.updateMultiWindowUi(this, isInMultiWindow, viewModel.uiState.value, viewModel.operationState.value)
        if (isInMultiWindow) {
            SplitScreenGuideDialogHelper.dismissIfShowing(this)
            val hasPendingOutcome = outcomeDialogs.isAnyShowing() ||
                AdbPairingNotificationService.pendingStickyOutcome != null ||
                recoveryCoordinator.hasPendingFreezeRecovery ||
                postSuccessHandler.hasActiveOrPendingDialog(supportFragmentManager) ||
                !viewModel.uiState.value.pendingBlockingUsersJson.isNullOrBlank()
            val ackSatisfied = !OemProvisioningHelper.requiresPreActivationDangerAck(this) ||
                ProvisioningAckStore.hasValidAck(this)
            if (!hasAutoLaunchedAdjacent && isWifiValid && isDevOptionsEnabled() && ackSatisfied && !hasPendingOutcome) {
                hasAutoLaunchedAdjacent = true
                launchAdjacentDevSettings()
            }
        } else {
            hasAutoLaunchedAdjacent = false
        }
    }

    private fun launchAdjacentDevSettings() {
        OemDeveloperSettingNavigator.openWirelessDebuggingAdjacent(this)
    }

    override fun onStop() {
        isForegroundActive = false
        super.onStop()
        cancelAutoDiscoveryEscalation()
        wifiWatcher.stopWatching()
        viewBinder.stopOemSettingsObserver(this)
        try { unregisterReceiver(provisioningReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isForegroundActive = false
        dangerAckCheckJob?.cancel()
        dangerAckCheckJob = null
        outcomeDialogs.dismissAll()
        recoveryCoordinator.dismiss()
        coachBridge.dismissAll()
        coachPipController.unregisterReceivers()
        val promoting = viewModel.uiState.value.isPromoting || DeviceOwnerPromoter.isPromotionActive ||
            recoveryCoordinator.isHealing
        if (!isChangingConfigurations && !ProtectionEngine.isDeviceOwner(this) && !promoting) {
            AdbPairingNotificationService.stop(this)
        }
        super.onDestroy()
    }

    private fun checkNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            return true
        }
        return false
    }

    private fun isDevOptionsEnabled(): Boolean = try {
        Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "Failed reading DEVELOPMENT_SETTINGS_ENABLED")
        false
    }

    private fun showEnableDevOptionsDialog() {
        if (isFinishing || isDestroyed) return
        val shown = supportFragmentManager.showSafely(TAG_ENABLE_DEV_OPTIONS) {
            ConfirmActionDialogFragment.newInstance(
                requestKey = REQ_ENABLE_DEV_OPTIONS,
                titleRes = R.string.dialog_enable_dev_title,
                messageText = getString(OemProvisioningHelper.getDevOptionsDialogDescription()),
                positiveRes = R.string.dialog_enable_dev_btn_open,
                negativeRes = R.string.btn_back
            )
        }
        if (!shown) Timber.tag(TAG).w("Could not show enable dev options dialog")
    }

    private fun isOperationBusy(
        state: ProvisioningWizardUiState = viewModel.uiState.value,
        opState: ActivationOperationState = viewModel.operationState.value
    ): Boolean = state.isPromoting || opState.isActive || recoveryCoordinator.isHealing

    private fun validateInputs(
        state: ProvisioningWizardUiState = viewModel.uiState.value,
        opState: ActivationOperationState = viewModel.operationState.value
    ) {
        val effectiveState = state.copy(isPromoting = isOperationBusy(state, opState))
        viewBinder.validateInputs(
            context = this,
            state = effectiveState,
            opState = opState,
            isBusy = recoveryCoordinator.isHealing || opState.isActive,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
        )
        val decision = viewBinder.evaluateDecision(
            state = effectiveState,
            opState = opState,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = recoveryCoordinator.hasPendingFreezeRecovery
        )
        val disableKey = "${decision.primaryDisabledReason.name}|${decision.fastPathDisabledReason.name}|${opState.owner.name}"
        if (disableKey != lastLoggedDisabledReasonKey) {
            lastLoggedDisabledReasonKey = disableKey
            BlackBoxRecorder.recordPairing(
                context = this,
                action = "BUTTON_DISABLED_STATE",
                isSuccess = decision.primaryActionEnabled || decision.fastPathEnabled,
                details = "flow=DEVICE_OWNER_PROVISIONING, reason=${decision.primaryDisabledReason.name}, fastPathReason=${decision.fastPathDisabledReason.name}, owner=${opState.owner.name}"
            )
        }
    }

    private fun onPartialSuccessMissingWss() = postSuccessHandler.onPartialSuccessMissingWss(this)
    private fun onProvisioningPartialSuccess(message: String, missingWriteSecureSettings: Boolean) {
        coachBridge.onActivationFinished()
        postSuccessHandler.onProvisioningPartialSuccess(this, message, missingWriteSecureSettings)
    }
    private fun onProvisioningSuccessful() {
        coachBridge.onActivationFinished()
        postSuccessHandler.onProvisioningSuccessful(this)
    }

    companion object {
        internal fun shouldLaunchSilentUpgradeAfterPartialSuccess(
            positiveClicked: Boolean,
            offerUpgrade: Boolean,
            sdkInt: Int = Build.VERSION.SDK_INT
        ): Boolean = positiveClicked && offerUpgrade && sdkInt >= Build.VERSION_CODES.R

        @Volatile
        internal var isForegroundActive: Boolean = false
        private const val TAG = "AntiPorn_WizardAct"
        private const val AUTO_REFRESH_MDNS_DELAY_MS = 6_000L
        private const val MANUAL_FALLBACK_REVEAL_DELAY_MS = 5_500L
        private const val KEY_PENDING_BLOCKING_USERS_JSON = "key_pending_blocking_users_json"
        private const val KEY_AUTO_DISCOVERY_EXHAUSTED = "key_auto_discovery_exhausted"
        private const val KEY_MANUAL_PORT_EXPANDED = "key_manual_port_expanded"
        private const val KEY_MANUAL_SECTION_EXPANDED = "key_manual_section_expanded"
        private const val KEY_OEM_UNKNOWN_ACK = "key_oem_unknown_ack"
        private const val KEY_ALTERNATIVES_EXPANDED = "key_alternatives_expanded"
        private const val KEY_HAS_AUTO_LAUNCHED_ADJACENT = "key_has_auto_launched_adjacent"
        private const val KEY_HAS_PROMPTED_LOCAL_NETWORK_PERM = "key_has_prompted_local_network_perm"
        private const val KEY_PENDING_LAUNCH_WIRELESS_DEBUGGING = "key_pending_launch_wireless_debugging"
        private const val DANGER_ACTION_NONE = "danger_action_none"
        private const val DANGER_ACTION_DEV_OPTIONS = "danger_action_dev_options"
        private const val DANGER_ACTION_ADJACENT = "danger_action_adjacent"
        private const val DANGER_ACTION_SPLIT_GUIDE = "danger_action_split_guide"
        private const val DANGER_ACTION_RETRY_PAIRED = "danger_action_retry_paired"
        private const val DANGER_ACTION_PAIR = "danger_action_pair"
        private const val REQ_ENABLE_DEV_OPTIONS = "req_wizard_enable_dev_options"
        private const val TAG_ENABLE_DEV_OPTIONS = "tag_wizard_enable_dev_options"
        const val EXTRA_REQUIRE_DANGER_ACK = "extra_require_danger_ack"
        const val EXTRA_BLOCKING_USERS_JSON = "extra_blocking_users_json"
        const val EXTRA_OEM_PERMISSION_TYPE = "extra_oem_permission_type"
        const val EXTRA_BLOCKING_ACCOUNTS_JSON = "extra_blocking_accounts_json"
        const val EXTRA_SHOW_RECOVERY_DIALOG = "extra_show_recovery_dialog"
        const val EXTRA_CONNECT_PORT = "extra_connect_port"
        const val EXTRA_OPEN_MANUAL_ENTRY = "extra_open_manual_entry"
        const val EXTRA_OPEN_CONNECT_PORT = "extra_open_connect_port"
    }
}
