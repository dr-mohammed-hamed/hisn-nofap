package com.drmohammed.antiporn.ui.control.gate.ui

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.TimeUnit

class TimeLockVaultConfigDialog : DialogFragment() {

    var currentRemainingMs: Long = 0L
    var isExtending: Boolean = false
    var onDurationSelected: ((durationMs: Long) -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var selectedHours: Int = 24
    private var completed = false

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val effectiveExtending = arguments?.getBoolean(EXTRA_IS_EXTENDING, isExtending) ?: isExtending
        val effectiveRemainingMs = arguments?.getLong(EXTRA_CURRENT_REMAINING_MS, currentRemainingMs) ?: currentRemainingMs

        val ctx = requireContext()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val warning = TextView(ctx).apply {
            text = getString(
                if (effectiveExtending) R.string.lock_timelock_extend_warning else R.string.lock_timelock_strict_warning
            )
            textSize = 13f
            setPadding(0, 0, 0, padV)
        }

        val chipGroup = ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }

        val minHoursRequired = if (effectiveExtending) {
            TimeUnit.MILLISECONDS.toHours(effectiveRemainingMs.coerceIn(0L, TimeUnit.HOURS.toMillis(10_000L))).toInt() + 1
        } else {
            1
        }

        val presets = listOf(
            6 to R.string.lock_preset_6h,
            12 to R.string.lock_preset_12h,
            24 to R.string.lock_preset_24h,
            72 to R.string.lock_preset_3d,
            168 to R.string.lock_preset_7d,
            336 to R.string.lock_preset_14d,
            720 to R.string.lock_preset_30d
        ).filter { it.first >= minHoursRequired }

        val effectivePresets = presets.ifEmpty {
            listOf((minHoursRequired + 24) to R.string.lock_preset_custom_plus_24h)
        }
        val restoredHours = savedInstanceState?.getInt(KEY_SELECTED_HOURS)
        selectedHours = restoredHours?.takeIf { h -> effectivePresets.any { it.first == h } }
            ?: effectivePresets.first().first

        effectivePresets.forEach { (hours, labelRes) ->
            val chip = Chip(ctx).apply {
                text = getString(labelRes)
                isCheckable = true
                isChecked = hours == selectedHours
                setOnClickListener { selectedHours = hours }
            }
            chipGroup.addView(chip)
        }

        container.addView(warning)
        container.addView(chipGroup)

        val scrollWrapper = ScrollView(ctx).apply {
            isFillViewport = true
            addView(container)
        }

        return MaterialAlertDialogBuilder(ctx)
            .setTitle(if (effectiveExtending) R.string.lock_timelock_extend_action else R.string.lock_name_timelock)
            .setView(scrollWrapper)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled()
            }
            .setPositiveButton(R.string.lock_timelock_activate_action) { _, _ ->
                if (completed) return@setPositiveButton
                completed = true
                val durationMs = TimeUnit.HOURS.toMillis(selectedHours.toLong())
                if (isAdded) {
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_DURATION_MS to durationMs)
                    )
                }
                onDurationSelected?.invoke(durationMs)
            }
            .create()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SELECTED_HOURS, selectedHours)
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        emitCancelled()
    }

    private fun emitCancelled() {
        if (!completed && isAdded) {
            parentFragmentManager.setFragmentResult(
                requestKey,
                bundleOf(RESULT_KEY_CANCELLED to true)
            )
        }
        onCancelled?.invoke()
    }

    companion object {
        const val TAG = "TimeLockVaultConfigDialog"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_IS_EXTENDING = "is_extending"
        const val EXTRA_CURRENT_REMAINING_MS = "current_remaining_ms"
        const val DEFAULT_REQUEST_KEY = "timelock_vault_config_result"
        const val RESULT_KEY_DURATION_MS = "duration_ms"
        const val RESULT_KEY_CANCELLED = "cancelled"
        private const val KEY_SELECTED_HOURS = "state_selected_hours"

        fun newInstance(
            requestKey: String = DEFAULT_REQUEST_KEY,
            isExtending: Boolean = false,
            currentRemainingMs: Long = 0L
        ): TimeLockVaultConfigDialog {
            return TimeLockVaultConfigDialog().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_IS_EXTENDING to isExtending,
                    EXTRA_CURRENT_REMAINING_MS to currentRemainingMs
                )
            }
        }
    }
}
