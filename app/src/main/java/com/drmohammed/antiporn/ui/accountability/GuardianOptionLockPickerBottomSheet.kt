package com.drmohammed.antiporn.ui.accountability

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.setFragmentResult
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Material 3 bottom sheet allowing a Guardian to choose the remote lock mode
 * (Unlocked, Approval Required, or Hard Locked) for any `page:*` or `opt:*` target.
 */
class GuardianOptionLockPickerBottomSheet : BottomSheetDialogFragment() {

    private var selectedMode: GuardianTargetLockMode? = null
    private val optionCards = mutableListOf<Triple<GuardianTargetLockMode?, MaterialCardView, RadioButton>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restoredWire = savedInstanceState?.getString(STATE_SELECTED_MODE_WIRE)
        selectedMode = if (savedInstanceState != null) {
            GuardianTargetLockMode.fromWireValue(restoredWire)
        } else {
            GuardianTargetLockMode.fromWireValue(arguments?.getString(ARG_CURRENT_MODE_WIRE))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_MODE_WIRE, selectedMode?.wireValue.orEmpty())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val dp = ctx.resources.displayMetrics.density
        val targetId = arguments?.getString(ARG_TARGET_ID).orEmpty()
        val providedTitle = arguments?.getString(ARG_TITLE).orEmpty()
        val resolvedTargetTitle = providedTitle.ifBlank {
            LockTargetLabelResolver.resolveTargetLabel(ctx, targetId)
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            setBackgroundColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface)
            )
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt())
        }

        val handleWidth = resources.getDimensionPixelSize(R.dimen.hisn_sheet_handle_width)
        val handleHeight = resources.getDimensionPixelSize(R.dimen.hisn_sheet_handle_height)
        val handle = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(handleWidth, handleHeight).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (16 * dp).toInt()
            }
            val handleColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOutlineVariant
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = handleHeight / 2f
                setColor(handleColor)
            }
        }
        root.addView(handle)

        val tvTitle = TextView(ctx).apply {
            setText(R.string.guardian_lock_picker_title)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleLarge)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = (4 * dp).toInt()
            }
        }
        root.addView(tvTitle)

        val tvSubtitle = TextView(ctx).apply {
            text = resolvedTargetTitle
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = (16 * dp).toInt()
            }
        }
        root.addView(tvSubtitle)

        optionCards.clear()
        val options = listOf(
            OptionSpec(
                mode = null,
                iconRes = R.drawable.ic_lock_open_rounded,
                titleRes = R.string.guardian_lock_picker_mode_open,
                descRes = R.string.guardian_lock_picker_mode_open_desc
            ),
            OptionSpec(
                mode = GuardianTargetLockMode.APPROVAL_REQUIRED,
                iconRes = R.drawable.ic_shield_device_owner,
                titleRes = R.string.guardian_lock_picker_mode_approval,
                descRes = R.string.guardian_lock_picker_mode_approval_desc
            ),
            OptionSpec(
                mode = GuardianTargetLockMode.HARD_LOCKED,
                iconRes = R.drawable.ic_lock_closed_rounded,
                titleRes = R.string.guardian_lock_picker_mode_hard,
                descRes = R.string.guardian_lock_picker_mode_hard_desc
            )
        )

        options.forEachIndexed { idx, spec ->
            val cardAndRadio = buildOptionCard(spec, dp)
            val params = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (idx < options.lastIndex) bottomMargin = (10 * dp).toInt()
            }
            root.addView(cardAndRadio.first, params)
            optionCards.add(Triple(spec.mode, cardAndRadio.first, cardAndRadio.second))
        }
        updateOptionSelectionVisuals()

        val btnApply = MaterialButton(ctx).apply {
            setText(R.string.guardian_lock_picker_btn_apply)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = (18 * dp).toInt()
            }
            setOnClickListener {
                val requestKey = arguments?.getString(ARG_REQUEST_KEY).orEmpty()
                if (requestKey.isNotBlank()) {
                    setFragmentResult(
                        requestKey,
                        Bundle().apply {
                            putString(RESULT_KEY_TARGET_ID, targetId)
                            putString(RESULT_KEY_MODE_WIRE, selectedMode?.wireValue.orEmpty())
                        }
                    )
                }
                dismissAllowingStateLoss()
            }
        }
        root.addView(btnApply)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)
    }

    override fun onDestroyView() {
        optionCards.clear()
        super.onDestroyView()
    }

    private fun buildOptionCard(spec: OptionSpec, dp: Float): Pair<MaterialCardView, RadioButton> {
        val ctx = requireContext()
        val card = MaterialCardView(ctx).apply {
            radius = 14 * dp
            cardElevation = 0f
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selectedMode = spec.mode
                updateOptionSelectionVisuals()
            }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = (14 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val icon = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams((24 * dp).toInt(), (24 * dp).toInt()).apply {
                marginEnd = (12 * dp).toInt()
            }
            setImageResource(spec.iconRes)
            val tintAttr = when (spec.mode) {
                GuardianTargetLockMode.HARD_LOCKED -> androidx.appcompat.R.attr.colorError
                GuardianTargetLockMode.APPROVAL_REQUIRED -> androidx.appcompat.R.attr.colorPrimary
                null -> com.google.android.material.R.attr.colorOnSurfaceVariant
            }
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(MaterialColors.getColor(this, tintAttr)))
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(ctx).apply {
            setText(spec.titleRes)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleSmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val tvDesc = TextView(ctx).apply {
            setText(spec.descRes)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodySmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        textCol.addView(tvTitle)
        textCol.addView(tvDesc)

        val radio = RadioButton(ctx).apply {
            isClickable = false
            isFocusable = false
        }
        row.addView(icon)
        row.addView(textCol)
        row.addView(radio)
        card.addView(row)
        return card to radio
    }

    private fun updateOptionSelectionVisuals() {
        val ctx = context ?: return
        val dp = ctx.resources.displayMetrics.density
        optionCards.forEach { (mode, card, radio) ->
            val isSelected = mode == selectedMode
            radio.isChecked = isSelected
            val bgAttr = if (isSelected) {
                com.google.android.material.R.attr.colorSurfaceContainerHigh
            } else {
                com.google.android.material.R.attr.colorSurfaceContainer
            }
            val strokeAttr = if (isSelected) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorOutlineVariant
            }
            card.setCardBackgroundColor(MaterialColors.getColor(card, bgAttr))
            card.strokeColor = MaterialColors.getColor(card, strokeAttr)
            card.strokeWidth = ((if (isSelected) 2f else 1f) * dp).toInt()
        }
    }

    private data class OptionSpec(
        val mode: GuardianTargetLockMode?,
        val iconRes: Int,
        val titleRes: Int,
        val descRes: Int
    )

    companion object {
        const val TAG = "GuardianOptionLockPicker"
        const val RESULT_KEY_TARGET_ID = "result_target_id"
        const val RESULT_KEY_MODE_WIRE = "result_mode_wire"
        private const val ARG_TARGET_ID = "arg_target_id"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_CURRENT_MODE_WIRE = "arg_current_mode_wire"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val STATE_SELECTED_MODE_WIRE = "state_selected_mode_wire"

        fun newInstance(
            targetId: String,
            title: String,
            currentModeWire: String?,
            requestKey: String
        ): GuardianOptionLockPickerBottomSheet = GuardianOptionLockPickerBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_TARGET_ID, targetId)
                putString(ARG_TITLE, title)
                putString(ARG_CURRENT_MODE_WIRE, currentModeWire)
                putString(ARG_REQUEST_KEY, requestKey)
            }
        }
    }
}
