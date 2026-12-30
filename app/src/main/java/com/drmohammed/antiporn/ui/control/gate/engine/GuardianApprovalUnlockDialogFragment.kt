package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.Context
import android.content.DialogInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.data.repository.UnlockRequestRepository
import com.drmohammed.antiporn.databinding.BottomSheetGuardianApprovalUnlockBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.engine.GuardianApprovalEvaluator.GuardianApprovalStatus
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Instant 1-tap Guardian Approval unlock BottomSheet (Rule A3: zero reason input field).
 * Observes [GuardianApprovalGrantStore.stateVersion] so live approvals automatically emit
 * [RESULT_KEY_READY] while this sheet is open.
 */
class GuardianApprovalUnlockDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetGuardianApprovalUnlockBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val evaluator = GuardianApprovalEvaluator()
    private var resultEmitted = false
    private var isSubmitting = false
    private var dismissOnStart = false
    private var lastRenderedStatus: GuardianApprovalStatus? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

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

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetGuardianApprovalUnlockBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isBusy = { isSubmitting }
        ).also { it.attach() }

        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()

        binding.containerGuardianStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            binding.containerGuardianStepBadge.addView(it)
        }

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
    }

    override fun onStart() {
        super.onStart()
        if (dismissOnStart) {
            dismissOnStart = false
            dismissAllowingStateLoss()
        }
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
            p.isEffectivelySupervised to p.guardianLockModeFor(targetId)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (grantStore != null) {
                    launch {
                        grantStore.stateVersion.collect { version ->
                            if (version == lastObservedVersion) return@collect
                            lastObservedVersion = version
                            if (!isAdded || _binding == null || isSubmitting || resultEmitted) return@collect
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
                            .map { p -> p.isEffectivelySupervised to p.guardianLockModeFor(targetId) }
                            .distinctUntilChanged()
                            .collect { snapshot ->
                                if (snapshot == lastPolicySnapshot) return@collect
                                lastPolicySnapshot = snapshot
                                if (!isAdded || _binding == null || isSubmitting || resultEmitted) return@collect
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
            isSupervised = policy?.isEffectivelySupervised == true,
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
        val b = _binding ?: return
        val previous = lastRenderedStatus
        lastRenderedStatus = status
        if (allowAutoReady && previous is GuardianApprovalStatus.Pending && status is GuardianApprovalStatus.Ready) {
            completeAndDismiss(requestKey, readyToContinue = true)
            return
        }
        val allowExitDiscard = arguments?.getBoolean(EXTRA_ALLOW_EXIT_DISCARD, false) == true
        val label = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId, policy)
        b.btnGuardianUnlockPrimary.isEnabled = true
        b.btnGuardianUnlockSecondary.isEnabled = true
        b.btnGuardianUnlockPrimary.isVisible = true

        when (status) {
            GuardianApprovalStatus.HardLocked -> {
                b.tvGuardianUnlockBody.setText(R.string.dialog_guardian_unlock_msg_hard)
                b.rowGuardianUnlockProgress.isVisible = false
                b.btnGuardianUnlockSecondary.isVisible = false
                b.btnGuardianUnlockPrimary.setText(android.R.string.ok)
                b.btnGuardianUnlockPrimary.setOnClickListener {
                    completeAndDismiss(requestKey, readyToContinue = false)
                }
            }
            GuardianApprovalStatus.Idle -> bindSendState(
                requestKey = requestKey,
                message = ctx.getString(R.string.dialog_guardian_unlock_msg_idle, label),
                primaryTextRes = R.string.dialog_guardian_unlock_btn_send,
                targetId = targetId
            )
            is GuardianApprovalStatus.Rejected -> bindSendState(
                requestKey = requestKey,
                message = ctx.getString(R.string.dialog_guardian_unlock_msg_rejected, label),
                primaryTextRes = R.string.dialog_guardian_unlock_btn_resend,
                targetId = targetId
            )
            is GuardianApprovalStatus.Pending -> {
                b.tvGuardianUnlockBody.text = ctx.getString(R.string.dialog_guardian_unlock_msg_pending, label)
                b.rowGuardianUnlockProgress.isVisible = true
                b.tvGuardianUnlockProgress.setText(R.string.lock_pill_guardian_pending)
                b.btnGuardianUnlockPrimary.setText(
                    if (allowExitDiscard) R.string.gate_delayed_unlock_understood_exit else android.R.string.ok
                )
                b.btnGuardianUnlockPrimary.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    completeAndDismiss(requestKey, readyToContinue = false, exitDiscard = allowExitDiscard)
                }
                b.btnGuardianUnlockSecondary.isVisible = true
                b.btnGuardianUnlockSecondary.setText(R.string.dialog_guardian_unlock_btn_cancel_request)
                b.btnGuardianUnlockSecondary.setOnClickListener {
                    runRepoAction(
                        targetId = targetId,
                        requestKey = requestKey,
                        successMsgRes = R.string.toast_guardian_unlock_cancelled,
                        allowAutoReady = false,
                        progressTextRes = R.string.dialog_guardian_unlock_cancelling
                    ) { repo, _ ->
                        repo.cancelUnlockRequest(targetId)
                    }
                }
            }
            is GuardianApprovalStatus.Ready -> {
                b.tvGuardianUnlockBody.text = ctx.getString(R.string.dialog_guardian_unlock_msg_ready_persistent, label)
                b.rowGuardianUnlockProgress.isVisible = false
                b.btnGuardianUnlockPrimary.setText(R.string.dialog_guardian_unlock_btn_continue)
                b.btnGuardianUnlockPrimary.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    completeAndDismiss(requestKey, readyToContinue = true)
                }
                b.btnGuardianUnlockSecondary.isVisible = true
                b.btnGuardianUnlockSecondary.setText(R.string.dialog_guardian_unlock_btn_revoke_grant)
                b.btnGuardianUnlockSecondary.setOnClickListener {
                    revokeReadyGrant(targetId, requestKey)
                }
            }
            GuardianApprovalStatus.Disabled -> {
                emitResult(requestKey, readyToContinue = true, cancelled = false)
                if (dialog == null) dismissOnStart = true else dismissGuard?.markCompletedAndDismiss()
            }
        }
    }

    private fun bindSendState(
        requestKey: String,
        message: String,
        primaryTextRes: Int,
        targetId: String
    ) {
        val b = _binding ?: return
        b.tvGuardianUnlockBody.text = message
        b.rowGuardianUnlockProgress.isVisible = false
        b.btnGuardianUnlockSecondary.isVisible = true
        b.btnGuardianUnlockSecondary.setText(android.R.string.cancel)
        b.btnGuardianUnlockSecondary.setOnClickListener {
            if (isSubmitting) return@setOnClickListener
            completeAndDismiss(requestKey, readyToContinue = false)
        }
        b.btnGuardianUnlockPrimary.setText(primaryTextRes)
        b.btnGuardianUnlockPrimary.setOnClickListener {
            val ctx = context?.applicationContext ?: return@setOnClickListener
            if (!hasInternetConnection(ctx)) {
                HisnFeedback.show(
                    b.root,
                    R.string.toast_guardian_unlock_offline,
                    HisnFeedback.Severity.WARNING
                )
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

    private fun revokeReadyGrant(targetId: String, requestKey: String) {
        if (isSubmitting || !isAdded || _binding == null) return
        isSubmitting = true
        dismissGuard?.syncState()
        binding.btnGuardianUnlockPrimary.isEnabled = false
        binding.btnGuardianUnlockSecondary.isEnabled = false
        binding.rowGuardianUnlockProgress.isVisible = true
        binding.tvGuardianUnlockProgress.setText(R.string.dialog_guardian_unlock_cancelling)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (repoResult, locallyConsumed) = withContext(Dispatchers.IO + NonCancellable) {
                    val repo = resolveUnlockRepo()
                    val remoteResult = repo?.markGrantConsumed(targetId)
                    val grantStore = resolveGrantStore()
                    val consumed = if (remoteResult == null || remoteResult.isFailure) {
                        grantStore?.consumeGrant(targetId) != null ||
                            grantStore?.getState(targetId)?.requestStatus ==
                            com.drmohammed.antiporn.ui.control.gate.model.UnlockRequestStatus.CONSUMED
                    } else {
                        true
                    }
                    remoteResult to consumed
                }
                if (!isAdded) return@launch
                if (repoResult != null && repoResult.isFailure) {
                    Timber.tag(TAG).w(
                        repoResult.exceptionOrNull(),
                        "Remote markGrantConsumed failed for %s (locallyConsumed=%s)",
                        targetId,
                        locallyConsumed
                    )
                }
                if (!locallyConsumed) {
                    if (_binding != null) {
                        HisnFeedback.show(
                            binding.root,
                            R.string.toast_guardian_unlock_failed,
                            HisnFeedback.Severity.ERROR
                        )
                    }
                    return@launch
                }
                showFeedbackOnHostOrSheet(
                    R.string.toast_guardian_grant_revoked,
                    HisnFeedback.Severity.INFO
                )
                completeAndDismiss(requestKey, readyToContinue = false, exitDiscard = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Unexpected error executing guardian unlock action")
                if (isAdded && _binding != null) {
                    HisnFeedback.show(
                        binding.root,
                        R.string.toast_guardian_unlock_failed,
                        HisnFeedback.Severity.ERROR
                    )
                }
            } finally {
                isSubmitting = false
                dismissGuard?.syncState()
                if (isAdded && _binding != null && !resultEmitted) {
                    binding.rowGuardianUnlockProgress.isVisible = false
                    binding.btnGuardianUnlockPrimary.isEnabled = true
                    binding.btnGuardianUnlockSecondary.isEnabled = true
                }
            }
        }
    }

    private fun runRepoAction(
        targetId: String,
        requestKey: String,
        successMsgRes: Int,
        allowAutoReady: Boolean,
        progressTextRes: Int = R.string.dialog_guardian_unlock_sending,
        action: suspend (UnlockRequestRepository, Context) -> Result<*>
    ) {
        if (isSubmitting || !isAdded || _binding == null) return
        val appCtx = context?.applicationContext ?: return
        val repo = resolveUnlockRepo() ?: run {
            HisnFeedback.show(
                binding.root,
                R.string.toast_guardian_unlock_failed,
                HisnFeedback.Severity.ERROR
            )
            return
        }
        isSubmitting = true
        dismissGuard?.syncState()
        binding.btnGuardianUnlockPrimary.isEnabled = false
        binding.btnGuardianUnlockSecondary.isEnabled = false
        binding.rowGuardianUnlockProgress.isVisible = true
        binding.tvGuardianUnlockProgress.setText(progressTextRes)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO + NonCancellable) {
                    action(repo, appCtx)
                }
                if (!isAdded || _binding == null) return@launch
                if (result.isSuccess) {
                    HisnFeedback.show(binding.root, successMsgRes, HisnFeedback.Severity.SUCCESS)
                } else {
                    Timber.tag(TAG).w(result.exceptionOrNull(), "Guardian unlock request action failed")
                    HisnFeedback.show(
                        binding.root,
                        R.string.toast_guardian_unlock_failed,
                        HisnFeedback.Severity.ERROR
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Unexpected error executing guardian unlock action")
                if (isAdded && _binding != null) {
                    HisnFeedback.show(
                        binding.root,
                        R.string.toast_guardian_unlock_failed,
                        HisnFeedback.Severity.ERROR
                    )
                }
            } finally {
                isSubmitting = false
                dismissGuard?.syncState()
                if (isAdded && _binding != null && !resultEmitted) {
                    context?.let {
                        val policy = resolvePolicy(it)
                        renderStatus(
                            it,
                            targetId,
                            requestKey,
                            evaluateCurrentStatus(it, targetId, policy),
                            policy,
                            allowAutoReady
                        )
                    }
                }
            }
        }
    }

    private fun showFeedbackOnHostOrSheet(msgRes: Int, severity: HisnFeedback.Severity) {
        val hostView = activity?.findViewById<View>(android.R.id.content)
        val anchor = hostView ?: _binding?.root ?: return
        HisnFeedback.show(anchor, msgRes, severity)
    }

    private fun hasInternetConnection(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return@runCatching false)
            ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun completeAndDismiss(
        requestKey: String,
        readyToContinue: Boolean,
        exitDiscard: Boolean = false
    ) {
        emitResult(requestKey, readyToContinue = readyToContinue, cancelled = !readyToContinue, exitDiscard = exitDiscard)
        dismissGuard?.markCompletedAndDismiss()
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        _binding = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
        emitResult(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY, false, true, false)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitResult(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY, false, true, false)
        }
        super.onDismiss(dialog)
    }

    private fun emitResult(
        requestKey: String,
        readyToContinue: Boolean,
        cancelled: Boolean,
        exitDiscard: Boolean = false
    ) {
        if (resultEmitted || !isAdded) return
        resultEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(
                RESULT_KEY_READY to readyToContinue,
                RESULT_KEY_CANCELLED to cancelled,
                RESULT_KEY_EXIT_DISCARD to exitDiscard
            )
        )
    }

    companion object {
        const val TAG = "GuardianApprovalUnlockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val EXTRA_ALLOW_EXIT_DISCARD = "allow_exit_discard"
        const val DEFAULT_REQUEST_KEY = "guardian_approval_unlock_result"
        const val RESULT_KEY_READY = "ready"
        const val RESULT_KEY_CANCELLED = "cancelled"
        const val RESULT_KEY_EXIT_DISCARD = "exit_discard"

        fun newInstance(
            requestKey: String,
            targetId: String,
            stepBadgeText: String? = null,
            allowExitDiscard: Boolean = false
        ): GuardianApprovalUnlockDialogFragment =
            GuardianApprovalUnlockDialogFragment().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_TARGET_ID to targetId,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText,
                    EXTRA_ALLOW_EXIT_DISCARD to allowExitDiscard
                )
            }
    }
}
