package com.drmohammed.antiporn.ui.control.gate.ui

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.showSafely
import com.drmohammed.antiporn.ui.control.gate.model.WillpowerWindowConfig
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Calendar
import java.util.Locale

class WillpowerWindowConfigDialog : DialogFragment() {

    var initialConfig: WillpowerWindowConfig = WillpowerWindowConfig()
    var onSaved: ((WillpowerWindowConfig) -> Unit)? = null

    private var startMinute = 8 * 60
    private var endMinute = 9 * 60
    private val selectedDays = mutableSetOf<Int>()
    private var completed = false

    private val requestKey: String by lazy {
        arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (savedInstanceState != null) {
            startMinute = savedInstanceState.getInt(KEY_START_MIN, initialConfig.startMinuteOfDay)
            endMinute = savedInstanceState.getInt(KEY_END_MIN, initialConfig.endMinuteOfDay)
            selectedDays.clear()
            selectedDays.addAll(savedInstanceState.getIntArray(KEY_DAYS)?.toList() ?: initialConfig.allowedDays)
        } else {
            startMinute = arguments?.getInt(EXTRA_START_MIN, initialConfig.startMinuteOfDay)
                ?: initialConfig.startMinuteOfDay
            endMinute = arguments?.getInt(EXTRA_END_MIN, initialConfig.endMinuteOfDay)
                ?: initialConfig.endMinuteOfDay
            selectedDays.clear()
            val argDays = arguments?.getIntArray(EXTRA_DAYS)?.toSet()
            selectedDays.addAll(argDays ?: initialConfig.allowedDays)
        }

        val ctx = requireContext()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val daysLabel = TextView(ctx).apply {
            text = getString(R.string.lock_willpower_days_label)
            textSize = 13f
        }
        val chipGroup = ChipGroup(ctx).apply {
            isSingleSelection = false
        }

        val dayPairs = listOf(
            Calendar.SATURDAY to R.string.day_short_sat,
            Calendar.SUNDAY to R.string.day_short_sun,
            Calendar.MONDAY to R.string.day_short_mon,
            Calendar.TUESDAY to R.string.day_short_tue,
            Calendar.WEDNESDAY to R.string.day_short_wed,
            Calendar.THURSDAY to R.string.day_short_thu,
            Calendar.FRIDAY to R.string.day_short_fri
        )
        dayPairs.forEach { (dayConst, labelRes) ->
            val chip = Chip(ctx).apply {
                text = getString(labelRes)
                isCheckable = true
                isChecked = dayConst in selectedDays
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedDays.add(dayConst) else selectedDays.remove(dayConst)
                }
            }
            chipGroup.addView(chip)
        }

        val startBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.lock_willpower_start_time, formatMinutes(startMinute))
            setOnClickListener {
                childFragmentManager.showSafely(TAG_START_PICKER) {
                    MaterialTimePicker.Builder()
                        .setTimeFormat(TimeFormat.CLOCK_24H)
                        .setHour(startMinute / 60)
                        .setMinute(startMinute % 60)
                        .setTitleText(R.string.lock_willpower_pick_start)
                        .build()
                        .also { picker -> attachStartListener(picker, this) }
                }
            }
        }

        val endBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.lock_willpower_end_time, formatMinutes(endMinute))
            setOnClickListener {
                childFragmentManager.showSafely(TAG_END_PICKER) {
                    MaterialTimePicker.Builder()
                        .setTimeFormat(TimeFormat.CLOCK_24H)
                        .setHour(endMinute / 60)
                        .setMinute(endMinute % 60)
                        .setTitleText(R.string.lock_willpower_pick_end)
                        .build()
                        .also { picker -> attachEndListener(picker, this) }
                }
            }
        }

        // Re-attach time picker callbacks across configuration changes
        (childFragmentManager.findFragmentByTag(TAG_START_PICKER) as? MaterialTimePicker)
            ?.let { attachStartListener(it, startBtn) }
        (childFragmentManager.findFragmentByTag(TAG_END_PICKER) as? MaterialTimePicker)
            ?.let { attachEndListener(it, endBtn) }

        container.addView(daysLabel)
        container.addView(chipGroup)
        container.addView(startBtn)
        container.addView(endBtn)

        val scrollWrapper = ScrollView(ctx).apply {
            isFillViewport = true
            addView(container)
        }

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.lock_name_willpower)
            .setView(scrollWrapper)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                emitCancelled()
            }
            .setPositiveButton(R.string.lock_settings_save, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(Dialog.BUTTON_POSITIVE).setOnClickListener {
                if (completed) return@setOnClickListener
                if (startMinute == endMinute) {
                    Toast.makeText(ctx.applicationContext, R.string.lock_willpower_same_time_error, Toast.LENGTH_SHORT).show()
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
                dismissAllowingStateLoss()
                onSaved?.invoke(config)
            }
        }

        return dialog
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_START_MIN, startMinute)
        outState.putInt(KEY_END_MIN, endMinute)
        outState.putIntArray(KEY_DAYS, selectedDays.toIntArray())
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
    }

    private fun attachStartListener(picker: MaterialTimePicker, button: MaterialButton) {
        picker.clearOnPositiveButtonClickListeners()
        picker.addOnPositiveButtonClickListener {
            startMinute = picker.hour * 60 + picker.minute
            button.text = getString(R.string.lock_willpower_start_time, formatMinutes(startMinute))
        }
    }

    private fun attachEndListener(picker: MaterialTimePicker, button: MaterialButton) {
        picker.clearOnPositiveButtonClickListeners()
        picker.addOnPositiveButtonClickListener {
            endMinute = picker.hour * 60 + picker.minute
            button.text = getString(R.string.lock_willpower_end_time, formatMinutes(endMinute))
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
