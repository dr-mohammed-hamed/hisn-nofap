package com.drmohammed.antiporn.ui.accountability

import android.content.DialogInterface
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.widget.ImageViewCompat
import androidx.fragment.app.setFragmentResult
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetGuardianOptionLockPickerBinding
import com.drmohammed.antiporn.databinding.ItemGuardianLockModeOptionBinding
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetBehavior
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetLabelResolver
import com.drmohammed.antiporn.ui.control.gate.ui.LockTargetSemantics
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors

/**
 * Material 3 bottom sheet allowing a Guardian to choose the remote lock mode
 * (Unlocked, Approval Required, or Hard Locked) for any `page:*` or `opt:*` target.
 */
class GuardianOptionLockPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetGuardianOptionLockPickerBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreateView and onDestroyView")

    private var selectedMode: GuardianTargetLockMode? = null
    private var initialMode: GuardianTargetLockMode? = null
    private var dismissGuard: HisnSheetDismissGuard? = null
    private val optionBindings = mutableListOf<Pair<GuardianTargetLockMode?, ItemGuardianLockModeOptionBinding>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialMode = GuardianTargetLockMode.fromWireValue(arguments?.getString(ARG_CURRENT_MODE_WIRE))
        val restoredWire = savedInstanceState?.getString(STATE_SELECTED_MODE_WIRE)
        selectedMode = if (savedInstanceState != null) {
            GuardianTargetLockMode.fromWireValue(restoredWire)
        } else {
            initialMode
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

        _binding = BottomSheetGuardianOptionLockPickerBinding.inflate(inflater, container, false)
        val targetBehavior = LockTargetSemantics.resolveBehavior(targetId)
        binding.tvLockPickerTitle.setText(
            if (targetBehavior == LockTargetBehavior.PAGE_ENTRY) {
                R.string.guardian_lock_picker_title_page
            } else {
                R.string.guardian_lock_picker_title
            }
        )
        binding.tvLockPickerSubtitle.text = resolvedTargetTitle
        binding.tvLockPickerContextPrompt.setText(targetBehavior.guardianPromptRes)

        optionBindings.clear()
        binding.layoutLockModeOptions.removeAllViews()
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
            val itemBinding = bindOptionCard(inflater, binding.layoutLockModeOptions, spec)
            val params = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (idx < options.lastIndex) bottomMargin = (10 * dp).toInt()
            }
            binding.layoutLockModeOptions.addView(itemBinding.root, params)
            optionBindings.add(spec.mode to itemBinding)
        }
        updateOptionSelectionVisuals()

        binding.btnApplyLockMode.setOnClickListener {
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
            dismissGuard?.markCompletedAndDismiss()
        }

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)
        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.GUARDED_DRAFT,
            isDirty = { selectedMode != initialMode }
        ).also { it.attach() }
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        optionBindings.clear()
        _binding = null
        super.onDestroyView()
    }

    private fun bindOptionCard(
        inflater: LayoutInflater,
        parent: ViewGroup,
        spec: OptionSpec
    ): ItemGuardianLockModeOptionBinding {
        val itemBinding = ItemGuardianLockModeOptionBinding.inflate(inflater, parent, false)
        itemBinding.ivLockOptionIcon.setImageResource(spec.iconRes)
        val tintAttr = when (spec.mode) {
            GuardianTargetLockMode.HARD_LOCKED -> androidx.appcompat.R.attr.colorError
            GuardianTargetLockMode.APPROVAL_REQUIRED -> androidx.appcompat.R.attr.colorPrimary
            null -> com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        ImageViewCompat.setImageTintList(
            itemBinding.ivLockOptionIcon,
            ColorStateList.valueOf(MaterialColors.getColor(itemBinding.ivLockOptionIcon, tintAttr))
        )
        itemBinding.tvLockOptionTitle.setText(spec.titleRes)
        itemBinding.tvLockOptionDesc.setText(spec.descRes)
        itemBinding.cardLockOption.setOnClickListener {
            selectedMode = spec.mode
            updateOptionSelectionVisuals()
            dismissGuard?.syncState()
        }
        return itemBinding
    }

    private fun updateOptionSelectionVisuals() {
        val ctx = context ?: return
        val dp = ctx.resources.displayMetrics.density
        optionBindings.forEach { (mode, itemBinding) ->
            val isSelected = mode == selectedMode
            itemBinding.rbLockOption.isChecked = isSelected
            val card = itemBinding.cardLockOption
            val bgAttr = if (isSelected) {
                com.google.android.material.R.attr.colorPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorSurfaceContainerLow
            }
            val strokeAttr = if (isSelected) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorOutlineVariant
            }
            val titleColorAttr = if (isSelected) {
                com.google.android.material.R.attr.colorOnPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorOnSurface
            }
            val descColorAttr = if (isSelected) {
                com.google.android.material.R.attr.colorOnPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorOnSurfaceVariant
            }
            card.isChecked = isSelected
            card.setCardBackgroundColor(MaterialColors.getColor(card, bgAttr))
            card.strokeColor = MaterialColors.getColor(card, strokeAttr)
            card.strokeWidth = ((if (isSelected) 2f else 1f) * dp).toInt()
            val iconTintAttr = if (isSelected) {
                com.google.android.material.R.attr.colorOnPrimaryContainer
            } else when (mode) {
                GuardianTargetLockMode.HARD_LOCKED -> androidx.appcompat.R.attr.colorError
                GuardianTargetLockMode.APPROVAL_REQUIRED -> androidx.appcompat.R.attr.colorPrimary
                null -> com.google.android.material.R.attr.colorOnSurfaceVariant
            }
            ImageViewCompat.setImageTintList(
                itemBinding.ivLockOptionIcon,
                ColorStateList.valueOf(MaterialColors.getColor(itemBinding.ivLockOptionIcon, iconTintAttr))
            )
            itemBinding.tvLockOptionTitle.setTextColor(MaterialColors.getColor(itemBinding.tvLockOptionTitle, titleColorAttr))
            itemBinding.tvLockOptionDesc.setTextColor(MaterialColors.getColor(itemBinding.tvLockOptionDesc, descColorAttr))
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
