package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class GateChooseLockDialogFragment : DialogFragment() {

    private var selected = false
    private var cancelEmitted = false
    private var chargerReceiver: BroadcastReceiver? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val labels = arguments?.getStringArray(EXTRA_LABELS).orEmpty()
        val footer = arguments?.getString(EXTRA_FOOTER)

        val dp = ctx.resources.displayMetrics.density
        val padH = (24 * dp).toInt()
        val padTop = (12 * dp).toInt()
        val padBottom = (8 * dp).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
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

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.gate_choose_lock_title)
            .setView(scrollView)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled(requestKey)
            }
            .create()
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
            } catch (_: IllegalArgumentException) {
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
        const val DEFAULT_REQUEST_KEY = "gate_choose_lock_result"
        const val RESULT_KEY_SELECTED_INDEX = "selected_index"
        const val RESULT_KEY_CONDITION_SATISFIED = "condition_satisfied"
        const val RESULT_KEY_CANCELLED = "cancelled"

        fun newInstance(
            requestKey: String,
            labels: Array<String>,
            footer: String?,
            watchCharger: Boolean = false
        ): GateChooseLockDialogFragment = GateChooseLockDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_REQUEST_KEY to requestKey,
                EXTRA_LABELS to labels,
                EXTRA_FOOTER to footer,
                EXTRA_WATCH_CHARGER to watchCharger
            )
        }
    }
}

class GateBlockedConditionsDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val message = arguments?.getString(EXTRA_MESSAGE).orEmpty()
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.gate_blocked_conditions_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
    }

    companion object {
        const val TAG = "GateBlockedConditionsDialog"
        private const val EXTRA_MESSAGE = "message"

        fun newInstance(message: String): GateBlockedConditionsDialogFragment =
            GateBlockedConditionsDialogFragment().apply {
                arguments = bundleOf(EXTRA_MESSAGE to message)
            }
    }
}
