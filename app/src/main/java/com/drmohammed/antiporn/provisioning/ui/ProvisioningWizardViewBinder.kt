package com.drmohammed.antiporn.provisioning.ui

import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationOwner
import com.drmohammed.antiporn.provisioning.engine.ActivationOperationState
import com.drmohammed.antiporn.provisioning.engine.NotificationReadiness
import com.drmohammed.antiporn.provisioning.engine.ProvisioningNotificationHealthChecker
import com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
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
    val onPairAndActivate: (code: String) -> Unit,
    val onFastPathAction: () -> Unit,
    val onFastPathManualPort: () -> Unit = {},
    val onCancelOperation: (operationId: Long) -> Unit = {},
    val onTestHeadsUpNotification: (() -> Unit)? = null,
    val onAcknowledgeUnknownOemStep: () -> Unit = {},
    val onToggleAlternativeMethods: () -> Unit = {},
    val onNavigateBack: () -> Unit = {}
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
    private var btnOemWarningJump: MaterialButton? = null
    private lateinit var cardOemPermissionWarning: MaterialCardView
    private lateinit var tvOemPermissionWarningTitle: TextView
    private lateinit var tvOemPermissionWarningDesc: TextView
    private var ivOemPermissionWarningIcon: ImageView? = null
    private var btnOemPermissionJump: MaterialButton? = null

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
    private var tvSplitPrimaryDisabledReason: TextView? = null
    private var btnSplitCancelOperation: MaterialButton? = null
    private lateinit var btnSplitReopenSettings: MaterialButton
    private lateinit var layoutFastPath: View
    private lateinit var tvFastPathTitle: TextView
    private lateinit var tvFastPathDesc: TextView
    private lateinit var btnFastPathActivate: MaterialButton
    private var btnFastPathManualPort: MaterialButton? = null
    private var tvFastPathDisabledReason: TextView? = null
    private lateinit var layoutSplitFastPath: View
    private lateinit var tvSplitFastPathTitle: TextView
    private lateinit var tvSplitFastPathDesc: TextView
    private lateinit var btnSplitFastPathActivate: MaterialButton
    private var btnSplitFastPathManualPort: MaterialButton? = null
    private var tvSplitFastPathDisabledReason: TextView? = null

    private lateinit var cardNotificationTip: View
    private lateinit var btnTrySplitScreen: MaterialButton
    private var btnTestHeadsUpNotif: MaterialButton? = null
    private var scrollWizard: ScrollView? = null
    private lateinit var cardXiaomiSplitHint: View
    private lateinit var btnStartXiaomiSplit: MaterialButton
    private lateinit var cardStuckNotificationFallback: View
    private lateinit var btnStuckUseSplitScreen: MaterialButton
    private lateinit var btnDismissStuckFallback: MaterialButton

    private lateinit var btnCopyWebAdbLink: MaterialButton
    private lateinit var btnOpenWebAdb: MaterialButton

    private lateinit var cardStep2: MaterialCardView
    private lateinit var tvStep2Desc: TextView
    private lateinit var btnOpenDevOptions: MaterialButton
    private lateinit var cardStep3: MaterialCardView
    private var tvStep3Title: TextView? = null
    private var tvSplitModeTitle: TextView? = null
    private var tvSplitModeSubtitle: TextView? = null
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
    private var tvPrimaryDisabledReason: TextView? = null
    private var btnCancelOperation: MaterialButton? = null
    private var activeCancelOperationId: Long = 0L

    private var layoutStepper: View? = null
    private var cardStep1: View? = null
    private var cardCompletedSummary: View? = null
    private var tvCompletedStepsSummary: TextView? = null
    private var btnOemPermissionAckDone: MaterialButton? = null
    private var btnStep3ReopenWireless: MaterialButton? = null
    private var btnStep3ReopenWirelessSecondary: MaterialButton? = null
    private var layoutRadarPill: View? = null
    private var layoutStep3GuideSteps: View? = null
    private var btnToggleManualPairingSection: MaterialButton? = null
    private var layoutManualPairingSection: View? = null
    private var toolbarWizard: com.google.android.material.appbar.MaterialToolbar? = null
    private var btnToggleAlternativeMethods: MaterialButton? = null
    private var layoutAlternativeMethodsContainer: View? = null
    private var cardLegacyPureSite: View? = null
    private var btnOpenPureSite: View? = null
    private lateinit var inputSyncHelper: ProvisioningWizardInputSyncHelper
    private lateinit var guidanceHelper: ProvisioningWizardGuidanceHelper
    private lateinit var statusRenderer: ProvisioningWizardStatusRenderer
    private var wasConnectRecovery = false
    private var isManualPairingSectionExpanded = false
    private var isFastPathCardVisible = false
    private var isResumeConnectDiscoveryActive = false
    private var pendingManualFocus: PendingManualFocus = PendingManualFocus.NONE

    private enum class PendingManualFocus { NONE, PAIRING_PORT, CONNECT_PORT }
    private var lastChecklistPlan: WizardChecklistPlan? = null
    private var oemSettingsObserver: ContentObserver? = null
    private var adbWifiObserver: ContentObserver? = null
    private var oemObserverSetupJob: Job? = null

    fun bindViews(
        activity: AppCompatActivity,
        onCodeChanged: () -> Unit,
        onManualPortsChanged: (pairingPort: Int?, connectPort: Int?) -> Unit,
        onManualPortErrorsChanged: (pairingInvalid: Boolean, connectInvalid: Boolean) -> Unit = { _, _ -> },
        onBeforeOpenPermissionMonitor: () -> Unit = {}
    ) {
        toolbarWizard = activity.findViewById(R.id.toolbarWizard)
        toolbarWizard?.let { tb ->
            val baseStart = tb.paddingStart
            val baseTop = tb.paddingTop
            val baseEnd = tb.paddingEnd
            val baseBottom = tb.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(tb) { view, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPaddingRelative(baseStart + insets.left, baseTop + insets.top, baseEnd + insets.right, baseBottom)
                windowInsets
            }
        }
        scrollWizard = activity.findViewById(R.id.scrollWizard)
        scrollWizard?.let { scrollView ->
            val baseL = scrollView.paddingLeft
            val baseT = scrollView.paddingTop
            val baseR = scrollView.paddingRight
            val baseB = scrollView.paddingBottom
            val baseBottomMargin = (scrollView.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
            ViewCompat.setOnApplyWindowInsetsListener(scrollView) { view, windowInsets ->
                val systemInsets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
                val imeVisible = imeInsets.bottom > 0
                val excessImeBottom = (imeInsets.bottom - systemInsets.bottom).coerceAtLeast(0)
                val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
                val targetBottomMargin = baseBottomMargin + excessImeBottom
                if (lp != null && lp.bottomMargin != targetBottomMargin) {
                    lp.bottomMargin = targetBottomMargin
                    view.layoutParams = lp
                }
                view.setPadding(
                    baseL + systemInsets.left,
                    baseT,
                    baseR + systemInsets.right,
                    baseB + systemInsets.bottom
                )
                if (imeVisible) {
                    scrollFocusedInputIntoView(scrollView)
                }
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
        btnOemWarningJump = activity.findViewById(R.id.btnOemWarningJump)
        cardOemPermissionWarning = activity.findViewById(R.id.cardOemPermissionWarning)
        tvOemPermissionWarningTitle = activity.findViewById(R.id.tvOemPermissionWarningTitle)
        tvOemPermissionWarningDesc = activity.findViewById(R.id.tvOemPermissionWarningDesc)
        ivOemPermissionWarningIcon = activity.findViewById(R.id.ivOemPermissionWarningIcon)
        btnOemPermissionJump = activity.findViewById(R.id.btnOemPermissionJump)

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
        tvSplitPrimaryDisabledReason = activity.findViewById(R.id.tvSplitPrimaryDisabledReason)
        btnSplitCancelOperation = activity.findViewById(R.id.btnSplitCancelOperation)
        btnSplitReopenSettings = activity.findViewById(R.id.btnSplitReopenSettings)
        layoutFastPath = activity.findViewById(R.id.layoutFastPath)
        tvFastPathTitle = activity.findViewById(R.id.tvFastPathTitle)
        tvFastPathDesc = activity.findViewById(R.id.tvFastPathDesc)
        btnFastPathActivate = activity.findViewById(R.id.btnFastPathActivate)
        btnFastPathManualPort = activity.findViewById(R.id.btnFastPathManualPort)
        tvFastPathDisabledReason = activity.findViewById(R.id.tvFastPathDisabledReason)
        layoutSplitFastPath = activity.findViewById(R.id.layoutSplitFastPath)
        tvSplitFastPathTitle = activity.findViewById(R.id.tvSplitFastPathTitle)
        tvSplitFastPathDesc = activity.findViewById(R.id.tvSplitFastPathDesc)
        btnSplitFastPathActivate = activity.findViewById(R.id.btnSplitFastPathActivate)
        btnSplitFastPathManualPort = activity.findViewById(R.id.btnSplitFastPathManualPort)
        tvSplitFastPathDisabledReason = activity.findViewById(R.id.tvSplitFastPathDisabledReason)

        cardNotificationTip = activity.findViewById(R.id.cardNotificationTip)
        btnTrySplitScreen = activity.findViewById(R.id.btnTrySplitScreen)
        btnTestHeadsUpNotif = activity.findViewById(R.id.btnTestHeadsUpNotif)
        cardXiaomiSplitHint = activity.findViewById(R.id.cardXiaomiSplitHint)
        btnStartXiaomiSplit = activity.findViewById(R.id.btnStartXiaomiSplit)
        cardStuckNotificationFallback = activity.findViewById(R.id.cardStuckNotificationFallback)
        btnStuckUseSplitScreen = activity.findViewById(R.id.btnStuckUseSplitScreen)
        btnDismissStuckFallback = activity.findViewById(R.id.btnDismissStuckFallback)

        cardStep2 = activity.findViewById(R.id.cardStep2)
        tvStep2Desc = activity.findViewById(R.id.tvStep2Desc)
        btnOpenDevOptions = activity.findViewById(R.id.btnOpenDevOptions)
        cardStep3 = activity.findViewById(R.id.cardStep3)
        tvStep3Title = activity.findViewById(R.id.tvStep3Title)
        tvSplitModeTitle = activity.findViewById(R.id.tvSplitModeTitle)
        tvSplitModeSubtitle = activity.findViewById(R.id.tvSplitModeSubtitle)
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
        tvPrimaryDisabledReason = activity.findViewById(R.id.tvPrimaryDisabledReason)
        btnCancelOperation = activity.findViewById(R.id.btnCancelOperation)

        btnCopyWebAdbLink = activity.findViewById(R.id.btnCopyWebAdbLink)
        btnOpenWebAdb = activity.findViewById(R.id.btnOpenWebAdb)
        layoutStepper = activity.findViewById(R.id.layoutStepper)
        cardStep1 = activity.findViewById(R.id.cardStep1)
        cardCompletedSummary = activity.findViewById(R.id.cardCompletedSummary)
        tvCompletedStepsSummary = activity.findViewById(R.id.tvCompletedStepsSummary)
        btnOemPermissionAckDone = activity.findViewById(R.id.btnOemPermissionAckDone)
        btnStep3ReopenWireless = activity.findViewById(R.id.btnStep3ReopenWireless)
        btnStep3ReopenWirelessSecondary = activity.findViewById(R.id.btnStep3ReopenWirelessSecondary)
        layoutRadarPill = activity.findViewById(R.id.layoutRadarPill)
        layoutStep3GuideSteps = activity.findViewById(R.id.layoutStep3GuideSteps)
        btnToggleManualPairingSection = activity.findViewById(R.id.btnToggleManualPairingSection)
        layoutManualPairingSection = activity.findViewById(R.id.layoutManualPairingSection)
        btnToggleAlternativeMethods = activity.findViewById(R.id.btnToggleAlternativeMethods)
        layoutAlternativeMethodsContainer = activity.findViewById(R.id.layoutAlternativeMethodsContainer)
        cardLegacyPureSite = activity.findViewById(R.id.cardLegacyPureSite)
        btnOpenPureSite = activity.findViewById(R.id.btnOpenPureSite)

        inputSyncHelper = ProvisioningWizardInputSyncHelper(
            etPairingCode = etPairingCode,
            etSplitPairingCode = etSplitPairingCode,
            etManualPairingPort = etManualPairingPort,
            etSplitManualPairingPort = etSplitManualPairingPort,
            etManualConnectPort = etManualConnectPort,
            etSplitManualConnectPort = etSplitManualConnectPort,
            tilPairingCode = tilPairingCode,
            tilSplitPairingCode = tilSplitPairingCode,
            tilManualPairingPort = tilManualPairingPort,
            tilSplitManualPairingPort = tilSplitManualPairingPort,
            tilManualConnectPort = tilManualConnectPort,
            tilSplitManualConnectPort = tilSplitManualConnectPort
        )
        guidanceHelper = ProvisioningWizardGuidanceHelper(
            cardNotificationHealthWarning = cardNotificationHealthWarning,
            tvNotifHealthTitle = tvNotifHealthTitle,
            tvNotifHealthDesc = tvNotifHealthDesc,
            btnFixNotificationSettings = btnFixNotificationSettings,
            cardNotificationTip = cardNotificationTip,
            cardXiaomiSplitHint = cardXiaomiSplitHint,
            cardOemWarning = cardOemWarning,
            tvOemWarningTitle = tvOemWarningTitle,
            tvOemWarningDesc = tvOemWarningDesc,
            ivOemWarningIcon = ivOemWarningIcon,
            btnOemWarningJump = btnOemWarningJump,
            cardOemPermissionWarning = cardOemPermissionWarning,
            tvOemPermissionWarningTitle = tvOemPermissionWarningTitle,
            tvOemPermissionWarningDesc = tvOemPermissionWarningDesc,
            ivOemPermissionWarningIcon = ivOemPermissionWarningIcon,
            btnOemPermissionJump = btnOemPermissionJump,
            onBeforeOpenPermissionMonitor = onBeforeOpenPermissionMonitor,
            onGuidanceApplied = ::reapplyOemPermissionVisibility
        )
        statusRenderer = ProvisioningWizardStatusRenderer(
            step1Circle = step1Circle,
            step1Number = step1Number,
            step1Check = step1Check,
            step1Label = step1Label,
            stepperLine1 = stepperLine1,
            step2Circle = step2Circle,
            step2Number = step2Number,
            step2Label = step2Label,
            cardStep2 = cardStep2,
            cardStep3 = cardStep3,
            tvRadarStatus = tvRadarStatus,
            ivRadarIcon = ivRadarIcon,
            tvSplitRadarStatus = tvSplitRadarStatus,
            ivSplitRadarIcon = ivSplitRadarIcon,
            layoutRadarPill = layoutRadarPill
        )
        inputSyncHelper.bind(activity, onCodeChanged, onManualPortsChanged, onManualPortErrorsChanged)
        listOf(
            etPairingCode,
            etSplitPairingCode,
            etManualPairingPort,
            etManualConnectPort,
            etSplitManualPairingPort,
            etSplitManualConnectPort
        ).forEach { input ->
            input.setOnFocusChangeListener { focusedView, hasFocus ->
                if (hasFocus) {
                    scrollWizard?.let { scrollFocusedInputIntoView(it, focusedView) }
                }
            }
        }
    }

    private fun scrollFocusedInputIntoView(scrollView: ScrollView, explicitTarget: View? = null) {
        scrollView.post {
            val target = explicitTarget ?: scrollView.findFocus() ?: return@post
            if (!target.isAttachedToWindow || !target.isShown) return@post
            val extraBottomPx = (24f * scrollView.resources.displayMetrics.density).toInt()
            val rect = Rect(0, 0, target.width, target.height + extraBottomPx)
            target.requestRectangleOnScreen(rect, false)
        }
    }

    fun bindListeners(callbacks: WizardClickCallbacks) {
        btnConnectWifi.setOnClickListener { callbacks.onConnectWifi() }
        btnOpenDevOptions.setOnClickListener { callbacks.onOpenDevOptions() }
        btnFixNotificationSettings.setOnClickListener { callbacks.onFixNotificationSettings() }
        btnHealthUseSplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnTrySplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnTestHeadsUpNotif?.setOnClickListener { view ->
            val custom = callbacks.onTestHeadsUpNotification
            if (custom != null) {
                custom()
            } else {
                val sent = ProvisioningNotificationHealthChecker.sendTestHeadsUpNotification(view.context)
                val msgRes = if (sent) {
                    R.string.provisioning_toast_test_heads_up_sent
                } else {
                    R.string.provisioning_toast_test_heads_up_failed
                }
                Toast.makeText(view.context, msgRes, Toast.LENGTH_SHORT).show()
            }
        }
        btnStartXiaomiSplit.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnSplitReopenSettings.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnStuckUseSplitScreen.setOnClickListener { callbacks.onSplitScreenRequested() }
        btnDismissStuckFallback.setOnClickListener { callbacks.onDismissSplitScreenEscalation() }
        btnCopyWebAdbLink.setOnClickListener { guidanceHelper.copyWebAdbLink(it.context) }
        btnOpenWebAdb.setOnClickListener { guidanceHelper.openExternalUrl(it.context, R.string.provisioning_webadb_url) }
        btnToggleManualPorts.setOnClickListener { callbacks.onToggleManualPorts() }
        btnSplitToggleManualPorts.setOnClickListener { callbacks.onToggleManualPorts() }
        btnPairAndActivate.setOnClickListener { callbacks.onPairAndActivate(currentPairingCode(isSplit = false)) }
        btnSplitPairAndActivate.setOnClickListener { callbacks.onPairAndActivate(currentPairingCode(isSplit = true)) }
        btnFastPathActivate.setOnClickListener { callbacks.onFastPathAction() }
        btnSplitFastPathActivate.setOnClickListener { callbacks.onFastPathAction() }
        btnFastPathManualPort?.setOnClickListener { callbacks.onFastPathManualPort() }
        btnSplitFastPathManualPort?.setOnClickListener { callbacks.onFastPathManualPort() }
        btnCancelOperation?.setOnClickListener {
            val opId = activeCancelOperationId
            if (opId > 0L) callbacks.onCancelOperation(opId)
        }
        btnSplitCancelOperation?.setOnClickListener {
            val opId = activeCancelOperationId
            if (opId > 0L) callbacks.onCancelOperation(opId)
        }
        btnOemPermissionAckDone?.setOnClickListener { callbacks.onAcknowledgeUnknownOemStep() }
        toolbarWizard?.setNavigationOnClickListener { callbacks.onNavigateBack() }
        btnStep3ReopenWireless?.setOnClickListener { callbacks.onOpenDevOptions() }
        btnStep3ReopenWirelessSecondary?.setOnClickListener { callbacks.onOpenDevOptions() }
        btnToggleManualPairingSection?.setOnClickListener {
            isManualPairingSectionExpanded = !isManualPairingSectionExpanded
            applyManualSectionVisibility(lastChecklistPlan)
        }
        btnToggleAlternativeMethods?.setOnClickListener { callbacks.onToggleAlternativeMethods() }
    }

    fun isManualSectionExpanded(): Boolean = isManualPairingSectionExpanded

    fun setManualSectionExpanded(expanded: Boolean) {
        isManualPairingSectionExpanded = expanded
        applyManualSectionVisibility(lastChecklistPlan)
    }

    fun focusPairingCodeInput() {
        if (!layoutSplitScreenMode.isVisible && !isManualPairingSectionExpanded) {
            isManualPairingSectionExpanded = true
            applyManualSectionVisibility(lastChecklistPlan)
        }
        val target = if (layoutSplitScreenMode.isVisible) etSplitPairingCode else etPairingCode
        focusAndScrollTo(target)
    }

    fun focusPairingPortInput() {
        if (!layoutSplitScreenMode.isVisible && !isManualPairingSectionExpanded) {
            isManualPairingSectionExpanded = true
            applyManualSectionVisibility(lastChecklistPlan)
        }
        val target = if (layoutSplitScreenMode.isVisible) etSplitManualPairingPort else etManualPairingPort
        if (target.isShown) {
            pendingManualFocus = PendingManualFocus.NONE
            focusAndScrollTo(target)
        } else {
            pendingManualFocus = PendingManualFocus.PAIRING_PORT
        }
    }

    fun focusConnectPortInput() {
        if (!layoutSplitScreenMode.isVisible && !isManualPairingSectionExpanded) {
            isManualPairingSectionExpanded = true
            applyManualSectionVisibility(lastChecklistPlan)
        }
        val target = if (layoutSplitScreenMode.isVisible) etSplitManualConnectPort else etManualConnectPort
        if (target.isShown) {
            pendingManualFocus = PendingManualFocus.NONE
            focusAndScrollTo(target)
        } else {
            pendingManualFocus = PendingManualFocus.CONNECT_PORT
        }
    }

    private fun focusAndScrollTo(target: View) {
        target.requestFocus()
        scrollWizard?.post {
            if (!target.isAttachedToWindow || !target.isShown) return@post
            val rect = Rect(0, 0, target.width, target.height)
            scrollWizard?.offsetDescendantRectToMyCoords(target, rect)
            scrollWizard?.smoothScrollTo(0, rect.top)
        }
    }

    fun isSplitScreenVisible(): Boolean = layoutSplitScreenMode.isVisible

    fun currentPairingCode(isSplit: Boolean = layoutSplitScreenMode.isVisible): String =
        ActivationInputValidator.validatePairingCode(inputSyncHelper.rawPairingCode(isSplit)).validCodeOrNull.orEmpty()

    fun evaluateDecision(
        state: ProvisioningWizardUiState,
        opState: ActivationOperationState,
        isWifiValid: Boolean,
        hasPendingFreezeRecovery: Boolean = false,
        rawPairingCodeOverride: String? = null
    ): ActivationActionDecision {
        val isSplit = layoutSplitScreenMode.isVisible
        return ActivationActionPolicy.evaluate(
            ActivationActionInput(
                flowMode = WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                screenOwner = ActivationOperationOwner.WIZARD_UI,
                isWifiConnected = isWifiValid,
                isDevOptionsEnabled = state.isDevOptionsEnabled,
                isWirelessDebuggingEnabled = state.isWirelessDebuggingEnabled,
                hasSavedPairingKey = state.hasSavedPairingKey,
                isConnectRecovery = state.isConnectRecovery,
                resumeConnectDiscoveryAttempt = state.resumeConnectDiscoveryAttempt,
                hasPendingFreezeRecovery = hasPendingFreezeRecovery,
                discoveredPairingPort = state.discoveredPairingPort,
                discoveredConnectPort = state.discoveredConnectPort,
                rawPairingCode = rawPairingCodeOverride ?: inputSyncHelper.rawPairingCode(isSplit),
                rawManualPairingPort = inputSyncHelper.rawManualPairingPort(isSplit),
                rawManualConnectPort = inputSyncHelper.rawManualConnectPort(isSplit),
                isManualPortsExpanded = state.isManualPortExpanded,
                isAutoDiscoveryExhausted = state.isAutoDiscoveryExhausted,
                isLocalPromoting = state.isPromoting,
                operationState = opState
            )
        )
    }

    fun updateWifiWarning(isValid: Boolean) {
        cardWifiWarning.visibility = if (isValid) View.GONE else View.VISIBLE
        btnOpenDevOptions.isEnabled = isValid
    }

    fun updateNotificationHealth(
        context: Context,
        readiness: NotificationReadiness,
        isMobileDataAlwaysOn: Boolean = false
    ) {
        guidanceHelper.updateNotificationHealth(context, readiness, isMobileDataAlwaysOn)
    }

    fun applyChecklistPlan(context: Context, plan: WizardChecklistPlan) {
        lastChecklistPlan = plan
        cardWifiWarning.visibility = if (plan.showWifiCard) View.VISIBLE else View.GONE
        val showNotifCard = plan.showNotificationHealthCard ||
            (guidanceHelper.hasAdvisoryHints && !plan.showWifiCard)
        cardNotificationHealthWarning.visibility = if (showNotifCard) View.VISIBLE else View.GONE
        cardStep1?.visibility = if (plan.showLegacyAccountsCard) View.VISIBLE else View.GONE
        cardStep2.visibility = if (plan.showDevOptionsCard) View.VISIBLE else View.GONE
        cardStep3.visibility = if (plan.showWirelessPairingCard) View.VISIBLE else View.GONE
        val showReopenAndGuide = !plan.showDevOptionsCard &&
            plan.showWirelessPairingCard &&
            !plan.showManualPairingInputsByDefault &&
            !isFastPathCardVisible &&
            !isResumeConnectDiscoveryActive
        val preferSplit = plan.emphasizeSplitScreenAsPrimary
        btnStep3ReopenWireless?.visibility = if (showReopenAndGuide && !preferSplit) View.VISIBLE else View.GONE
        btnStep3ReopenWirelessSecondary?.visibility = if (showReopenAndGuide && preferSplit) View.VISIBLE else View.GONE
        layoutStep3GuideSteps?.visibility =
            if (plan.showWirelessPairingCard && !plan.showManualPairingInputsByDefault && !isFastPathCardVisible && !isResumeConnectDiscoveryActive) {
                View.VISIBLE
            } else {
                View.GONE
            }
        applyManualSectionVisibility(plan)
        reapplyOemPermissionVisibility()
        layoutAlternativeMethodsContainer?.visibility =
            if (plan.showAlternativeMethodsSection) View.VISIBLE else View.GONE
        btnToggleAlternativeMethods?.visibility =
            if (plan.autoExpandAlternativesForUsbOnly) View.GONE else View.VISIBLE
        btnToggleAlternativeMethods?.setText(
            if (plan.showAlternativeMethodsSection) R.string.provisioning_btn_hide_alternatives
            else R.string.provisioning_btn_show_alternatives
        )
        cardCompletedSummary?.visibility = if (plan.showCompletedSummaryChip) View.VISIBLE else View.GONE
        if (plan.showCompletedSummaryChip) {
            val summaryRes = if (plan.isAllCoreStepsComplete) {
                R.string.provisioning_completed_steps_all_ready
            } else {
                R.string.provisioning_completed_steps_summary
            }
            tvCompletedStepsSummary?.text = context.getString(
                summaryRes,
                plan.completedStepCount,
                plan.totalCoreStepCount
            )
        }
        if (!plan.showWirelessPairingCard) {
            cardNotificationTip.visibility = View.GONE
        } else if (plan.isSplitScreenPreferred && !cardXiaomiSplitHint.isVisible) {
            cardNotificationTip.visibility = if (plan.showProactiveSplitScreenHint) View.VISIBLE else View.GONE
        }
    }

    private fun applyManualSectionVisibility(plan: WizardChecklistPlan?) {
        val forceShow = plan?.showManualPairingInputsByDefault == true || isResumeConnectDiscoveryActive
        val showSection = forceShow || isManualPairingSectionExpanded
        layoutManualPairingSection?.visibility = if (showSection) View.VISIBLE else View.GONE
        val showToggle = plan?.showWirelessPairingCard != false && !forceShow
        btnToggleManualPairingSection?.visibility = if (showToggle) View.VISIBLE else View.GONE
        btnToggleManualPairingSection?.setText(
            if (isManualPairingSectionExpanded) R.string.provisioning_btn_manual_code_hide
            else R.string.provisioning_btn_manual_code_toggle
        )
    }

    private fun reapplyOemPermissionVisibility() {
        val plan = lastChecklistPlan ?: return
        btnOemPermissionAckDone?.visibility = if (plan.showOemManualAckButton) View.VISIBLE else View.GONE
        if (plan.isPreFlightLoaded) {
            if (!plan.showOemPreFlightCard) {
                cardOemPermissionWarning.visibility = View.GONE
            } else if (!tvOemPermissionWarningTitle.text.isNullOrEmpty()) {
                cardOemPermissionWarning.visibility = View.VISIBLE
            }
        }
    }

    fun updateDevOptionsStatus(
        context: Context,
        devEnabled: Boolean,
        effectivePortFound: Boolean,
        isWirelessStepDone: Boolean = false
    ) {
        btnOpenDevOptions.setText(if (devEnabled) R.string.provisioning_btn_open_dev_options else R.string.provisioning_btn_enable_dev_options)
        tvStep2Desc.setText(if (devEnabled) R.string.provisioning_step2_desc else R.string.provisioning_step2_desc_disabled)
        updateStepperUi(context, effectivePortFound, isWirelessStepDone)
    }

    fun updateStepperUi(
        context: Context,
        portsDiscovered: Boolean,
        isWirelessStepDone: Boolean = false
    ) {
        statusRenderer.updateStepperUi(context, portsDiscovered, isWirelessStepDone)
    }

    fun renderPromotionUi(
        context: Context,
        state: ProvisioningWizardUiState,
        opState: ActivationOperationState = ActivationOperationState(),
        isWifiValid: Boolean = true,
        hasPendingFreezeRecovery: Boolean = false
    ) {
        if (state.isConnectRecovery != wasConnectRecovery && state.manualConnectPort == null) {
            inputSyncHelper.clearConnectPortSilentlyIfUnfocused()
        }
        wasConnectRecovery = state.isConnectRecovery

        val decision = evaluateDecision(
            state = state,
            opState = opState,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = hasPendingFreezeRecovery
        )

        val textRes = when {
            decision.isBusy && state.isCleaningSecondaryUsers -> R.string.provisioning_cleaning_and_activating
            decision.isBusy -> ActivationActionUiStrings.stageLabel(opState.stage)
                ?: R.string.provisioning_in_progress_title
            state.resumeConnectDiscoveryAttempt != null -> R.string.provisioning_connect_recovery_action
            state.isConnectRecovery -> R.string.provisioning_connect_recovery_action
            else -> R.string.provisioning_btn_pair_and_activate
        }
        btnPairAndActivate.setText(textRes)
        btnSplitPairAndActivate.setText(textRes)

        if (decision.shouldAutoExpandManualSection && !isManualPairingSectionExpanded) {
            isManualPairingSectionExpanded = true
            applyManualSectionVisibility(lastChecklistPlan)
        }

        val showManualPorts = decision.showManualPortsInputs
        val toggleVis = if (decision.showManualPortsToggle) View.VISIBLE else View.GONE
        val inputsVis = if (showManualPorts) View.VISIBLE else View.GONE
        val toggleTextRes = if (showManualPorts) {
            R.string.provisioning_manual_port_toggle_hide
        } else {
            R.string.provisioning_manual_port_toggle
        }
        btnToggleManualPorts.visibility = toggleVis
        btnSplitToggleManualPorts.visibility = toggleVis
        btnToggleManualPorts.setText(toggleTextRes)
        btnSplitToggleManualPorts.setText(toggleTextRes)
        btnToggleManualPorts.isEnabled = !decision.isBusy
        btnSplitToggleManualPorts.isEnabled = !decision.isBusy
        layoutManualPorts.visibility = inputsVis
        layoutSplitManualPorts.visibility = inputsVis
        if (showManualPorts && pendingManualFocus != PendingManualFocus.NONE) {
            val target = when (pendingManualFocus) {
                PendingManualFocus.PAIRING_PORT -> if (layoutSplitScreenMode.isVisible) etSplitManualPairingPort else etManualPairingPort
                PendingManualFocus.CONNECT_PORT -> if (layoutSplitScreenMode.isVisible) etSplitManualConnectPort else etManualConnectPort
                PendingManualFocus.NONE -> null
            }
            pendingManualFocus = PendingManualFocus.NONE
            target?.post {
                if (target.isAttachedToWindow && target.isShown) {
                    focusAndScrollTo(target)
                }
            }
        }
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
            inputSyncHelper.clearPairingCodeSilently()
            tvStep3Title?.setText(R.string.provisioning_connect_recovery_title)
            tvSplitModeTitle?.setText(R.string.provisioning_connect_recovery_title)
            tvSplitModeSubtitle?.setText(R.string.provisioning_connect_recovery_subtitle)
            manualHelper.setText(R.string.provisioning_connect_recovery_help)
            splitManualHelper.setText(R.string.provisioning_connect_recovery_help)
        } else {
            tvStep3Title?.setText(R.string.provisioning_step3_title)
            tvSplitModeTitle?.setText(R.string.provisioning_split_mode_title)
            tvSplitModeSubtitle?.setText(R.string.provisioning_split_mode_subtitle)
            manualHelper.setText(R.string.provisioning_manual_port_helper)
            splitManualHelper.setText(R.string.provisioning_manual_port_helper)
        }

        cardStuckNotificationFallback.visibility =
            if (state.shouldSuggestSplitScreenFallback() && !decision.isBusy) View.VISIBLE else View.GONE

        val showFastPath = decision.showFastPathCard
        isFastPathCardVisible = showFastPath
        isResumeConnectDiscoveryActive = state.resumeConnectDiscoveryAttempt != null
        val fastPathVis = if (showFastPath) View.VISIBLE else View.GONE
        layoutFastPath.visibility = fastPathVis
        layoutSplitFastPath.visibility = fastPathVis
        if (showFastPath) {
            // Avoid competing primary buttons when Fast-Path card is active.
            btnStep3ReopenWireless?.visibility = View.GONE
            btnStep3ReopenWirelessSecondary?.visibility = View.GONE
            layoutStep3GuideSteps?.visibility = View.GONE
            val descRes = when (decision.fastPathMode) {
                FastPathActionMode.TRY_CONNECT -> R.string.provisioning_fast_path_desc_ready
                FastPathActionMode.OPEN_WIRELESS_DEBUGGING -> R.string.provisioning_fast_path_desc_enable_wireless
                FastPathActionMode.OPEN_DEV_OPTIONS -> R.string.provisioning_step2_desc_disabled
                FastPathActionMode.HIDDEN -> R.string.provisioning_fast_path_desc_ready
            }
            val btnRes = when (decision.fastPathMode) {
                FastPathActionMode.TRY_CONNECT -> R.string.provisioning_fast_path_btn_activate
                FastPathActionMode.OPEN_WIRELESS_DEBUGGING -> R.string.provisioning_fast_path_btn_enable_wireless
                FastPathActionMode.OPEN_DEV_OPTIONS -> R.string.provisioning_btn_enable_dev_options
                FastPathActionMode.HIDDEN -> R.string.provisioning_fast_path_btn_activate
            }
            tvFastPathTitle.setText(R.string.provisioning_fast_path_title)
            tvSplitFastPathTitle.setText(R.string.provisioning_fast_path_title)
            tvFastPathDesc.setText(descRes)
            tvSplitFastPathDesc.setText(descRes)
            btnFastPathActivate.setText(btnRes)
            btnSplitFastPathActivate.setText(btnRes)
            val manualPortBtnVis = if (decision.showFastPathManualPortAction) View.VISIBLE else View.GONE
            btnFastPathManualPort?.visibility = manualPortBtnVis
            btnSplitFastPathManualPort?.visibility = manualPortBtnVis
            btnFastPathManualPort?.isEnabled = !decision.isBusy
            btnSplitFastPathManualPort?.isEnabled = !decision.isBusy
        }

        inputSyncHelper.restoreManualPortFieldsIfNeeded(state)
        applyActionDecision(context, decision, opState, state.isConnectRecovery)
        updateRadarUi(
            context,
            state,
            isDiscoveryDenied = decision.isPairingDiscoveryDenied || decision.isConnectDiscoveryDenied,
            isDiscoveryUnavailable = decision.isDiscoveryUnavailable
        )
    }

    private fun applyActionDecision(
        context: Context,
        decision: ActivationActionDecision,
        opState: ActivationOperationState,
        isConnectRecovery: Boolean
    ) {
        inputSyncHelper.renderValidationErrors(context, decision.validation, isConnectRecovery)

        val inputsEnabled = !decision.isBusy
        etPairingCode.isEnabled = inputsEnabled
        etSplitPairingCode.isEnabled = inputsEnabled
        etManualPairingPort.isEnabled = inputsEnabled
        etSplitManualPairingPort.isEnabled = inputsEnabled
        etManualConnectPort.isEnabled = inputsEnabled
        etSplitManualConnectPort.isEnabled = inputsEnabled

        btnFastPathActivate.isEnabled = decision.fastPathEnabled
        btnSplitFastPathActivate.isEnabled = decision.fastPathEnabled
        val fastPathReasonRes = if (!decision.fastPathEnabled && decision.showFastPathCard) {
            ActivationActionUiStrings.disabledReasonMessage(decision.fastPathDisabledReason, opState.stage)
        } else {
            null
        }
        applyReasonText(tvFastPathDisabledReason, fastPathReasonRes)
        applyReasonText(tvSplitFastPathDisabledReason, fastPathReasonRes)

        btnPairAndActivate.isEnabled = decision.primaryActionEnabled
        btnSplitPairAndActivate.isEnabled = decision.primaryActionEnabled
        val primaryReasonRes = when {
            decision.showNonCancellableProgressNote -> R.string.provisioning_non_cancellable_note
            !decision.primaryActionEnabled ->
                ActivationActionUiStrings.disabledReasonMessage(decision.primaryDisabledReason, opState.stage)
            else -> null
        }
        applyReasonText(tvPrimaryDisabledReason, primaryReasonRes)
        applyReasonText(tvSplitPrimaryDisabledReason, primaryReasonRes)

        activeCancelOperationId = decision.cancelOperationId
        val cancelVis = if (decision.showCancelAction) View.VISIBLE else View.GONE
        btnCancelOperation?.visibility = cancelVis
        btnSplitCancelOperation?.visibility = cancelVis
        btnCancelOperation?.isEnabled = decision.showCancelAction
        btnSplitCancelOperation?.isEnabled = decision.showCancelAction
    }

    private fun applyReasonText(view: TextView?, @StringRes resId: Int?) {
        if (view == null) return
        if (resId == null) {
            view.visibility = View.GONE
            view.text = ""
        } else {
            view.setText(resId)
            view.visibility = View.VISIBLE
        }
    }

    fun updateRadarUi(
        context: Context,
        state: ProvisioningWizardUiState,
        isDiscoveryDenied: Boolean = false,
        isDiscoveryUnavailable: Boolean = false
    ) {
        statusRenderer.updateRadarUi(context, state, isDiscoveryDenied, isDiscoveryUnavailable)
    }

    fun updateMultiWindowUi(
        context: Context,
        isInMultiWindow: Boolean,
        state: ProvisioningWizardUiState,
        opState: ActivationOperationState = ActivationOperationState()
    ) {
        val showSplit = isInMultiWindow && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        layoutSplitScreenMode.visibility = if (showSplit) View.VISIBLE else View.GONE
        layoutStandardWizard.visibility = if (showSplit) View.GONE else View.VISIBLE
        inputSyncHelper.syncForMultiWindowMode(showSplit)
        val decision = evaluateDecision(state = state, opState = opState, isWifiValid = true)
        updateRadarUi(
            context,
            state,
            isDiscoveryDenied = decision.isPairingDiscoveryDenied || decision.isConnectDiscoveryDenied,
            isDiscoveryUnavailable = decision.isDiscoveryUnavailable
        )
    }

    fun setPromotionButtonsBusy(@StringRes busyTextRes: Int?) {
        if (busyTextRes != null) {
            btnPairAndActivate.isEnabled = false
            btnSplitPairAndActivate.isEnabled = false
            btnFastPathActivate.isEnabled = false
            btnSplitFastPathActivate.isEnabled = false
            btnPairAndActivate.setText(busyTextRes)
            btnSplitPairAndActivate.setText(busyTextRes)
        } else {
            btnPairAndActivate.setText(R.string.provisioning_btn_pair_and_activate)
            btnSplitPairAndActivate.setText(R.string.provisioning_btn_pair_and_activate)
        }
    }

    fun validateInputs(
        context: Context,
        state: ProvisioningWizardUiState,
        opState: ActivationOperationState,
        isBusy: Boolean,
        isWifiValid: Boolean,
        hasPendingFreezeRecovery: Boolean = false
    ) {
        val decision = evaluateDecision(
            state = state.copy(isPromoting = state.isPromoting || isBusy),
            opState = opState,
            isWifiValid = isWifiValid,
            hasPendingFreezeRecovery = hasPendingFreezeRecovery
        )
        applyActionDecision(context, decision, opState, state.isConnectRecovery)
    }

    fun setupOemGuidance(context: Context) {
        guidanceHelper.setupOemGuidance(context, (context as? AppCompatActivity)?.lifecycleScope)
    }

    fun refreshOemPreFlightStatus(activity: AppCompatActivity) {
        guidanceHelper.refreshOemPreFlightStatus(activity)
    }

    fun startOemSettingsObserver(
        activity: AppCompatActivity,
        onOemSettingsChanged: () -> Unit = {},
        onAdbWifiChanged: () -> Unit = {}
    ) {
        val resolver = activity.contentResolver ?: return
        if (oemSettingsObserver == null && oemObserverSetupJob?.isActive != true) {
            val appCtx = activity.applicationContext ?: activity
            oemObserverSetupJob = activity.lifecycleScope.launch {
                try {
                    val profile = ActivationProfileRegistry.warmProfileAsync(appCtx)
                    if (activity.isFinishing || activity.isDestroyed ||
                        !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                        oemSettingsObserver != null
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
                            if (!activity.isFinishing && !activity.isDestroyed &&
                                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                            ) {
                                refreshOemPreFlightStatus(activity)
                                onOemSettingsChanged()
                            }
                        }
                    }
                    var registered = false
                    observableSecureKeys.forEach { key ->
                        val uri = Settings.Secure.getUriFor(key) ?: return@forEach
                        try {
                            resolver.registerContentObserver(uri, false, observer)
                            registered = true
                        } catch (e: Exception) {
                            Timber.tag("AntiPorn_WizBinder").d(e, "Failed registering secure observer for %s", key)
                        }
                    }
                    observableGlobalKeys.forEach { key ->
                        val uri = Settings.Global.getUriFor(key) ?: return@forEach
                        try {
                            resolver.registerContentObserver(uri, false, observer)
                            registered = true
                        } catch (e: Exception) {
                            Timber.tag("AntiPorn_WizBinder").d(e, "Failed registering global observer for %s", key)
                        }
                    }
                    if (registered) {
                        oemSettingsObserver = observer
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag("AntiPorn_WizBinder").w(e, "Failed warming profile for OEM observer")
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
                        if (!activity.isFinishing && !activity.isDestroyed &&
                            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        ) {
                            onAdbWifiChanged()
                        }
                    }
                }
                try {
                    resolver.registerContentObserver(wifiUri, false, observer)
                    adbWifiObserver = observer
                } catch (e: Exception) {
                    Timber.tag("AntiPorn_WizBinder").d(e, "Failed registering adb_wifi_enabled observer")
                }
            }
        }
    }

    fun stopOemSettingsObserver(activity: AppCompatActivity) {
        oemObserverSetupJob?.cancel()
        oemObserverSetupJob = null
        val resolver = activity.contentResolver
        oemSettingsObserver?.let { observer ->
            oemSettingsObserver = null
            try {
                resolver?.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Timber.tag("AntiPorn_WizBinder").d(e, "Failed unregistering OEM settings observer")
            }
        }
        adbWifiObserver?.let { observer ->
            adbWifiObserver = null
            try {
                resolver?.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Timber.tag("AntiPorn_WizBinder").d(e, "Failed unregistering adb_wifi_enabled observer")
            }
        }
    }

    private companion object {
        const val KEY_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    }

    fun setupLegacyPureSite() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            layoutStepper?.visibility = View.GONE
            cardStep2.visibility = View.GONE
            cardStep3.visibility = View.GONE
            cardNotificationTip.visibility = View.GONE
            layoutAlternativeMethodsContainer?.visibility = View.VISIBLE
            btnToggleAlternativeMethods?.visibility = View.GONE
            cardLegacyPureSite?.visibility = View.VISIBLE
            btnOpenPureSite?.setOnClickListener {
                guidanceHelper.openExternalUrl(it.context, R.string.provisioning_webadb_url)
            }
        }
    }
}
