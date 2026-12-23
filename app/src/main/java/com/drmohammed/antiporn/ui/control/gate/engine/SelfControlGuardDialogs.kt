package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Dialog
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
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koin.core.context.GlobalContext
import timber.log.Timber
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

class GateChooseLockDialogFragment : DialogFragment() {

    private var selected = false
    private var cancelEmitted = false
    private var chargerReceiver: BroadcastReceiver? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val labels = arguments?.getStringArray(EXTRA_LABELS).orEmpty()
        val footer = arguments?.getString(EXTRA_FOOTER)
        val delayedTargetId = arguments?.getString(EXTRA_DELAYED_TARGET_ID).orEmpty()

        val dp = ctx.resources.displayMetrics.density
        val padH = (24 * dp).toInt()
        val padTop = (12 * dp).toInt()
        val padBottom = (8 * dp).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
        }

        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            container.addView(it)
        }

        if (!footer.isNullOrBlank()) {
            val cardPad = (12 * dp).toInt()
            val surfaceHigh = MaterialColors.getColor(
                ctx,
                com.google.android.material.R.attr.colorSurfaceContainerHigh,
                MaterialColors.getColor(
                    ctx,
                    com.google.android.material.R.attr.colorSecondaryContainer,
                    ContextCompat.getColor(ctx, android.R.color.transparent)
                )
            )
            val onSurface = MaterialColors.getColor(
                ctx,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                ContextCompat.getColor(ctx, android.R.color.darker_gray)
            )
            val card = MaterialCardView(ctx).apply {
                radius = 12 * dp
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(surfaceHigh)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }
            val tvFooter = TextView(ctx).apply {
                text = footer
                setTextColor(onSurface)
                textSize = 13f
                setPadding(cardPad, cardPad, cardPad, cardPad)
            }
            card.addView(tvFooter)
            container.addView(card)
        }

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
                ).apply {
                    topMargin = btnMarginTop
                }
                setOnClickListener {
                    if (!selected && isAdded) {
                        selected = true
                        parentFragmentManager.setFragmentResult(
                            requestKey,
                            bundleOf(RESULT_KEY_SELECTED_INDEX to which)
                        )
                        dismissAllowingStateLoss()
                    }
                }
            }
            container.addView(button)
        }

        val scrollView = ScrollView(ctx).apply {
            addView(container)
        }

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.gate_choose_lock_title)
            .setView(scrollView)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled(requestKey)
            }
        if (delayedTargetId.isNotBlank()) {
            builder.setNeutralButton(R.string.gate_delayed_unlock_title) { _, _ ->
                if (!selected && isAdded) {
                    selected = true
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_OPEN_DELAYED to true)
                    )
                }
            }
        }
        return builder.create()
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
                        dismissAllowingStateLoss()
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

    override fun onCancel(dialog: DialogInterface) {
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

class GateBlockedConditionsDialogFragment : DialogFragment() {

    private var actionEmitted = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val message = arguments?.getString(EXTRA_MESSAGE).orEmpty()
        val showSyncTime = arguments?.getBoolean(EXTRA_SHOW_SYNC_TIME, false) == true
        val delayedTargetId = arguments?.getString(EXTRA_DELAYED_TARGET_ID).orEmpty()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY).orEmpty()

        val stepBadgeText = arguments?.getString(EXTRA_STEP_BADGE_TEXT)?.takeIf { it.isNotBlank() }
        val title = if (stepBadgeText != null) {
            "${getString(R.string.gate_blocked_conditions_title)} — $stepBadgeText"
        } else {
            getString(R.string.gate_blocked_conditions_title)
        }

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                emitDismissed(requestKey, openDelayed = false)
            }

        if (delayedTargetId.isNotBlank() && requestKey.isNotBlank()) {
            builder.setNeutralButton(R.string.gate_delayed_unlock_title) { _, _ ->
                emitDismissed(requestKey, openDelayed = true)
            }
        } else if (showSyncTime) {
            builder.setNeutralButton(R.string.gate_sync_time_now) { _, _ ->
                val appCtx = ctx.applicationContext ?: ctx
                TrustedTimeProvider.syncNowAsync(appCtx) { ok ->
                    val toastRes = if (ok) {
                        R.string.gate_sync_time_success
                    } else {
                        R.string.gate_sync_time_failed
                    }
                    Toast.makeText(appCtx, toastRes, Toast.LENGTH_SHORT).show()
                }
                emitDismissed(requestKey, openDelayed = false)
            }
        }
        return builder.create()
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        emitDismissed(arguments?.getString(EXTRA_REQUEST_KEY).orEmpty(), openDelayed = false)
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitDismissed(arguments?.getString(EXTRA_REQUEST_KEY).orEmpty(), openDelayed = false)
        }
        super.onDismiss(dialog)
    }

    private fun emitDismissed(requestKey: String, openDelayed: Boolean) {
        if (actionEmitted || requestKey.isBlank() || !isAdded) return
        actionEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(RESULT_KEY_OPEN_DELAYED to openDelayed)
        )
    }

    companion object {
        const val TAG = "GateBlockedConditionsDialog"
        const val RESULT_KEY_OPEN_DELAYED = "open_delayed"
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_SHOW_SYNC_TIME = "show_sync_time"
        private const val EXTRA_DELAYED_TARGET_ID = "delayed_target_id"
        private const val EXTRA_REQUEST_KEY = "request_key"
        private const val EXTRA_STEP_BADGE_TEXT = "step_badge_text"

        fun newInstance(
            message: String,
            showSyncTimeButton: Boolean = false,
            delayedTargetId: String? = null,
            requestKey: String? = null,
            stepBadgeText: String? = null
        ): GateBlockedConditionsDialogFragment =
            GateBlockedConditionsDialogFragment().apply {
                arguments = bundleOf(
                    EXTRA_MESSAGE to message,
                    EXTRA_SHOW_SYNC_TIME to showSyncTimeButton,
                    EXTRA_DELAYED_TARGET_ID to delayedTargetId,
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_STEP_BADGE_TEXT to stepBadgeText
                )
            }
    }
}

class DelayedUnlockDialogFragment : DialogFragment() {

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var bodyTextView: TextView? = null
    private var resultEmitted = false

    private fun resolveStore(): SelfControlLockStore? =
        GlobalContext.getOrNull()?.getOrNull<SelfControlLockStore>()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val store = resolveStore()
        val status = store?.getDelayedUnlockStatus(targetId)
            ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled

        val dp = ctx.resources.displayMetrics.density
        val padH = (24 * dp).toInt()
        val padV = (16 * dp).toInt()

        val surfaceHigh = MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            ContextCompat.getColor(ctx, android.R.color.transparent)
        )
        val onSurface = MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorOnSurface,
            ContextCompat.getColor(ctx, android.R.color.black)
        )

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV / 2)
        }

        createGateStepBadgeView(ctx, arguments?.getString(EXTRA_STEP_BADGE_TEXT))?.let {
            container.addView(it)
        }

        val card = MaterialCardView(ctx).apply {
            radius = 16 * dp
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(surfaceHigh)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tvBody = TextView(ctx).apply {
            text = formatStatusBody(ctx, status)
            setTextColor(onSurface)
            textSize = 15f
            gravity = Gravity.START
            setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
        }
        bodyTextView = tvBody
        card.addView(tvBody)
        container.addView(card)

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.gate_delayed_unlock_title)
            .setView(container)

        when (status) {
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> {
                builder.setPositiveButton(R.string.gate_delayed_unlock_start_action) { _, _ ->
                    val started = store?.requestDelayedUnlock(targetId) == true
                    emitResult(requestKey, started = started, readyToContinue = false, cancelled = false)
                }
                builder.setNegativeButton(android.R.string.cancel) { _, _ ->
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                }
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
                builder.setNegativeButton(R.string.gate_delayed_unlock_cancel_action) { _, _ ->
                    store?.cancelDelayedUnlock(targetId)
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                }
                builder.setPositiveButton(android.R.string.ok) { _, _ ->
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                }
            }
            is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
                builder.setPositiveButton(R.string.gate_delayed_unlock_continue_action) { _, _ ->
                    emitResult(requestKey, started = false, readyToContinue = true, cancelled = false)
                }
                builder.setNegativeButton(android.R.string.cancel) { _, _ ->
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                }
            }
            DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled -> {
                builder.setPositiveButton(android.R.string.ok) { _, _ ->
                    emitResult(requestKey, started = false, readyToContinue = false, cancelled = true)
                }
            }
        }

        return builder.create()
    }

    override fun onStart() {
        super.onStart()
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val runnable = object : Runnable {
            override fun run() {
                if (!isAdded) return
                val ctx = context ?: return
                val status = resolveStore()?.getDelayedUnlockStatus(targetId)
                    ?: DelayedUnlockEvaluator.DelayedUnlockStatus.Disabled
                bodyTextView?.text = formatStatusBody(ctx, status)
                if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
                    handler.postDelayed(this, 1_000L)
                } else if (status is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready) {
                    emitResult(requestKey, started = false, readyToContinue = true, cancelled = false)
                    dismissAllowingStateLoss()
                }
            }
        }
        val initial = resolveStore()?.getDelayedUnlockStatus(targetId)
        if (initial is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending) {
            tickRunnable = runnable
            handler.postDelayed(runnable, 1_000L)
        }
    }

    override fun onStop() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
        super.onStop()
    }

    override fun onDestroyView() {
        bodyTextView = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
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
        cancelled: Boolean
    ) {
        if (resultEmitted || !isAdded) return
        resultEmitted = true
        parentFragmentManager.setFragmentResult(
            requestKey,
            bundleOf(
                RESULT_KEY_STARTED to started,
                RESULT_KEY_READY to readyToContinue,
                RESULT_KEY_CANCELLED to cancelled
            )
        )
    }

    private fun formatStatusBody(
        context: Context,
        status: DelayedUnlockEvaluator.DelayedUnlockStatus
    ): String = when (status) {
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Idle -> {
            context.getString(
                R.string.gate_delayed_unlock_idle_body,
                formatDuration(context, TimeUnit.HOURS.toMillis(status.delayHours.toLong()))
            )
        }
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Pending -> {
            context.getString(
                R.string.gate_delayed_unlock_pending_body,
                formatDuration(context, status.remainingMs)
            )
        }
        is DelayedUnlockEvaluator.DelayedUnlockStatus.Ready -> {
            context.getString(
                R.string.gate_delayed_unlock_ready_body,
                formatDuration(context, status.expiresInMs)
            )
        }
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
