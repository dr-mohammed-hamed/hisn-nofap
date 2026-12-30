package com.drmohammed.antiporn.ui.control.gate.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.databinding.BottomSheetDelayedUnlockBinding
import com.drmohammed.antiporn.databinding.BottomSheetGateBlockedBinding
import com.drmohammed.antiporn.databinding.BottomSheetGateChooseLockBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

internal fun createGateStepBadgeView(ctx: Context, stepBadgeText: String?): View? {
    val badge = stepBadgeText?.takeIf { it.isNotBlank() } ?: return null
    val dp = ctx.resources.displayMetrics.density
    val bgColor = MaterialColors.getColor(
        ctx,
        com.google.android.material.R.attr.colorPrimaryContainer,
        ContextCompat.getColor(ctx, android.R.color.transparent)
    )
    val textColor = MaterialColors.getColor(
        ctx,
        com.google.android.material.R.attr.colorOnPrimaryContainer,
        MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSurface,
            ContextCompat.getColor(ctx, android.R.color.transparent)
        )
    )
    return MaterialCardView(ctx).apply {
        radius = 8 * dp
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(bgColor)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (8 * dp).toInt()
            gravity = Gravity.START
        }
        addView(TextView(ctx).apply {
            text = badge
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_Overline)
            setTextColor(textColor)
            setPaddingRelative(
                (10 * dp).toInt(),
                (4 * dp).toInt(),
                (10 * dp).toInt(),
                (4 * dp).toInt()
            )
            gravity = Gravity.CENTER
        })
    }
}

class GateChooseLockDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetGateChooseLockBinding? = null
    private val binding get() = requireNotNull(_binding)

    private var selected = false
    private var cancelEmitted = false
    private var chargerReceiver: BroadcastReceiver? = null
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetGateChooseLockBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW
        ).also { it.attach() }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW
        ).also { it.attach() }

        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val labels = arguments?.getStringArray(EXTRA_LABELS).orEmpty()
        val footer = arguments?.getString(EXTRA_FOOTER)
        val delayedTargetId = arguments?.getString(EXTRA_DELAYED_TARGET_ID).orEmpty()
        val dp = ctx.resources.displayMetrics.density

        binding.containerChooseStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            binding.containerChooseStepBadge.addView(it)
        }

        binding.cardChooseFooter.isVisible = !footer.isNullOrBlank()
        if (!footer.isNullOrBlank()) {
            binding.tvChooseFooter.text = footer
        }

        binding.layoutChooseLockButtons.removeAllViews()
        val minBtnHeight = (48 * dp).toInt()
        val btnMarginTop = (8 * dp).toInt()
        labels.forEachIndexed { which, label ->
            val button = MaterialButton(
                ctx,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = label
                isAllCaps = false
                minHeight = minBtnHeight
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = btnMarginTop }
                setOnClickListener {
                    if (!selected && isAdded) {
                        selected = true
                        parentFragmentManager.setFragmentResult(
                            requestKey,
                            bundleOf(RESULT_KEY_SELECTED_INDEX to which)
                        )
                        dismissGuard?.markCompletedAndDismiss()
                    }
                }
            }
            binding.layoutChooseLockButtons.addView(button)
        }

        binding.btnChooseOpenDelayed.isVisible = delayedTargetId.isNotBlank()
        binding.btnChooseOpenDelayed.setOnClickListener {
            if (!selected && isAdded) {
                selected = true
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(RESULT_KEY_OPEN_DELAYED to true)
                )
                dismissGuard?.markCompletedAndDismiss()
            }
        }
        binding.btnChooseCancel.setOnClickListener {
            emitCancelled(requestKey)
            dismissGuard?.markCompletedAndDismiss()
        }
    }

    override fun onStart() {
        super.onStart()
        val watchCharger = arguments?.getBoolean(EXTRA_WATCH_CHARGER, false) ?: false
        if (watchCharger && chargerReceiver == null) {
            val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                    val isCharging = (plugged and (
                        BatteryManager.BATTERY_PLUGGED_AC or
                            BatteryManager.BATTERY_PLUGGED_USB or
                            BatteryManager.BATTERY_PLUGGED_WIRELESS
                        )) != 0
                    if (isCharging && !selected && isAdded) {
                        selected = true
                        parentFragmentManager.setFragmentResult(
                            requestKey,
                            bundleOf(RESULT_KEY_CONDITION_SATISFIED to true)
                        )
                        dismissGuard?.markCompletedAndDismiss()
                    }
                }
            }
            chargerReceiver = receiver
            requireContext().registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
    }

    override fun onStop() {
        chargerReceiver?.let { receiver ->
            try {
                requireContext().unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                Timber.tag(TAG).d(e, "Charger receiver was already unregistered")
            }
            chargerReceiver = null
        }
        super.onStop()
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
        emitCancelled(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitCancelled(arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY)
        }
        super.onDismiss(dialog)
    }

    private fun emitCancelled(requestKey: String) {
        if (selected || cancelEmitted || !isAdded) return
        cancelEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(RESULT_KEY_CANCELLED to true)
        )
    }

    companion object {
        const val TAG = "GateChooseLockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_LABELS = "labels"
        const val EXTRA_FOOTER = "footer"
        const val EXTRA_WATCH_CHARGER = "watch_charger"
        const val EXTRA_DELAYED_TARGET_ID = "delayed_target_id"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "gate_choose_lock_result"
        const val RESULT_KEY_SELECTED_INDEX = "selected_index"
        const val RESULT_KEY_CONDITION_SATISFIED = "condition_satisfied"
        const val RESULT_KEY_OPEN_DELAYED = "open_delayed"
        const val RESULT_KEY_CANCELLED = "cancelled"

        fun newInstance(
            requestKey: String,
            labels: Array<String>,
            footer: String?,
            watchCharger: Boolean = false,
            delayedTargetId: String? = null,
            stepBadgeText: String? = null
        ): GateChooseLockDialogFragment = GateChooseLockDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_REQUEST_KEY to requestKey,
                EXTRA_LABELS to labels,
                EXTRA_FOOTER to footer,
                EXTRA_WATCH_CHARGER to watchCharger,
                EXTRA_DELAYED_TARGET_ID to delayedTargetId,
                EXTRA_STEP_BADGE_TEXT to stepBadgeText
            )
        }
    }
}

class GateBlockedConditionsDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetGateBlockedBinding? = null
    private val binding get() = requireNotNull(_binding)

    private var actionEmitted = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetGateBlockedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW
        ).also { it.attach() }

        val ctx = requireContext()
        val message = arguments?.getString(EXTRA_MESSAGE).orEmpty()
        val showSyncTime = arguments?.getBoolean(EXTRA_SHOW_SYNC_TIME, false) == true
        val allowExitDiscard = arguments?.getBoolean(EXTRA_ALLOW_EXIT_DISCARD, false) == true
        val delayedTargetId = arguments?.getString(EXTRA_DELAYED_TARGET_ID).orEmpty()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY).orEmpty()
        val stepBadgeText = arguments?.getString(EXTRA_STEP_BADGE_TEXT)?.takeIf { it.isNotBlank() }

        binding.containerBlockedStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, stepBadgeText)?.let {
            binding.containerBlockedStepBadge.addView(it)
            binding.containerBlockedStepBadge.isVisible = true
        } ?: run {
            binding.containerBlockedStepBadge.isVisible = false
        }
        binding.tvBlockedTitle.setText(R.string.gate_blocked_conditions_title)
        binding.tvBlockedMessage.text = message

        binding.btnBlockedPrimary.setText(
            if (allowExitDiscard) R.string.gate_delayed_unlock_understood_exit else android.R.string.ok
        )
        binding.btnBlockedPrimary.setOnClickListener {
            emitDismissed(requestKey, openDelayed = false, exitDiscard = allowExitDiscard)
            dismissGuard?.markCompletedAndDismiss()
        }

        if (delayedTargetId.isNotBlank() && requestKey.isNotBlank()) {
            binding.btnBlockedSecondary.isVisible = true
            binding.btnBlockedSecondary.setText(R.string.gate_delayed_unlock_title)
            binding.btnBlockedSecondary.setOnClickListener {
                emitDismissed(requestKey, openDelayed = true, exitDiscard = false)
                dismissGuard?.markCompletedAndDismiss()
            }
        } else if (showSyncTime) {
            binding.btnBlockedSecondary.isVisible = true
            binding.btnBlockedSecondary.setText(R.string.gate_sync_time_now)
            binding.btnBlockedSecondary.setOnClickListener {
                val appCtx = ctx.applicationContext ?: ctx
                val hostRef = WeakReference(activity)
                TrustedTimeProvider.syncNowAsync(appCtx) { ok ->
                    val toastRes = if (ok) R.string.gate_sync_time_success else R.string.gate_sync_time_failed
                    val severity = if (ok) HisnFeedback.Severity.SUCCESS else HisnFeedback.Severity.WARNING
                    val host = hostRef.get()
                    if (host != null && !host.isFinishing && !host.isDestroyed) {
                        host.runOnUiThread {
                            if (!host.isFinishing && !host.isDestroyed) {
                                val shown = HisnFeedback.show(
                                    host.findViewById<View>(android.R.id.content),
                                    toastRes,
                                    severity
                                )
                                if (!shown) {
                                    Toast.makeText(appCtx, toastRes, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    } else {
                        Toast.makeText(appCtx, toastRes, Toast.LENGTH_SHORT).show()
                    }
                }
                emitDismissed(requestKey, openDelayed = false, exitDiscard = false)
                dismissGuard?.markCompletedAndDismiss()
            }
        } else {
            binding.btnBlockedSecondary.isVisible = false
        }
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
        emitDismissed(arguments?.getString(EXTRA_REQUEST_KEY).orEmpty(), openDelayed = false, exitDiscard = false)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitDismissed(arguments?.getString(EXTRA_REQUEST_KEY).orEmpty(), openDelayed = false, exitDiscard = false)
        }
        super.onDismiss(dialog)
    }

    private fun emitDismissed(requestKey: String, openDelayed: Boolean, exitDiscard: Boolean = false) {
        if (actionEmitted || requestKey.isBlank() || !isAdded) return
        actionEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(
                RESULT_KEY_OPEN_DELAYED to openDelayed,
                RESULT_KEY_EXIT_DISCARD to exitDiscard
            )
        )
    }

    companion object {
        const val TAG = "GateBlockedConditionsDialog"
        const val RESULT_KEY_OPEN_DELAYED = "open_delayed"
        const val RESULT_KEY_EXIT_DISCARD = "exit_discard"
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_SHOW_SYNC_TIME = "show_sync_time"
        private const val EXTRA_ALLOW_EXIT_DISCARD = "allow_exit_discard"
        private const val EXTRA_DELAYED_TARGET_ID = "delayed_target_id"
        private const val EXTRA_REQUEST_KEY = "request_key"
        private const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"

        fun newInstance(
            message: String,
            showSyncTimeButton: Boolean = false,
            delayedTargetId: String? = null,
            requestKey: String? = null,
            stepBadgeText: String? = null,
            allowExitDiscard: Boolean = false
        ): GateBlockedConditionsDialogFragment =
            GateBlockedConditionsDialogFragment().apply {
                arguments = bundleOf(
                    EXTRA_MESSAGE to message,
                    EXTRA_SHOW_SYNC_TIME to showSyncTimeButton,
                    EXTRA_DELAYED_TARGET_ID to delayedTargetId,
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText,
                    EXTRA_ALLOW_EXIT_DISCARD to allowExitDiscard
                )
            }
    }
}

class DelayedUnlockDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetDelayedUnlockBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var resultEmitted = false
    private var isSubmitting = false
    private var wasInitiallyReady = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    private fun resolveStore(): SelfControlLockStore? =
        GlobalContext.getOrNull()?.getOrNull<SelfControlLockStore>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetDelayedUnlockBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW
        ).also { it.attach() }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isBusy = { isSubmitting }
        ).also { it.attach() }

        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val store = resolveStore()
        val status = store?.getDelayedUnlockStatus(targetId)
            ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
        wasInitiallyReady = status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready

        binding.containerDelayedStepBadge.removeAllViews()
        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            binding.containerDelayedStepBadge.addView(it)
        }

        bindStatusAndActions(ctx, requestKey, targetId, store, status)
    }

    private fun bindStatusAndActions(
        ctx: Context,
        requestKey: String,
        targetId: String,
        store: SelfControlLockStore?,
        status: DelayedUnlockEvaluator.DelayedUnlockStatus
    ) {
        if (_binding == null) return
        renderStatus(ctx, status)

        when (status) {
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> {
                binding.btnDelayedPositive.setText(R.string.gate_delayed_unlock_start_action)
                binding.btnDelayedPositive.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    isSubmitting = true
                    dismissGuard?.syncState()
                    binding.btnDelayedPositive.isEnabled = false
                    binding.btnDelayedNegative.isEnabled = false
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val (started, updatedStatus) = withContext(Dispatchers.IO + NonCancellable) {
                                val ok = store?.requestDelayedUnlock(targetId) == true
                                ok to (store?.getDelayedUnlockStatus(targetId)
                                    ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled)
                            }
                            if (!isAdded || _binding == null) return@launch
                            if (started) {
                                wasInitiallyReady = updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
                                bindStatusAndActions(requireContext(), requestKey, targetId, store, updatedStatus)
                                if (updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
                                    startTickLoop(targetId, requestKey)
                                }
                            } else if (
                                updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending ||
                                updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
                            ) {
                                wasInitiallyReady = updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready
                                bindStatusAndActions(requireContext(), requestKey, targetId, store, updatedStatus)
                                if (updatedStatus is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
                                    startTickLoop(targetId, requestKey)
                                }
                            } else {
                                emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                                dismissGuard?.markCompletedAndDismiss()
                            }
                        } finally {
                            isSubmitting = false
                            dismissGuard?.syncState()
                            if (isAdded && _binding != null) {
                                binding.btnDelayedPositive.isEnabled = true
                                binding.btnDelayedNegative.isEnabled = true
                            }
                        }
                    }
                }
                binding.btnDelayedNegative.isVisible = true
                binding.btnDelayedNegative.setText(android.R.string.cancel)
                binding.btnDelayedNegative.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                    dismissGuard?.markCompletedAndDismiss()
                }
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                binding.btnDelayedPositive.setText(R.string.gate_delayed_unlock_understood_exit)
                binding.btnDelayedPositive.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true, exitDiscard = true)
                    dismissGuard?.markCompletedAndDismiss()
                }
                binding.btnDelayedNegative.isVisible = true
                binding.btnDelayedNegative.setText(R.string.gate_delayed_unlock_cancel_action)
                binding.btnDelayedNegative.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    isSubmitting = true
                    dismissGuard?.syncState()
                    binding.btnDelayedPositive.isEnabled = false
                    binding.btnDelayedNegative.isEnabled = false
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO + NonCancellable) {
                                store?.cancelDelayedUnlock(targetId)
                            }
                            emitResult(requestKey, started = false, readyToContinue = false, cancelled = true, exitDiscard = false)
                            if (isAdded) dismissGuard?.markCompletedAndDismiss()
                        } finally {
                            isSubmitting = false
                            dismissGuard?.syncState()
                            if (isAdded && _binding != null) {
                                binding.btnDelayedPositive.isEnabled = true
                                binding.btnDelayedNegative.isEnabled = true
                            }
                        }
                    }
                }
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                binding.btnDelayedPositive.setText(R.string.gate_delayed_unlock_continue_action)
                binding.btnDelayedPositive.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    emitResult(requestKey, started = false, readyToContinue = true, cancelled = false)
                    dismissGuard?.markCompletedAndDismiss()
                }
                binding.btnDelayedNegative.isVisible = true
                binding.btnDelayedNegative.setText(R.string.gate_delayed_unlock_cancel_action)
                binding.btnDelayedNegative.setOnClickListener {
                    if (isSubmitting) return@setOnClickListener
                    isSubmitting = true
                    dismissGuard?.syncState()
                    binding.btnDelayedPositive.isEnabled = false
                    binding.btnDelayedNegative.isEnabled = false
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO + NonCancellable) {
                                store?.cancelDelayedUnlock(targetId)
                            }
                            emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                            if (isAdded) dismissGuard?.markCompletedAndDismiss()
                        } finally {
                            isSubmitting = false
                            dismissGuard?.syncState()
                            if (isAdded && _binding != null) {
                                binding.btnDelayedPositive.isEnabled = true
                                binding.btnDelayedNegative.isEnabled = true
                            }
                        }
                    }
                }
            }
            DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> {
                binding.btnDelayedPositive.setText(android.R.string.ok)
                binding.btnDelayedPositive.setOnClickListener {
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                    dismissGuard?.markCompletedAndDismiss()
                }
                binding.btnDelayedNegative.isVisible = false
            }
        }
    }

    private fun startTickLoop(targetId: String, requestKey: String) {
        tickRunnable?.let { handler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (!isAdded || _binding == null) return
                val ctx = context ?: return
                val status = resolveStore()?.getDelayedUnlockStatus(targetId)
                    ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
                renderStatus(ctx, status)
                if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
                    handler.postDelayed(this, 1_000L)
                } else if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready) {
                    emitResult(requestKey, started = false, readyToContinue = true, cancelled = false)
                    dismissGuard?.markCompletedAndDismiss()
                }
            }
        }
        tickRunnable = runnable
        handler.postDelayed(runnable, 1_000L)
    }

    override fun onStart() {
        super.onStart()
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val initial = resolveStore()?.getDelayedUnlockStatus(targetId)
            ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
        context?.let { renderStatus(it, initial) }
        when (initial) {
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                startTickLoop(targetId, requestKey)
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                if (!wasInitiallyReady) {
                    emitResult(requestKey, started = false, readyToContinue = true, cancelled = false)
                    dismissGuard?.markCompletedAndDismiss()
                }
            }
            else -> Unit
        }
    }

    private fun renderStatus(
        context: Context,
        status: DelayedUnlockEvaluator.DelayedUnlockStatus
    ) {
        if (_binding == null) return
        binding.tvDelayedBody.text = formatStatusBody(context, status)
        if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
            val totalDelayMs = TimeUnit.HOURS.toMillis(status.delayHours.toLong()).coerceAtLeast(1L)
            val elapsedMs = (totalDelayMs - status.remainingMs).coerceIn(0L, totalDelayMs)
            val progress = ((elapsedMs * 100) / totalDelayMs).toInt().coerceIn(0, 100)
            binding.progressDelayedCountdown.isVisible = true
            binding.progressDelayedCountdown.setProgressCompat(progress, true)
        } else {
            binding.progressDelayedCountdown.isVisible = false
        }
    }

    override fun onStop() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
        super.onStop()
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
        emitResult(
            arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY,
            started = false,
            readyToContinue = false,
            cancelled = true
        )
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitResult(
                arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY,
                started = false,
                readyToContinue = false,
                cancelled = true
            )
        }
        super.onDismiss(dialog)
    }

    private fun emitResult(
        requestKey: String,
        started: Boolean,
        readyToContinue: Boolean,
        cancelled: Boolean,
        exitDiscard: Boolean = false
    ) {
        if (resultEmitted || !isAdded) return
        resultEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(
                RESULT_KEY_STARTED to started,
                RESULT_KEY_READY to readyToContinue,
                RESULT_KEY_CANCELLED to cancelled,
                RESULT_KEY_EXIT_DISCARD to exitDiscard
            )
        )
    }

    private fun formatStatusBody(
        context: Context,
        status: DelayedUnlockEvaluator.DelayedUnlockStatus
    ): String = when (status) {
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> context.getString(
            R.string.gate_delayed_unlock_idle_body,
            formatDuration(context, TimeUnit.HOURS.toMillis(status.delayHours.toLong()))
        )
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> context.getString(
            R.string.gate_delayed_unlock_pending_eta_body,
            LockTargetLabelResolver.formatUnlockEta(context, status.remainingMs),
            formatDuration(context, status.remainingMs)
        )
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> context.getString(
            R.string.gate_delayed_unlock_ready_persistent_body
        )
        DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> ""
    }

    private fun formatDuration(context: Context, ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(safeMs)
        val totalMinutes = totalSeconds / 60
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        val secs = totalSeconds % 60
        return when {
            days > 0 -> context.getString(R.string.gate_duration_days_hours, days, hours)
            hours > 0 -> context.getString(R.string.gate_duration_hours_mins, hours, mins)
            mins > 0 -> context.getString(R.string.gate_duration_mins, mins)
            else -> context.getString(R.string.gate_duration_secs, secs.coerceAtLeast(1))
        }
    }

    companion object {
        const val TAG = "DelayedUnlockDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"
        const val DEFAULT_REQUEST_KEY = "delayed_unlock_result"
        const val RESULT_KEY_STARTED = "started"
        const val RESULT_KEY_READY = "ready"
        const val RESULT_KEY_CANCELLED = "cancelled"
        const val RESULT_KEY_EXIT_DISCARD = "exit_discard"

        fun newInstance(
            requestKey: String,
            targetId: String,
            stepBadgeText: String? = null
        ): DelayedUnlockDialogFragment = DelayedUnlockDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_REQUEST_KEY to requestKey,
                EXTRA_TARGET_ID to targetId,
                EXTRA_STEP_BADGE_TEXT to stepBadgeText
            )
        }
    }
}
