package com.drmohammed.antiporn.analytics.ui

import android.app.Activity
import android.content.DialogInterface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.AppTimerConfig
import com.drmohammed.antiporn.core.model.AppTimerGroup
import com.drmohammed.antiporn.ui.common.HisnEditableDialogGuard
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.UUID

internal object AppGroupEditorDialogHelper {

    fun showEditor(
        activity: Activity,
        installedApps: List<SelectableAppItem>,
        existing: AppTimerGroup?,
        onSave: (AppTimerGroup) -> Unit
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val d = activity.resources.displayMetrics.density
        val padH = (16 * d).toInt()
        val padTop = (8 * d).toInt()
        val padBottom = (4 * d).toInt()
        val minTouchPx = (48 * d).toInt()
        val rowPadV = (8 * d).toInt()
        val selectedPkgs = existing?.packages?.toMutableSet() ?: linkedSetOf()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
        }

        val nameLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.app_groups_name_hint)
        }
        val nameInput = TextInputEditText(activity).apply {
            setText(existing?.name.orEmpty())
            isSingleLine = true
            minimumHeight = minTouchPx
        }
        nameLayout.addView(nameInput)
        root.addView(nameLayout)

        val limitLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.app_groups_limit_hint)
        }
        val limitInput = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.dailyLimitMinutes ?: 60).toString())
            isSingleLine = true
            minimumHeight = minTouchPx
        }
        limitLayout.addView(limitInput)
        root.addView(limitLayout)

        val chipGroup = ChipGroup(activity).apply { isSingleSelection = true }
        for (mins in listOf(15, 30, 45, 60, 90, 120)) {
            val chip = Chip(activity).apply {
                text = activity.getString(R.string.app_timer_chip_minutes, mins)
                isCheckable = true
                isChecked = (existing?.dailyLimitMinutes ?: 60) == mins
                setOnClickListener { limitInput.setText(mins.toString()) }
            }
            chipGroup.addView(chip)
        }
        root.addView(chipGroup)

        val searchLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.app_groups_search_apps_hint)
        }
        val searchInput = TextInputEditText(activity).apply {
            isSingleLine = true
            minimumHeight = minTouchPx
        }
        searchLayout.addView(searchInput)
        root.addView(searchLayout)

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.density * 220).toInt()
            )
            addView(listContainer)
        }
        root.addView(scroll)

        fun renderApps(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = installedApps.filter {
                q.isEmpty() || it.appLabel.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
            for (item in filtered) {
                val cb = CheckBox(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    minimumHeight = minTouchPx
                    setPaddingRelative(paddingStart, rowPadV, paddingEnd, rowPadV)
                    text = item.appLabel
                    isChecked = item.packageName in selectedPkgs
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedPkgs.add(item.packageName) else selectedPkgs.remove(item.packageName)
                    }
                }
                listContainer.addView(cb)
            }
        }
        renderApps("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderApps(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val initialName = existing?.name.orEmpty()
        val initialMins = (existing?.dailyLimitMinutes ?: 60).toString()
        val initialPkgs = existing?.packages.orEmpty()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (existing == null) R.string.app_groups_new_btn else R.string.app_groups_edit_desc)
            .setView(root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.btn_save, null)
            .create()

        val guard = HisnEditableDialogGuard(
            context = activity,
            dialog = dialog,
            isDirty = {
                nameInput.text?.toString().orEmpty() != initialName ||
                    limitInput.text?.toString().orEmpty() != initialMins ||
                    selectedPkgs != initialPkgs
            },
            onConfirmDiscard = { /* no-op */ }
        ).also { it.attach() }

        dialog.setOnDismissListener { guard.detach() }

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
                guard.requestCancel()
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                nameLayout.error = null
                limitLayout.error = null
                val cleanName = nameInput.text?.toString().orEmpty().trim()
                val mins = limitInput.text?.toString()?.trim()?.toIntOrNull()
                if (cleanName.isBlank()) {
                    nameLayout.error = activity.getString(R.string.app_groups_name_required)
                    return@setOnClickListener
                }
                if (mins == null || mins !in AppTimerConfig.MIN_LIMIT_MINUTES..AppTimerConfig.MAX_LIMIT_MINUTES) {
                    limitLayout.error = activity.getString(R.string.app_groups_limit_range_error)
                    return@setOnClickListener
                }
                if (selectedPkgs.isEmpty()) {
                    Toast.makeText(activity, R.string.app_groups_select_at_least_one, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val id = existing?.id ?: "grp_${UUID.randomUUID().toString().take(8)}"
                onSave(
                    AppTimerGroup(
                        id = id,
                        name = cleanName,
                        packages = selectedPkgs.toSet(),
                        dailyLimitMinutes = mins,
                        isEnabled = existing?.isEnabled ?: true
                    )
                )
                guard.allowImmediateDismiss()
                dialog.dismiss()
            }
        }
        dialog.show()
        return dialog
    }
}
