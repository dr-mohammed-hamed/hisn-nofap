package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetTimelockConfigBinding
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import java.util.concurrent.TimeUnit

class TimeLockVaultConfigDialog : BottomSheetDialogFragment() {

    private var _binding: BottomSheetTimelockConfigBinding? = null
    private val binding get() = requireNotNull(_binding)

    var currentRemainingMs: Long = 0L
    var isExtending: Boolean = false
    var onDurationSelected: ((durationMs: Long) -> Unit)? = null
    var onCancelled: (() -> Unit)? = null

    private var selectedHours: Int = 24
    private var initialSelectedHours: Int = 24
    private var selectedPresetLabel: String = ""
    private var effectiveExtending: Boolean = false
    private var completed = false
    private var cancelEmitted = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetTimelockConfigBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        effectiveExtending = arguments?.getBoolean(EXTRA_IS_EXTENDING, isExtending) ?: isExtending
        val effectiveRemainingMs = arguments?.getLong(EXTRA_CURRENT_REMAINING_MS, currentRemainingMs) ?: currentRemainingMs

        binding.tvTimeLockTitle.setText(
            if (effectiveExtending) R.string.lock_timelock_extend_action else R.string.lock_name_timelock
        )
        binding.tvTimeLockWarning.setText(
            if (effectiveExtending) R.string.lock_timelock_extend_warning else R.string.lock_timelock_strict_warning
        )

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
        initialSelectedHours = effectivePresets.first().first
        selectedHours = restoredHours?.takeIf { h -> effectivePresets.any { it.first == h } }
            ?: initialSelectedHours

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { !completed && selectedHours != initialSelectedHours },
            disableSwipeToDismiss = false,
            onConfirmDiscard = {
                emitCancelled()
                dismissAllowingStateLoss()
            }
        ).also { it.attach() }

        val ctx = requireContext()
        val initialPreset = effectivePresets.first { it.first == selectedHours }
        selectedPresetLabel = getString(initialPreset.second)
        binding.chipGroupTimeLockPresets.removeAllViews()
        effectivePresets.forEach { (hours, labelRes) ->
            val labelText = getString(labelRes)
            val chip = Chip(ctx).apply {
                text = labelText
                isCheckable = true
                isChecked = hours == selectedHours
                setEnsureMinTouchTargetSize(true)
                minHeight = resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
                setOnClickListener {
                    selectedHours = hours
                    selectedPresetLabel = labelText
                    updateEtaPreview()
                    dismissGuard?.syncState()
                }
            }
            binding.chipGroupTimeLockPresets.addView(chip)
        }
        updateEtaPreview()

        binding.btnTimeLockActivate.onConfirmed = {
            if (!completed) {
                completed = true
                binding.btnTimeLockActivate.setHoldEnabled(false)
                val durationMs = TimeUnit.HOURS.toMillis(selectedHours.toLong())
                if (isAdded) {
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(RESULT_KEY_DURATION_MS to durationMs)
                    )
                }
                dismissGuard?.markCompletedAndDismiss()
                onDurationSelected?.invoke(durationMs)
            }
        }
        binding.btnTimeLockCancel.setOnClickListener {
            dismissGuard?.requestClose()
        }
    }

    private fun updateEtaPreview() {
        val ctx = context ?: return
        val b = _binding ?: return
        val durationMs = TimeUnit.HOURS.toMillis(selectedHours.toLong())
        b.tvTimeLockEtaPreview.text = LockTargetLabelResolver.formatUnlockEta(ctx, durationMs)
        val ctaLabelRes = if (effectiveExtending) {
            R.string.lock_timelock_hold_extend
        } else {
            R.string.lock_timelock_hold_activate
        }
        b.btnTimeLockActivate.setIdleLabel(getString(ctaLabelRes, selectedPresetLabel))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SELECTED_HOURS, selectedHours)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        _binding?.btnTimeLockActivate?.cancelActiveHold()
        _binding?.btnTimeLockActivate?.onConfirmed = null
        _binding = null
        super.onDestroyView()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
        emitCancelled()
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (activity?.isChangingConfigurations != true && !isStateSaved) {
            emitCancelled()
        }
        super.onDismiss(dialog)
    }

    private fun emitCancelled() {
        if (completed || cancelEmitted) return
        cancelEmitted = true
        if (isAdded) {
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
