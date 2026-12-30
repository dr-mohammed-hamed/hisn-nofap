package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetWillpowerConfigBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Calendar
import java.util.Locale

class WillpowerWindowConfigDialog : BottomSheetDialogFragment() {

    private var _binding: BottomSheetWillpowerConfigBinding? = null
    private val binding get() = requireNotNull(_binding)

    var initialConfig: WillpowerWindowConfig = WillpowerWindowConfig()
    var onSaved: ((WillpowerWindowConfig) -> Unit)? = null

    private var startMinute = 12 * 60
    private var endMinute = 13 * 60
    private val selectedDays = mutableSetOf<Int>()
    private var initialStartMinute = 12 * 60
    private var initialEndMinute = 13 * 60
    private var initialDays: Set<Int> = emptySet()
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
        _binding = BottomSheetWillpowerConfigBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        initialStartMinute = arguments?.getInt(EXTRA_START_MIN, initialConfig.startMinuteOfDay)
            ?: initialConfig.startMinuteOfDay
        initialEndMinute = arguments?.getInt(EXTRA_END_MIN, initialConfig.endMinuteOfDay)
            ?: initialConfig.endMinuteOfDay
        initialDays = arguments?.getIntArray(EXTRA_DAYS)?.toSet() ?: initialConfig.allowedDays

        if (savedInstanceState != null) {
            startMinute = savedInstanceState.getInt(KEY_START_MIN, initialStartMinute)
            endMinute = savedInstanceState.getInt(KEY_END_MIN, initialEndMinute)
            selectedDays.clear()
            selectedDays.addAll(savedInstanceState.getIntArray(KEY_DAYS)?.toList() ?: initialDays)
        } else {
            startMinute = initialStartMinute
            endMinute = initialEndMinute
            selectedDays.clear()
            selectedDays.addAll(initialDays)
        }

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { !completed && hasWindowChanges() },
            onConfirmDiscard = {
                emitCancelled()
                dismissAllowingStateLoss()
            }
        ).also { it.attach() }

        val ctx = requireContext()
        val dayPairs = listOf(
            Calendar.SATURDAY to R.string.day_short_sat,
            Calendar.SUNDAY to R.string.day_short_sun,
            Calendar.MONDAY to R.string.day_short_mon,
            Calendar.TUESDAY to R.string.day_short_tue,
            Calendar.WEDNESDAY to R.string.day_short_wed,
            Calendar.THURSDAY to R.string.day_short_thu,
            Calendar.FRIDAY to R.string.day_short_fri
        )
        binding.chipGroupWillpowerDays.removeAllViews()
        dayPairs.forEach { (dayConst, labelRes) ->
            val chip = Chip(ctx).apply {
                text = getString(labelRes)
                isCheckable = true
                isChecked = dayConst in selectedDays
                setEnsureMinTouchTargetSize(true)
                minHeight = resources.getDimensionPixelSize(R.dimen.hisn_touch_min)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedDays.add(dayConst) else selectedDays.remove(dayConst)
                    dismissGuard?.syncState()
                }
            }
            binding.chipGroupWillpowerDays.addView(chip)
        }

        binding.btnWillpowerStartTime.text = getString(R.string.lock_willpower_start_time, formatMinutes(startMinute))
        binding.btnWillpowerEndTime.text = getString(R.string.lock_willpower_end_time, formatMinutes(endMinute))

        binding.btnWillpowerStartTime.setOnClickListener {
            childFragmentManager.showSafely(TAG_START_PICKER) {
                MaterialTimePicker.Builder()
                    .setTimeFormat(TimeFormat.CLOCK_24H)
                    .setHour(startMinute / 60)
                    .setMinute(startMinute % 60)
                    .setTitleText(R.string.lock_willpower_pick_start)
                    .build()
                    .also { picker -> attachStartListener(picker) }
            }
        }

        binding.btnWillpowerEndTime.setOnClickListener {
            childFragmentManager.showSafely(TAG_END_PICKER) {
                MaterialTimePicker.Builder()
                    .setTimeFormat(TimeFormat.CLOCK_24H)
                    .setHour(endMinute / 60)
                    .setMinute(endMinute % 60)
                    .setTitleText(R.string.lock_willpower_pick_end)
                    .build()
                    .also { picker -> attachEndListener(picker) }
            }
        }

        // Re-attach time picker callbacks across configuration changes
        (childFragmentManager.findFragmentByTag(TAG_START_PICKER) as? MaterialTimePicker)
            ?.let { attachStartListener(it) }
        (childFragmentManager.findFragmentByTag(TAG_END_PICKER) as? MaterialTimePicker)
            ?.let { attachEndListener(it) }

        binding.btnWillpowerSave.setOnClickListener {
            if (completed) return@setOnClickListener
            if (startMinute == endMinute) {
                HisnFeedback.show(
                    binding.root,
                    R.string.lock_willpower_same_time_error,
                    HisnFeedback.Severity.WARNING
                )
                return@setOnClickListener
            }
            val finalDays = selectedDays.ifEmpty { WillpowerWindowConfig.ALL_DAYS }.toSet()
            val config = WillpowerWindowConfig(
                allowedDays = finalDays,
                startMinuteOfDay = startMinute,
                endMinuteOfDay = endMinute
            )
            completed = true
            if (isAdded) {
                parentFragmentManager.setFragmentResult(
                    requestKey,
                    bundleOf(
                        RESULT_KEY_DAYS to finalDays.toIntArray(),
                        RESULT_KEY_START_MIN to startMinute,
                        RESULT_KEY_END_MIN to endMinute
                    )
                )
            }
            dismissGuard?.markCompletedAndDismiss()
            onSaved?.invoke(config)
        }

        binding.btnWillpowerCancel.setOnClickListener {
            dismissGuard?.requestClose()
        }
    }

    private fun hasWindowChanges(): Boolean =
        startMinute != initialStartMinute ||
            endMinute != initialEndMinute ||
            selectedDays != initialDays

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_START_MIN, startMinute)
        outState.putInt(KEY_END_MIN, endMinute)
        outState.putIntArray(KEY_DAYS, selectedDays.toIntArray())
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
    }

    private fun attachStartListener(picker: MaterialTimePicker) {
        picker.clearOnPositiveButtonClickListeners()
        picker.addOnPositiveButtonClickListener {
            startMinute = picker.hour * 60 + picker.minute
            _binding?.btnWillpowerStartTime?.text =
                getString(R.string.lock_willpower_start_time, formatMinutes(startMinute))
            dismissGuard?.syncState()
        }
    }

    private fun attachEndListener(picker: MaterialTimePicker) {
        picker.clearOnPositiveButtonClickListeners()
        picker.addOnPositiveButtonClickListener {
            endMinute = picker.hour * 60 + picker.minute
            _binding?.btnWillpowerEndTime?.text =
                getString(R.string.lock_willpower_end_time, formatMinutes(endMinute))
            dismissGuard?.syncState()
        }
    }

    private fun formatMinutes(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

    companion object {
        const val TAG = "WillpowerWindowConfigDialog"
        private const val TAG_START_PICKER = "start_time_picker"
        private const val TAG_END_PICKER = "end_time_picker"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val EXTRA_DAYS = "days"
        const val EXTRA_START_MIN = "start_min"
        const val EXTRA_END_MIN = "end_min"
        const val DEFAULT_REQUEST_KEY = "willpower_window_config_result"
        const val RESULT_KEY_DAYS = "days"
        const val RESULT_KEY_START_MIN = "start_min"
        const val RESULT_KEY_END_MIN = "end_min"
        const val RESULT_KEY_CANCELLED = "cancelled"
        private const val KEY_START_MIN = "state_start_min"
        private const val KEY_END_MIN = "state_end_min"
        private const val KEY_DAYS = "state_days"

        fun newInstance(
            requestKey: String = DEFAULT_REQUEST_KEY,
            initialConfig: WillpowerWindowConfig = WillpowerWindowConfig()
        ): WillpowerWindowConfigDialog {
            return WillpowerWindowConfigDialog().apply {
                arguments = bundleOf(
                    EXTRA_REQUEST_KEY to requestKey,
                    EXTRA_DAYS to initialConfig.allowedDays.toIntArray(),
                    EXTRA_START_MIN to initialConfig.startMinuteOfDay,
                    EXTRA_END_MIN to initialConfig.endMinuteOfDay
                )
            }
        }
    }
}
