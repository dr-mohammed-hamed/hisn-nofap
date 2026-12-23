package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator.GuardianApprovalStatus
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Instant 1-tap Guardian Approval unlock dialog (Rule A3: zero reason input field).
 * Observes [GuardianApprovalGrantStore.stateVersion] so live approvals automatically emit
 * [RESULT_KEY_READY] while this dialog is open.
 */
class GuardianApprovalUnlockDialogFragment : DialogFragment() {

    private val evaluator = GuardianApprovalEvaluator()
    private var bodyView: TextView? = null
    private var progressRow: LinearLayout? = null
    private var progressLabelView: TextView? = null
    private var btnPrimary: MaterialButton? = null
    private var btnSecondary: MaterialButton? = null
    private var resultEmitted = false
    private var isSubmitting = false
    private var dismissOnStart = false
    private var lastRenderedStatus: GuardianApprovalStatus? = null

    private fun resolveLockStore(): SelfControlLockStore? =
        GlobalContext.getOrNull()?.getOrNull<SelfControlLockStore>()

    private fun resolveGrantStore(): GuardianApprovalGrantStore? =
        GlobalContext.getOrNull()?.getOrNull<GuardianApprovalGrantStore>()
            ?: resolveLockStore()?.guardianApprovalGrantStore

    private fun resolveUnlockRepo(): UnlockRequestRepository? =
        GlobalContext.getOrNull()?.getOrNull<UnlockRequestRepository>()

    private fun resolvePolicy(ctx: Context): DevicePolicyBundle? = runCatching {
        PolicyRepository.getInstance(ctx.applicationContext ?: ctx).getCurrentPolicy()
    }.onFailure {
        Timber.tag(TAG).e(it, "Failed loading policy in GuardianApprovalUnlockDialogFragment")
    }.getOrNull()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val container = buildDialogContent(ctx)
        val policy = resolvePolicy(ctx)
        renderStatus(
            ctx = ctx,
            targetId = targetId,
            requestKey = requestKey,
            status = evaluateCurrentStatus(ctx, targetId, policy),
            policy = policy,
            allowAutoReady = false
        )
        observeGrantUpdates(ctx, targetId, requestKey)
        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_guardian_unlock_title)
            .setView(container)
            .create()
    }

    override fun onStart() {
        super.onStart()
        if (dismissOnStart) {
            dismissOnStart = false
            dismissAllowingStateLoss()
        }
    }

    private fun buildDialogContent(ctx: Context): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (12 * dp).toInt())
        }
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            container.addView(it)
        }
        val card = MaterialCardView(ctx).apply {
            radius = 14 * dp; cardElevation = 0f; strokeWidth = 0
            setCardBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        val tvBody = TextView(ctx).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            val pad = (16 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        card.addView(tvBody)
        container.addView(card)

        val loadingRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isVisible = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (12 * dp).toInt() }
        }
        val spinner = CircularProgressIndicator(ctx).apply {
            isIndeterminate = true; indicatorSize = (20 * dp).toInt(); trackThickness = (3 * dp).toInt()
        }
        val tvProgress = TextView(ctx).apply {
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodySmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = (10 * dp).toInt() }
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        loadingRow.addView(spinner); loadingRow.addView(tvProgress)
        container.addView(loadingRow)

        val touchMin = ctx.resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (16 * dp).toInt() }
        }
        val secondaryBtn = MaterialButton(ctx, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            isAllCaps = false; minHeight = touchMin
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = (8 * dp).toInt() }
        }
        val primaryBtn = MaterialButton(ctx).apply {
            isAllCaps = false; minHeight = touchMin; cornerRadius = (12 * dp).toInt()
        }
        actionsRow.addView(secondaryBtn); actionsRow.addView(primaryBtn)
        container.addView(actionsRow)

        bodyView = tvBody; progressRow = loadingRow; progressLabelView = tvProgress
        btnPrimary = primaryBtn; btnSecondary = secondaryBtn
        return container
    }

    private fun observeGrantUpdates(ctx: Context, targetId: String, requestKey: String) {
        val grantStore = resolveGrantStore()
        val appCtx = ctx.applicationContext ?: ctx
        val policyRepo = runCatching { PolicyRepository.getInstance(appCtx) }
            .onFailure { Timber.tag(TAG).e(it, "Failed resolving PolicyRepository for unlock dialog") }
            .getOrNull()
        if (grantStore == null && policyRepo == null) return

        var lastObservedVersion = grantStore?.stateVersion?.value
        var lastPolicySnapshot = policyRepo?.getCurrentPolicy()?.let { p ->
            p.isSupervised to p.guardianLockModeFor(targetId)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (grantStore != null) {
                    launch {
                        grantStore.stateVersion.collect { version ->
                            if (version == lastObservedVersion) return@collect
                            lastObservedVersion = version
                            if (!isAdded || isSubmitting || resultEmitted) return@collect
                            val currentCtx = context ?: return@collect
                            val policy = resolvePolicy(currentCtx)
                            renderStatus(
                                ctx = currentCtx,
                                targetId = targetId,
                                requestKey = requestKey,
                                status = evaluateCurrentStatus(currentCtx, targetId, policy),
                                policy = policy,
                                allowAutoReady = true
                            )
                        }
                    }
                }
                if (policyRepo != null) {
                    launch {
                        policyRepo.currentPolicyFlow
                            .map { p -> p.isSupervised to p.guardianLockModeFor(targetId) }
                            .distinctUntilChanged()
                            .collect { snapshot ->
                                if (snapshot == lastPolicySnapshot) return@collect
                                lastPolicySnapshot = snapshot
                                if (!isAdded || isSubmitting || resultEmitted) return@collect
                                val currentCtx = context ?: return@collect
                                val policy = resolvePolicy(currentCtx)
                                renderStatus(
                                    ctx = currentCtx,
                                    targetId = targetId,
                                    requestKey = requestKey,
                                    status = evaluateCurrentStatus(currentCtx, targetId, policy),
                                    policy = policy,
                                    allowAutoReady = true
                                )
                            }
                    }
                }
            }
        }
    }

    private fun evaluateCurrentStatus(
        ctx: Context,
        targetId: String,
        policy: DevicePolicyBundle? = resolvePolicy(ctx)
    ): GuardianApprovalStatus {
        val hasLocal = resolveLockStore()?.getRuleFor(targetId)?.activeLocks
            ?.contains(SelfControlLockType.GUARDIAN_APPROVAL) == true
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(ctx.applicationContext ?: ctx)
        return evaluator.evaluate(
            guardianMode = policy?.guardianLockModeFor(targetId),
            hasLocalGuardianApprovalLock = hasLocal,
            state = resolveGrantStore()?.getState(targetId),
            isSupervised = policy?.isSupervised == true,
            nowTrustedMs = nowTrusted,
            isTrusted = TrustedTimeProvider.isTrusted() && nowTrusted > 0L,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    private fun renderStatus(
        ctx: Context,
        targetId: String,
        requestKey: String,
        status: GuardianApprovalStatus,
        policy: DevicePolicyBundle?,
        allowAutoReady: Boolean
    ) {
        val previous = lastRenderedStatus
        lastRenderedStatus = status
        if (allowAutoReady && previous is GuardianApprovalStatus.Pending && status is GuardianApprovalStatus.Ready) {
            completeAndDismiss(requestKey, readyToContinue = true); return
        }
        val label = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId, policy)
        val body = bodyView ?: return; val progress = progressRow ?: return
        val progressText = progressLabelView ?: return
        val primary = btnPrimary ?: return; val secondary = btnSecondary ?: return
        primary.isEnabled = true; secondary.isEnabled = true; primary.isVisible = true

        when (status) {
            GuardianApprovalStatus.HardLocked -> {
                body.setText(R.string.dialog_guardian_unlock_msg_hard)
                progress.isVisible = false; secondary.isVisible = false
                primary.setText(android.R.string.ok)
                primary.setOnClickListener { completeAndDismiss(requestKey, readyToContinue = false) }
            }
            GuardianApprovalStatus.Idle -> bindSendState(
                body, progress, secondary, primary, requestKey,
                ctx.getString(R.string.dialog_guardian_unlock_msg_idle, label),
                R.string.dialog_guardian_unlock_btn_send, targetId
            )
            is GuardianApprovalStatus.Rejected -> bindSendState(
                body, progress, secondary, primary, requestKey,
                ctx.getString(R.string.dialog_guardian_unlock_msg_rejected, label),
                R.string.dialog_guardian_unlock_btn_resend, targetId
            )
            is GuardianApprovalStatus.Pending -> {
                body.text = ctx.getString(R.string.dialog_guardian_unlock_msg_pending, label)
                progress.isVisible = true; progressText.setText(R.string.lock_pill_guardian_pending)
                secondary.isVisible = true; secondary.setText(R.string.dialog_guardian_unlock_btn_cancel_request)
                secondary.setOnClickListener {
                    runRepoAction(
                        targetId = targetId,
                        requestKey = requestKey,
                        successToastRes = R.string.toast_guardian_unlock_cancelled,
                        allowAutoReady = false,
                        progressTextRes = R.string.dialog_guardian_unlock_cancelling
                    ) { repo, _ ->
                        repo.cancelUnlockRequest(targetId)
                    }
                }
                primary.setText(android.R.string.ok)
                primary.setOnClickListener { completeAndDismiss(requestKey, readyToContinue = false) }
            }
            is GuardianApprovalStatus.Ready -> {
                body.text = ctx.getString(R.string.dialog_guardian_unlock_msg_ready, label)
                progress.isVisible = false; secondary.isVisible = true; secondary.setText(android.R.string.cancel)
                secondary.setOnClickListener { completeAndDismiss(requestKey, readyToContinue = false) }
                primary.setText(R.string.dialog_guardian_unlock_btn_continue)
                primary.setOnClickListener { completeAndDismiss(requestKey, readyToContinue = true) }
            }
            GuardianApprovalStatus.Disabled -> {
                emitResult(requestKey, readyToContinue = true, cancelled = false)
                if (dialog == null) dismissOnStart = true else dismissAllowingStateLoss()
            }
        }
    }

    private fun bindSendState(
        body: TextView,
        progress: LinearLayout,
        secondary: MaterialButton,
        primary: MaterialButton,
        requestKey: String,
        message: String,
        primaryTextRes: Int,
        targetId: String
    ) {
        body.text = message; progress.isVisible = false
        secondary.isVisible = true; secondary.setText(android.R.string.cancel)
        secondary.setOnClickListener { completeAndDismiss(requestKey, readyToContinue = false) }
        primary.setText(primaryTextRes)
        primary.setOnClickListener {
            val ctx = context?.applicationContext ?: return@setOnClickListener
            if (!hasInternetConnection(ctx)) {
                Toast.makeText(ctx, R.string.toast_guardian_unlock_offline, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runRepoAction(targetId, requestKey, R.string.toast_guardian_unlock_sent, allowAutoReady = true) { repo, appCtx ->
                val policy = resolvePolicy(appCtx)
                repo.submitUnlockRequest(
                    targetId = targetId,
                    targetLabelAr = LockTargetLabelResolver.resolveTargetLabelForLocale(appCtx, targetId, "ar", policy),
                    targetLabelEn = LockTargetLabelResolver.resolveTargetLabelForLocale(appCtx, targetId, "en", policy),
                    actionSummaryAr = LockTargetLabelResolver.resolveRequestedActionSummary(appCtx, targetId, "ar", policy),
                    actionSummaryEn = LockTargetLabelResolver.resolveRequestedActionSummary(appCtx, targetId, "en", policy)
                )
            }
        }
    }

    private fun runRepoAction(
        targetId: String,
        requestKey: String,
        successToastRes: Int,
        allowAutoReady: Boolean,
        progressTextRes: Int = R.string.dialog_guardian_unlock_sending,
        action: suspend (UnlockRequestRepository, Context) -> Result<*>
    ) {
        if (isSubmitting || !isAdded) return
        val appCtx = context?.applicationContext ?: return
        val repo = resolveUnlockRepo() ?: run {
            Toast.makeText(appCtx, R.string.toast_guardian_unlock_failed, Toast.LENGTH_SHORT).show()
            return
        }
        isSubmitting = true
        btnPrimary?.isEnabled = false; btnSecondary?.isEnabled = false
        progressRow?.isVisible = true; progressLabelView?.setText(progressTextRes)
        lifecycleScope.launch {
            try {
                val result = action(repo, appCtx)
                if (!isAdded) return@launch
                if (result.isSuccess) {
                    Toast.makeText(appCtx, successToastRes, Toast.LENGTH_SHORT).show()
                } else {
                    Timber.tag(TAG).w(result.exceptionOrNull(), "Guardian unlock request action failed")
                    Toast.makeText(appCtx, R.string.toast_guardian_unlock_failed, Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                isSubmitting = false
                if (isAdded && !resultEmitted) {
                    context?.let {
                        val policy = resolvePolicy(it)
                        renderStatus(it, targetId, requestKey, evaluateCurrentStatus(it, targetId, policy), policy, allowAutoReady)
                    }
                }
            }
        }
    }

    private fun hasInternetConnection(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return@runCatching false) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun completeAndDismiss(requestKey: String, readyToContinue: Boolean) {
        emitResult(requestKey, readyToContinue = readyToContinue, cancelled = !readyToContinue)
        dismissAllowingStateLoss()
    }

    override fun onDestroyView() {
        bodyView = null; progressRow = null; progressLabelView = null; btnPrimary = null; btnSecondary = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        emitResult(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY, false, true)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitResult(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY, false, true)
        }
        super.onDismiss(dialog)
    }

    private fun emitResult(requestKey: String, readyToContinue: Boolean, cancelled: Boolean) {
        if (resultEmitted || !isAdded) return
        resultEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(RESULT_KEY_READY to readyToContinue, RESULT_KEY_CANCELLED to cancelled)
        )
    }

    companion object {
        const val TAG = "GuardianApprovalUnlockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "guardian_approval_unlock_result"
        const val RESULT_KEY_READY = "ready"
        const val RESULT_KEY_CANCELLED = "cancelled"

        fun newInstance(
            requestKey: String,
            targetId: String,
            stepBadgeText: String? = null
        ): GuardianApprovalUnlockDialogFragment =
            GuardianApprovalUnlockDialogFragment().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_TARGET_ID to targetId,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText
                )
            }
    }
}
