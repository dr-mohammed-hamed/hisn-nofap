package com.drmohammed.antiporn.provisioning.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.NotificationBlockReason
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import timber.log.Timber

internal data class WizardClickCallbacks(
    val onConnectWifi: () -> Unit,
    val onOpenDevOptions: () -> Unit,
    val onFixNotificationSettings: () -> Unit,
    val onSplitScreenRequested: () -> Unit,
    val onDismissSplitScreenEscalation: () -> Unit,
    val onToggleManualPorts: () -> Unit,
    val onPairAndActivate: (code: String) -> Unit
)

/**
 * Binds and synchronizes standard and split-screen views for [ProvisioningWizardActivity],
 * keeping Activity lifecycle and orchestration concise and under Constitution size limits.
 */
internal class ProvisioningWizardViewBinder {

    private lateinit var step1Circle: FrameLayout
    private lateinit var step1Number: TextView
    private lateinit var step1Check: ImageView
    private lateinit var step1Label: TextView
    private lateinit var stepperLine1: View
    private lateinit var step2Circle: FrameLayout
    private lateinit var step2Number: TextView
    private lateinit var step2Label: TextView

    private lateinit var cardWifiWarning: MaterialCardView
    private lateinit var btnConnectWifi: MaterialButton
    private lateinit var cardNotificationHealthWarning: MaterialCardView
    private lateinit var tvNotifHealthTitle: TextView
    private lateinit var tvNotifHealthDesc: TextView
    private lateinit var btnFixNotificationSettings: MaterialButton
    private lateinit var btnHealthUseSplitScreen: MaterialButton
    private lateinit var cardOemWarning: MaterialCardView
    private lateinit var tvOemWarningTitle: TextView
    private lateinit var tvOemWarningDesc: TextView
    private var ivOemWarningIcon: ImageView? = null
    private lateinit var cardOemPermissionWarning: MaterialCardView
    private lateinit var tvOemPermissionWarningTitle: TextView
    private lateinit var tvOemPermissionWarningDesc: TextView

    private lateinit var layoutStandardWizard: View
    private lateinit var layoutSplitScreenMode: View
    private lateinit var tvSplitRadarStatus: TextView
    private lateinit var ivSplitRadarIcon: ImageView
    private lateinit var etSplitPairingCode: TextInputEditText
    private lateinit var tilSplitPairingCode: TextInputLayout
    private lateinit var tilPairingCode: TextInputLayout
    private lateinit var manualHelper: TextView
    private lateinit var splitManualHelper: TextView
    private lateinit var btnSplitToggleManualPorts: MaterialButton
    private lateinit var layoutSplitManualPorts: View
    private lateinit var tilSplitManualPairingPort: TextInputLayout
    private lateinit var tilSplitManualConnectPort: TextInputLayout
    private lateinit var etSplitManualPairingPort: TextInputEditText
    private lateinit var etSplitManualConnectPort: TextInputEditText
    private lateinit var btnSplitPairAndActivate: MaterialButton
    private lateinit var btnSplitReopenSettings: MaterialButton

    private lateinit var cardNotificationTip: View
    private lateinit var btnTrySplitScreen: MaterialButton
    private lateinit var cardXiaomiSplitHint: View
    private lateinit var btnStartXiaomiSplit: MaterialButton
    private lateinit var cardStuckNotificationFallback: View
    private lateinit var btnStuckUseSplitScreen: MaterialButton
    private lateinit var btnDismissStuckFallback: MaterialButton
    private lateinit var tvCableQuickHint: TextView

    private lateinit var btnCopyWebAdbLink: MaterialButton
    private lateinit var btnOpenWebAdb: MaterialButton

    private lateinit var cardStep2: MaterialCardView
    private lateinit var tvStep2Desc: TextView
    private lateinit var btnOpenDevOptions: MaterialButton
    private lateinit var cardStep3: MaterialCardView
    private lateinit var tvRadarStatus: TextView
    private lateinit var ivRadarIcon: ImageView
    private lateinit var etPairingCode: TextInputEditText
    private lateinit var btnToggleManualPorts: MaterialButton
    private lateinit var layoutManualPorts: View
    private lateinit var tilManualPairingPort: TextInputLayout
    private lateinit var tilManualConnectPort: TextInputLayout
    private lateinit var etManualPairingPort: TextInputEditText
    private lateinit var etManualConnectPort: TextInputEditText
    private lateinit var btnPairAndActivate: MaterialButton

    private var layoutStepper: View? = null
    private var cardLegacyPureSite: View? = null
    private var btnOpenPureSite: View? = null
    private var isSyncingInputs = false
    private var wasConnectRecovery = false

    fun bindViews(
        activity: AppCompatActivity,
        onCodeChanged: () -> Unit,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit
    ) {
        activity.findViewById<View>(R.id.scrollWizard)?.let { scrollView ->
            val baseL = scrollView.paddingLeft
            val baseT = scrollView.paddingTop
            val baseR = scrollView.paddingRight
            val baseB = scrollView.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(scrollView) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout() or
                        WindowInsetsCompat.Type.ime()
                )
                view.setPadding(baseL + insets.left, baseT + insets.top, baseR + insets.right, baseB + insets.bottom)
                windowInsets
            }
        }
        step1Circle = activity.findViewById(R.id.step1Circle)
        step1Number = activity.findViewById(R.id.step1Number)
        step1Check = activity.findViewById(R.id.step1Check)
        step1Label = activity.findViewById(R.id.step1Label)
        stepperLine1 = activity.findViewById(R.id.stepperLine1)
        step2Circle = activity.findViewById(R.id.step2Circle)
        step2Number = activity.findViewById(R.id.step2Number)
        step2Label = activity.findViewById(R.id.step2Label)

        cardWifiWarning = activity.findViewById(R.id.cardWifiWarning)
        btnConnectWifi = activity.findViewById(R.id.btnConnectWifi)
        cardNotificationHealthWarning = activity.findViewById(R.id.cardNotificationHealthWarning)
        tvNotifHealthTitle = activity.findViewById(R.id.tvNotifHealthTitle)
        tvNotifHealthDesc = activity.findViewById(R.id.tvNotifHealthDesc)
        btnFixNotificationSettings = activity.findViewById(R.id.btnFixNotificationSettings)
        btnHealthUseSplitScreen = activity.findViewById(R.id.btnHealthUseSplitScreen)
        cardOemWarning = activity.findViewById(R.id.cardOemWarning)
        tvOemWarningTitle = activity.findViewById(R.id.tvOemWarningTitle)
        tvOemWarningDesc = activity.findViewById(R.id.tvOemWarningDesc)
        ivOemWarningIcon = activity.findViewById(R.id.ivOemWarningIcon)
        cardOemPermissionWarning = activity.findViewById(R.id.cardOemPermissionWarning)
        tvOemPermissionWarningTitle = activity.findViewById(R.id.tvOemPermissionWarningTitle)
        tvOemPermissionWarningDesc = activity.findViewById(R.id.tvOemPermissionWarningDesc)

        layoutStandardWizard = activity.findViewById(R.id.layoutStandardWizard)
        layoutSplitScreenMode = activity.findViewById(R.id.layoutSplitScreenMode)
        tvSplitRadarStatus = activity.findViewById(R.id.tvSplitRadarStatus)
        ivSplitRadarIcon = activity.findViewById(R.id.ivSplitRadarIcon)
        etSplitPairingCode = activity.findViewById(R.id.etSplitPairingCode)
        tilSplitPairingCode = activity.findViewById(R.id.tilSplitPairingCode)
        tilPairingCode = activity.findViewById(R.id.tilPairingCode)
        manualHelper = activity.findViewById(R.id.manualPortHelper)
        splitManualHelper = activity.findViewById(R.id.splitManualPortHelper)
        btnSplitToggleManualPorts = activity.findViewById(R.id.btnSplitToggleManualPorts)
        layoutSplitManualPorts = activity.findViewById(R.id.layoutSplitManualPorts)
        tilSplitManualPairingPort = activity.findViewById(R.id.tilSplitManualPairingPort)
        tilSplitManualConnectPort = activity.findViewById(R.id.tilSplitManualConnectPort)
        etSplitManualPairingPort = activity.findViewById(R.id.etSplitManualPairingPort)
        etSplitManualConnectPort = activity.findViewById(R.id.etSplitManualConnectPort)
        btnSplitPairAndActivate = activity.findViewById(R.id.btnSplitPairAndActivate)
        btnSplitReopenSettings = activity.findViewById(R.id.btnSplitReopenSettings)

        cardNotificationTip = activity.findViewById(R.id.cardNotificationTip)
        btnTrySplitScreen = activity.findViewById(R.id.btnTrySplitScreen)
        cardXiaomiSplitHint = activity.findViewById(R.id.cardXiaomiSplitHint)
        btnStartXiaomiSplit = activity.findViewById(R.id.btnStartXiaomiSplit)
        cardStuckNotificationFallback = activity.findViewById(R.id.cardStuckNotificationFallback)
        btnStuckUseSplitScreen = activity.findViewById(R.id.btnStuckUseSplitScreen)
        btnDismissStuckFallback = activity.findViewById(R.id.btnDismissStuckFallback)
        tvCableQuickHint = activity.findViewById(R.id.tvCableQuickHint)

        cardStep2 = activity.findViewById(R.id.cardStep2)
        tvStep2Desc = activity.findViewById(R.id.tvStep2Desc)
        btnOpenDevOptions = activity.findViewById(R.id.btnOpenDevOptions)
        cardStep3 = activity.findViewById(R.id.cardStep3)
        ivRadarIcon = activity.findViewById(R.id.ivRadarIcon)
        tvRadarStatus = activity.findViewById(R.id.tvRadarStatus)
        etPairingCode = activity.findViewById(R.id.etPairingCode)
        btnToggleManualPorts = activity.findViewById(R.id.btnToggleManualPorts)
        layoutManualPorts = activity.findViewById(R.id.layoutManualPorts)
        tilManualPairingPort = activity.findViewById(R.id.tilManualPairingPort)
        tilManualConnectPort = activity.findViewById(R.id.tilManualConnectPort)
        etManualPairingPort = activity.findViewById(R.id.etManualPairingPort)
        etManualConnectPort = activity.findViewById(R.id.etManualConnectPort)
        btnPairAndActivate = activity.findViewById(R.id.btnPairAndActivate)

        btnCopyWebAdbLink = activity.findViewById(R.id.btnCopyWebAdbLink)
        btnOpenWebAdb = activity.findViewById(R.id.btnOpenWebAdb)
        layoutStepper = activity.findViewById(R.id.layoutStepper)
        cardLegacyPureSite = activity.findViewById(R.id.cardLegacyPureSite)
        btnOpenPureSite = activity.findViewById(R.id.btnOpenPureSite)

        bindMirroredInput(etPairingCode, etSplitPairingCode) { onCodeChanged() }
        bindMirroredInput(etManualPairingPort, etSplitManualPairingPort) {
            emitManualPorts(activity, onManualPortsChanged)
        }
        bindMirroredInput(etManualConnectPort, etSplitManualConnectPort) {
            emitManualPorts(activity, onManualPortsChanged)
        }
    }

    private fun bindMirroredInput(
        primary: TextInputEditText,
        mirror: TextInputEditText,
        onChanged: () -> Unit
    ) {
        primary.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(mirror, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
        mirror.doAfterTextChanged {
            if (isSyncingInputs) return@doAfterTextChanged
            isSyncingInputs = true
            try {
                syncInputText(primary, it?.toString().orEmpty())
            } finally {
                isSyncingInputs = false
            }
            onChanged()
        }
    }

    private fun emitManualPorts(
        context: Context,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit
    ) {
        val rawPairing = PairingCodeReceiver.sanitizePairingCode(etManualPairingPort.text?.toString())
        val inputConnect = etManualConnectPort.text?.toString().orEmpty()
        val rawConnect = inputConnect.map { ch -> Character.digit(ch, 10).let { if (it >= 0) ('0'.code + it).toChar() else ch } }.joinToString("")
        val pairingPort = rawPairing.toIntOrNull()
        val connectPort = rawConnect.takeIf { it.length in 1..5 && it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()

        val pairingErr = if (rawPairing.isNotEmpty() && pairingPort !in 1..65535) {
            context.getString(R.string.provisioning_manual_port_invalid_range)
        } else null
        val connectErr = if (rawConnect.isNotEmpty() && (connectPort == null || connectPort !in 1..65535)) {
            context.getString(R.string.provisioning_manual_port_invalid_range)
        } else null
        tilManualPairingPort.error = pairingErr
        tilSplitManualPairingPort.error = pairingErr
        tilManualConnectPort.error = connectErr
        tilSplitManualConnectPort.error = connectErr

        onManualPortsChanged(pairingPort, connectPort)
    }

    private fun syncInputText(target: TextInputEditText, value: String) {
        if (target.text?.toString() != value) {
            target.setText(value)
            target.setSelection(value.length)
        }
    }

    fun bindListeners(callbacks: WizardClickCallbacks) {
        btnConnectWifi.setOnClickListener { callbacks.onConnectWifi() }
        btnOpenDevOptions.setOnClickListener { callbacks.onOpenDevOptions() }
        btnFixNotificationSettings.setOnClickListener { callbacks.onFixNotificationSettings() }
        btnHealthUseSplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnTrySplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnStartXiaomiSplit.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnSplitReopenSettings.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnStuckUseSplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnDismissStuckFallback.setOnClickListener { callbacks.onDismissSplitScreenEscalation() }
        tvCableQuickHint.setOnClickListener { openExternalUrl(it.context, R.string.provisioning_cable_quick_url) }
        btnCopyWebAdbLink.setOnClickListener { copyWebAdbLink(it.context) }
        btnOpenWebAdb.setOnClickListener { openExternalUrl(it.context, R.string.provisioning_webadb_url) }
        btnToggleManualPorts.setOnClickListener { callbacks.onToggleManualPorts() }
        btnSplitToggleManualPorts.setOnClickListener { callbacks.onToggleManualPorts() }
        btnPairAndActivate.setOnClickListener { callbacks.onPairAndActivate(currentPairingCode(isSplit = false)) }
        btnSplitPairAndActivate.setOnClickListener { callbacks.onPairAndActivate(currentPairingCode(isSplit = true)) }
    }

    fun currentPairingCode(isSplit: Boolean = false): String {
        val field = if (isSplit) etSplitPairingCode else etPairingCode
        return PairingCodeReceiver.sanitizePairingCode(field.text?.toString())
    }

    fun updateWifiWarning(isValid: Boolean) {
        cardWifiWarning.visibility = if (isValid) View.GONE else View.VISIBLE
        btnOpenDevOptions.isEnabled = isValid
    }

    fun updateNotificationHealth(context: Context, readiness: NotificationReadiness) {
        when (readiness) {
            NotificationReadiness.Ready -> {
                cardNotificationHealthWarning.visibility = View.GONE
            }
            is NotificationReadiness.Blocked -> {
                val (titleRes, descRes) = when (readiness.reason) {
                    NotificationBlockReason.POST_PERMISSION_DENIED ->
                        R.string.provisioning_notif_health_perm_title to R.string.provisioning_notif_health_perm_desc
                    NotificationBlockReason.APP_NOTIFICATIONS_DISABLED ->
                        R.string.provisioning_notif_health_app_title to R.string.provisioning_notif_health_app_desc
                    NotificationBlockReason.CHANNEL_BLOCKED ->
                        R.string.provisioning_notif_health_channel_title to R.string.provisioning_notif_health_channel_desc
                    NotificationBlockReason.CHANNEL_GROUP_BLOCKED ->
                        R.string.provisioning_notif_health_group_title to R.string.provisioning_notif_health_group_desc
                    NotificationBlockReason.HEADS_UP_DOWNGRADED ->
                        R.string.provisioning_notif_health_headsup_title to R.string.provisioning_notif_health_headsup_desc
                }
                tvNotifHealthTitle.setText(titleRes)
                tvNotifHealthDesc.setText(descRes)
                cardNotificationHealthWarning.visibility = View.VISIBLE
            }
        }
    }

    fun updateDevOptionsStatus(context: Context, devEnabled: Boolean, effectivePortFound: Boolean) {
        btnOpenDevOptions.setText(if (devEnabled) R.string.provisioning_btn_open_dev_options else R.string.provisioning_btn_enable_dev_options)
        tvStep2Desc.setText(if (devEnabled) R.string.provisioning_step2_desc else R.string.provisioning_step2_desc_disabled)
        updateStepperUi(context, effectivePortFound)
    }

    fun updateStepperUi(context: Context, portsDiscovered: Boolean) {
        val colorPrimary = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, ContextCompat.getColor(context, R.color.md_theme_light_primary))
        val colorOnPrimary = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnPrimary, ContextCompat.getColor(context, R.color.white))
        val colorOnSurfaceVariant = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, ContextCompat.getColor(context, R.color.md_theme_light_onSurfaceVariant))
        val colorOutlineVariant = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOutlineVariant, ContextCompat.getColor(context, R.color.md_theme_light_outlineVariant))
        val colorGreen = ContextCompat.getColor(context, R.color.status_green)

        step1Circle.setBackgroundResource(if (portsDiscovered) R.drawable.bg_stepper_circle_done else R.drawable.bg_stepper_circle_active)
        step1Number.visibility = if (portsDiscovered) View.GONE else View.VISIBLE
        step1Check.visibility = if (portsDiscovered) View.VISIBLE else View.GONE
        step1Label.setTextColor(if (portsDiscovered) colorGreen else colorPrimary)
        stepperLine1.setBackgroundColor(if (portsDiscovered) colorGreen else colorOutlineVariant)
        cardStep2.strokeColor = if (portsDiscovered) colorGreen else colorPrimary

        step2Circle.setBackgroundResource(if (portsDiscovered) R.drawable.bg_stepper_circle_active else R.drawable.bg_stepper_circle_inactive)
        step2Number.setTextColor(if (portsDiscovered) colorOnPrimary else colorOnSurfaceVariant)
        step2Label.setTextColor(if (portsDiscovered) colorPrimary else colorOnSurfaceVariant)
        cardStep3.strokeColor = if (portsDiscovered) colorPrimary else colorOutlineVariant
    }

    fun renderPromotionUi(context: Context, state: ProvisioningWizardUiState) {
        if (state.isConnectRecovery != wasConnectRecovery && state.manualConnectPort == null) {
            etManualConnectPort.setText("")
        }
        wasConnectRecovery = state.isConnectRecovery
        val textRes = when {
            state.isPromoting && state.isCleaningSecondaryUsers -> R.string.provisioning_cleaning_and_activating
            state.isPromoting -> R.string.provisioning_in_progress_title
            state.resumeConnectDiscoveryAttempt != null -> R.string.provisioning_connect_recovery_action
            state.isConnectRecovery -> R.string.provisioning_connect_recovery_action
            else -> R.string.provisioning_btn_pair_and_activate
        }
        btnPairAndActivate.setText(textRes)
        btnSplitPairAndActivate.setText(textRes)

        val showManualToggle = !state.isConnectRecovery && state.resumeConnectDiscoveryAttempt == null && ((state.isAutoDiscoveryExhausted && state.discoveredPairingPort <= 0) || state.isManualPortExpanded)
        val toggleVis = if (showManualToggle) View.VISIBLE else View.GONE
        val inputsVis = if (state.isManualPortExpanded && state.resumeConnectDiscoveryAttempt == null) View.VISIBLE else View.GONE
        btnToggleManualPorts.visibility = toggleVis
        btnSplitToggleManualPorts.visibility = toggleVis
        layoutManualPorts.visibility = inputsVis
        layoutSplitManualPorts.visibility = inputsVis
        val connectHint = context.getString(
            if (state.isConnectRecovery) R.string.provisioning_connect_recovery_hint
            else R.string.provisioning_manual_connect_port_hint
        )
        tilManualConnectPort.hint = connectHint
        tilSplitManualConnectPort.hint = connectHint
        val pairingVisibility = if (state.isConnectRecovery || state.resumeConnectDiscoveryAttempt != null) View.GONE else View.VISIBLE
        tilPairingCode.visibility = pairingVisibility
        tilSplitPairingCode.visibility = pairingVisibility
        tilManualPairingPort.visibility = pairingVisibility
        tilSplitManualPairingPort.visibility = pairingVisibility
        if (state.isConnectRecovery || state.resumeConnectDiscoveryAttempt != null) {
            if (!etPairingCode.text.isNullOrEmpty()) etPairingCode.setText("")
            manualHelper.setText(R.string.provisioning_connect_recovery_help)
            splitManualHelper.setText(R.string.provisioning_connect_recovery_help)
        } else {
            manualHelper.setText(R.string.provisioning_manual_port_helper)
            splitManualHelper.setText(R.string.provisioning_manual_port_helper)
        }

        cardStuckNotificationFallback.visibility =
            if (state.shouldSuggestSplitScreenFallback()) View.VISIBLE else View.GONE

        restoreManualPortFieldsIfNeeded(state)
        updateRadarUi(context, state)
    }

    private fun restoreManualPortFieldsIfNeeded(state: ProvisioningWizardUiState) {
        isSyncingInputs = true
        try {
            state.manualPairingPort?.toString()?.let { expected ->
                if (!etManualPairingPort.isFocused && !etSplitManualPairingPort.isFocused) {
                    syncInputText(etManualPairingPort, expected)
                    syncInputText(etSplitManualPairingPort, expected)
                }
            }
            state.manualConnectPort?.toString()?.let { expected ->
                if (!etManualConnectPort.isFocused && !etSplitManualConnectPort.isFocused) {
                    syncInputText(etManualConnectPort, expected)
                    syncInputText(etSplitManualConnectPort, expected)
                }
            }
        } finally {
            isSyncingInputs = false
        }
    }

    fun updateRadarUi(context: Context, state: ProvisioningWizardUiState) {
        val colorGreen = ContextCompat.getColor(context, R.color.status_green)
        val colorOrange = ContextCompat.getColor(context, R.color.status_orange)
        val effectivePort = state.effectivePairingPort()
        val (text, color) = when {
            state.isConnectRecovery -> context.getString(R.string.provisioning_connect_recovery_hint) to colorOrange
            state.resumeConnectDiscoveryAttempt != null -> {
                context.getString(R.string.provisioning_connect_discovery_resume) to colorOrange
            }
            state.connectDiscoveryAttempt in 1..2 && !state.isConnectRecovery -> {
                context.getString(R.string.provisioning_connect_discovery_attempt, state.connectDiscoveryAttempt) to colorOrange
            }
            state.discoveredPairingPort in 1..65535 -> {
                context.getString(R.string.provisioning_radar_port_found, state.discoveredPairingPort) to colorGreen
            }
            effectivePort in 1..65535 -> {
                context.getString(R.string.provisioning_radar_port_manual, effectivePort) to colorGreen
            }
            else -> {
                context.getString(R.string.provisioning_radar_waiting) to colorOrange
            }
        }
        applyRadarStatus(tvRadarStatus, ivRadarIcon, text, color)
        applyRadarStatus(tvSplitRadarStatus, ivSplitRadarIcon, text, color)
        updateStepperUi(context, effectivePort > 0)
    }

    private fun applyRadarStatus(statusView: TextView, iconView: ImageView, text: CharSequence, color: Int) {
        statusView.text = text
        statusView.setTextColor(color)
        iconView.setColorFilter(color)
    }

    fun updateMultiWindowUi(context: Context, isInMultiWindow: Boolean, state: ProvisioningWizardUiState) {
        layoutSplitScreenMode.visibility = if (isInMultiWindow) View.VISIBLE else View.GONE
        layoutStandardWizard.visibility = if (isInMultiWindow) View.GONE else View.VISIBLE
        isSyncingInputs = true
        try {
            if (isInMultiWindow) {
                syncInputText(etSplitPairingCode, etPairingCode.text?.toString().orEmpty())
                syncInputText(etSplitManualPairingPort, etManualPairingPort.text?.toString().orEmpty())
                syncInputText(etSplitManualConnectPort, etManualConnectPort.text?.toString().orEmpty())
            } else {
                syncInputText(etPairingCode, etSplitPairingCode.text?.toString().orEmpty())
                syncInputText(etManualPairingPort, etSplitManualPairingPort.text?.toString().orEmpty())
                syncInputText(etManualConnectPort, etSplitManualConnectPort.text?.toString().orEmpty())
            }
        } finally {
            isSyncingInputs = false
        }
        updateRadarUi(context, state)
    }

    fun setPromotionButtonsBusy(@StringRes busyTextRes: Int?) {
        if (busyTextRes != null) {
            btnPairAndActivate.isEnabled = false
            btnSplitPairAndActivate.isEnabled = false
            btnPairAndActivate.setText(busyTextRes)
            btnSplitPairAndActivate.setText(busyTextRes)
        } else {
            btnPairAndActivate.setText(R.string.provisioning_btn_pair_and_activate)
            btnSplitPairAndActivate.setText(R.string.provisioning_btn_pair_and_activate)
        }
    }

    fun validateInputs(
        state: ProvisioningWizardUiState,
        isBusy: Boolean,
        isWifiValid: Boolean
    ) {
        if (state.isPromoting || isBusy) {
            btnPairAndActivate.isEnabled = false
            btnSplitPairAndActivate.isEnabled = false
            return
        }
        val isValid = if (state.resumeConnectDiscoveryAttempt != null) {
            isWifiValid
        } else if (state.isConnectRecovery) {
            state.manualConnectPort != null && isWifiValid
        } else currentPairingCode().length == 6 &&
            state.effectivePairingPort() > 0 &&
            isWifiValid
        btnPairAndActivate.isEnabled = isValid
        btnSplitPairAndActivate.isEnabled = isValid
    }

    fun setupOemGuidance(context: Context) {
        val isXiaomi = OemProvisioningHelper.isXiaomi()
        cardXiaomiSplitHint.visibility = if (isXiaomi) View.VISIBLE else View.GONE
        cardNotificationTip.visibility = if (isXiaomi) View.GONE else View.VISIBLE

        val warnings = OemProvisioningHelper.getAllOemWarnings(context)
        val primaryWarning = warnings.getOrNull(0)
        if (primaryWarning != null) {
            cardOemWarning.visibility = View.VISIBLE
            tvOemWarningTitle.setText(primaryWarning.titleRes)
            tvOemWarningDesc.setText(primaryWarning.descRes)
            val tintColor = if (primaryWarning.isCritical) {
                MaterialColors.getColor(context, androidx.appcompat.R.attr.colorError, ContextCompat.getColor(context, R.color.status_red))
            } else {
                MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, ContextCompat.getColor(context, R.color.md_theme_light_primary))
            }
            cardOemWarning.strokeColor = tintColor
            tvOemWarningTitle.setTextColor(tintColor)
            ivOemWarningIcon?.setColorFilter(tintColor)
        } else {
            cardOemWarning.visibility = View.GONE
        }

        val secondaryWarning = warnings.getOrNull(1)
        if (secondaryWarning != null) {
            cardOemPermissionWarning.visibility = View.VISIBLE
            tvOemPermissionWarningTitle.setText(secondaryWarning.titleRes)
            tvOemPermissionWarningDesc.setText(secondaryWarning.descRes)
        } else {
            cardOemPermissionWarning.visibility = View.GONE
        }
    }

    fun setupLegacyPureSite() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            layoutStepper?.visibility = View.GONE
            cardStep2.visibility = View.GONE
            cardStep3.visibility = View.GONE
            cardLegacyPureSite?.visibility = View.VISIBLE
            btnOpenPureSite?.setOnClickListener { openExternalUrl(it.context, R.string.provisioning_webadb_url) }
        }
    }

    private fun openExternalUrl(context: Context, @StringRes urlRes: Int) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, context.getString(urlRes).toUri()).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed opening external URL for res=$urlRes")
        }
    }

    private fun copyWebAdbLink(context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("WebADB Install URL", context.getString(R.string.provisioning_webadb_url)))
        Toast.makeText(context, R.string.provisioning_webadb_link_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AntiPorn_WizBinder"
    }
}
