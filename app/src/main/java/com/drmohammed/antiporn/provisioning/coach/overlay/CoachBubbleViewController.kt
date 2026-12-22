package com.drmohammed.antiporn.provisioning.coach.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.ActivationCoachSessionState
import com.drmohammed.antiporn.provisioning.coach.model.CoachAction
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.coach.model.CoachPanelMode
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Inflates, positions, and renders the collapsed and expanded floating coach overlay views.
 * Strictly keeps [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE] set so Settings windows
 * behind the bubble never lose focus or close the pairing code dialog.
 */
class CoachBubbleViewController(
    context: Context,
    private val windowManager: WindowManager,
    private val stateStore: ActivationCoachStateStore?,
    private val onInteraction: () -> Unit,
    private val onAskAiClick: () -> Unit,
    private val onPickScreenshotClick: () -> Unit,
    private val onCloseClick: () -> Unit,
    private val onOverlayAttachFailed: () -> Unit = {}
) {

    private val themedContext: Context = ContextThemeWrapper(context.withAppLocale(), R.style.Theme_Antiporn)
    private val inflater: LayoutInflater = LayoutInflater.from(themedContext)
    private val touchController = CoachBubbleTouchController(themedContext, windowManager)
    private val maxReplyHeightPx: Int = (MAX_REPLY_HEIGHT_DP * themedContext.resources.displayMetrics.density).toInt()
    private val expandedWidthPx: Int = (EXPANDED_WIDTH_DP * themedContext.resources.displayMetrics.density).toInt()

    private val collapsedRoot: View = inflater.inflate(R.layout.view_coach_bubble_collapsed, null)
    private val expandedRoot: View = inflater.inflate(R.layout.view_coach_bubble_expanded, null)

    private val ivBubbleIcon: ImageView = collapsedRoot.findViewById(R.id.ivBubbleIcon)
    private val pbBubbleLoading: ProgressBar = collapsedRoot.findViewById(R.id.pbBubbleLoading)
    private val tvBubbleCodeBadge: TextView = collapsedRoot.findViewById(R.id.tvBubbleCodeBadge)

    private val layoutHeader: View = expandedRoot.findViewById(R.id.layoutCoachHeader)
    private val tvStepTitle: TextView = expandedRoot.findViewById(R.id.tvCoachStepTitle)
    private val layoutTabs: View = expandedRoot.findViewById(R.id.layoutCoachTabs)
    private val btnTabAi: MaterialButton = expandedRoot.findViewById(R.id.btnTabAi)
    private val btnTabCode: MaterialButton = expandedRoot.findViewById(R.id.btnTabCode)
    private val btnMinimize: ImageButton = expandedRoot.findViewById(R.id.btnCoachMinimize)
    private val btnClose: ImageButton = expandedRoot.findViewById(R.id.btnCoachClose)

    private val layoutAiMode: View = expandedRoot.findViewById(R.id.layoutCoachAiMode)
    private val tvReassurance: TextView = expandedRoot.findViewById(R.id.tvCoachReassurance)
    private val btnAskAi: MaterialButton = expandedRoot.findViewById(R.id.btnCoachAskAi)
    private val btnPickScreenshot: MaterialButton = expandedRoot.findViewById(R.id.btnCoachPickScreenshot)
    private val layoutProgress: View = expandedRoot.findViewById(R.id.layoutCoachProgress)
    private val tvStatus: TextView = expandedRoot.findViewById(R.id.tvCoachStatus)
    private val cardReply: MaterialCardView = expandedRoot.findViewById(R.id.cardCoachReply)
    private val scrollReply: ScrollView = expandedRoot.findViewById(R.id.scrollCoachReply)
    private val tvReplyText: TextView = expandedRoot.findViewById(R.id.tvCoachReplyText)
    private val tvWebBadge: TextView = expandedRoot.findViewById(R.id.tvCoachWebBadge)
    private val btnAction: MaterialButton = expandedRoot.findViewById(R.id.btnCoachAction)
    private val btnAskAgain: MaterialButton = expandedRoot.findViewById(R.id.btnCoachAskAgain)
    private val layoutError: View = expandedRoot.findViewById(R.id.layoutCoachError)
    private val tvErrorText: TextView = expandedRoot.findViewById(R.id.tvCoachErrorText)
    private val btnErrorFallbackPicker: MaterialButton = expandedRoot.findViewById(R.id.btnCoachErrorFallbackPicker)

    private val layoutKeypadMode: View = expandedRoot.findViewById(R.id.layoutCoachKeypadMode)
    private val keypadController = CoachKeypadViewController(
        context = themedContext,
        root = expandedRoot,
        stateStore = stateStore,
        onInteraction = onInteraction,
        onOpenAiHelp = { switchMode(CoachPanelMode.AI_HELP) }
    )

    private var activeRoot: View? = null
    private var activeParams: WindowManager.LayoutParams? = null
    private var isExpanded = false
    private var lastState = ActivationCoachSessionState()
    private var isDestroyed = false
    private var captureHideCount = 0

    init {
        btnMinimize.setOnClickListener { onInteraction(); collapse() }
        btnClose.setOnClickListener { onInteraction(); onCloseClick() }
        btnTabAi.setOnClickListener { onInteraction(); switchMode(CoachPanelMode.AI_HELP) }
        btnTabCode.setOnClickListener { onInteraction(); switchMode(CoachPanelMode.PAIRING_KEYPAD) }
        btnAskAi.setOnClickListener { onInteraction(); onAskAiClick() }
        btnAskAgain.setOnClickListener { onInteraction(); onAskAiClick() }
        btnPickScreenshot.setOnClickListener { onInteraction(); onPickScreenshotClick() }
        btnErrorFallbackPicker.setOnClickListener { onInteraction(); onPickScreenshotClick() }
    }

    fun showCollapsed(): Boolean {
        if (isDestroyed) return false
        isExpanded = false
        return showView(collapsedRoot, ViewGroup.LayoutParams.WRAP_CONTENT, snapOnRelease = true)
    }

    fun expand() {
        if (isDestroyed || isExpanded) return
        if (lastState.hasPairingPort) stateStore?.setPanelMode(CoachPanelMode.PAIRING_KEYPAD)
        if (!showView(expandedRoot, expandedWidthPx, snapOnRelease = false)) {
            if (!showCollapsed()) onOverlayAttachFailed()
            return
        }
        isExpanded = true
        renderCurrent()
    }

    fun collapse() {
        if (isDestroyed || !isExpanded) return
        isExpanded = false
        if (!showView(collapsedRoot, ViewGroup.LayoutParams.WRAP_CONTENT, snapOnRelease = true)) {
            onOverlayAttachFailed()
            return
        }
        renderCurrent()
    }

    fun render(state: ActivationCoachSessionState) {
        if (isDestroyed) return
        lastState = state

        val isBusy = state.aiState is CoachAiState.Capturing || state.aiState is CoachAiState.Analyzing
        ivBubbleIcon.visibility = if (isBusy) View.GONE else View.VISIBLE
        pbBubbleLoading.visibility = if (isBusy) View.VISIBLE else View.GONE
        tvBubbleCodeBadge.visibility = if (state.hasPairingPort) View.VISIBLE else View.GONE

        tvStepTitle.setText(state.wizardStep.labelRes())
        layoutTabs.visibility = if (state.hasPairingPort) View.VISIBLE else View.GONE

        val showKeypad = state.hasPairingPort && state.panelMode == CoachPanelMode.PAIRING_KEYPAD
        layoutAiMode.visibility = if (showKeypad) View.GONE else View.VISIBLE
        layoutKeypadMode.visibility = if (showKeypad) View.VISIBLE else View.GONE
        styleTabButtons(showKeypad)

        tvReassurance.visibility = if (!state.hasShownCaptureReassurance) View.VISIBLE else View.GONE
        renderAiState(state.aiState)
        keypadController.render(state)
    }

    suspend fun <T> withOverlayHiddenForCapture(block: suspend () -> T): T {
        captureHideCount += 1
        activeRoot?.visibility = View.INVISIBLE
        return try {
            delay(CAPTURE_HIDE_DELAY_MS)
            block()
        } finally {
            captureHideCount = (captureHideCount - 1).coerceAtLeast(0)
            if (captureHideCount == 0 && !isDestroyed) {
                activeRoot?.visibility = View.VISIBLE
            }
        }
    }

    fun onConfigurationChanged() {
        val root = activeRoot ?: return
        val params = activeParams ?: return
        root.post {
            if (!isDestroyed) touchController.clampAndApply(root, params, snapHorizontally = !isExpanded)
        }
    }

    fun destroy() {
        isDestroyed = true
        keypadController.destroy()
        removeCurrentView()
    }

    private fun switchMode(mode: CoachPanelMode) {
        stateStore?.setPanelMode(mode)
        renderCurrent()
    }

    private fun renderCurrent() = render(stateStore?.state?.value ?: lastState)

    private fun showView(view: View, width: Int, snapOnRelease: Boolean): Boolean {
        removeCurrentView()
        val params = buildLayoutParams(width)
        val wSpec = if (width > 0) View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            else View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        runCatching { view.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)) }
            .onFailure { Timber.tag(TAG).w(it, "Failed measuring coach overlay view") }
        params.x = touchController.resolveInitialX(view.measuredWidth)
        params.y = touchController.clampY(touchController.lastY, view.measuredHeight)
        view.visibility = if (captureHideCount > 0) View.INVISIBLE else View.VISIBLE

        return try {
            windowManager.addView(view, params)
            activeRoot = view
            activeParams = params
            touchController.attach(
                touchHandle = if (snapOnRelease) view else layoutHeader,
                targetView = view,
                params = params,
                snapOnRelease = snapOnRelease,
                onInteraction = onInteraction,
                onTap = if (snapOnRelease) ({ expand() }) else null
            )
            true
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed adding coach overlay view to WindowManager")
            activeRoot = null
            activeParams = null
            false
        }
    }

    private fun removeCurrentView() {
        touchController.detach()
        val existing = activeRoot ?: return
        activeRoot = null
        activeParams = null
        runCatching { windowManager.removeView(existing) }
            .onFailure { Timber.tag(TAG).w(it, "Failed removing coach overlay view") }
    }

    private fun buildLayoutParams(width: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
    }

    private fun renderAiState(aiState: CoachAiState) {
        val idleOrReady = aiState is CoachAiState.Idle || aiState is CoachAiState.Ready
        btnAskAi.isEnabled = idleOrReady || (aiState is CoachAiState.Error && aiState.canRetry)
        btnPickScreenshot.isEnabled = aiState !is CoachAiState.Capturing && aiState !is CoachAiState.Analyzing
        layoutProgress.visibility = if (aiState is CoachAiState.Capturing || aiState is CoachAiState.Analyzing) View.VISIBLE else View.GONE
        cardReply.visibility = if (aiState is CoachAiState.Ready) View.VISIBLE else View.GONE
        layoutError.visibility = if (aiState is CoachAiState.Error) View.VISIBLE else View.GONE

        when (aiState) {
            is CoachAiState.Idle -> Unit
            is CoachAiState.Capturing -> tvStatus.setText(R.string.coach_status_capturing)
            is CoachAiState.Analyzing -> tvStatus.setText(R.string.coach_status_analyzing)
            is CoachAiState.Ready -> {
                tvReplyText.text = aiState.reply.cleanText
                tvWebBadge.visibility = if (aiState.reply.usedWebSearch) View.VISIBLE else View.GONE
                bindReplyAction(aiState.reply.action)
                btnAskAgain.visibility = View.VISIBLE
                clampReplyScrollHeight()
            }
            is CoachAiState.Error -> {
                tvErrorText.setText(aiState.messageRes)
                btnErrorFallbackPicker.visibility = if (aiState.fallbackToPicker) View.VISIBLE else View.GONE
            }
        }
    }

    private fun bindReplyAction(action: CoachAction?) {
        if (action == null) {
            btnAction.visibility = View.GONE
            btnAction.setOnClickListener(null)
            return
        }
        btnAction.visibility = View.VISIBLE
        btnAction.setText(action.labelRes)
        btnAction.setOnClickListener {
            onInteraction()
            CoachActionExecutor.execute(themedContext, action) { switchMode(CoachPanelMode.PAIRING_KEYPAD) }
        }
    }

    private fun clampReplyScrollHeight() {
        scrollReply.post {
            if (isDestroyed || !scrollReply.isAttachedToWindow) return@post
            val child = scrollReply.getChildAt(0) ?: return@post
            val width = scrollReply.width.takeIf { it > 0 } ?: return@post
            child.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val target = if (child.measuredHeight > maxReplyHeightPx) maxReplyHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
            val lp = scrollReply.layoutParams
            if (lp.height != target) {
                lp.height = target
                scrollReply.layoutParams = lp
            }
        }
    }

    private fun styleTabButtons(isKeypadActive: Boolean) {
        val activeBg = resolveAttrColor(com.google.android.material.R.attr.colorPrimaryContainer)
        val activeText = resolveAttrColor(com.google.android.material.R.attr.colorOnPrimaryContainer)
        val inactiveText = resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        btnTabAi.backgroundTintList = ColorStateList.valueOf(if (isKeypadActive) Color.TRANSPARENT else activeBg)
        btnTabAi.setTextColor(if (isKeypadActive) inactiveText else activeText)
        btnTabCode.backgroundTintList = ColorStateList.valueOf(if (isKeypadActive) activeBg else Color.TRANSPARENT)
        btnTabCode.setTextColor(if (isKeypadActive) activeText else inactiveText)
    }

    private fun resolveAttrColor(attrRes: Int): Int {
        val tv = TypedValue()
        return if (themedContext.theme.resolveAttribute(attrRes, tv, true)) tv.data else 0
    }

    companion object {
        private const val TAG = "Hisn_CoachBubbleView"
        private const val EXPANDED_WIDTH_DP = 296f
        private const val MAX_REPLY_HEIGHT_DP = 190f
        private const val CAPTURE_HIDE_DELAY_MS = 150L
    }
}
