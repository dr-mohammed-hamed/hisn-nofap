package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.widget.ImageViewCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetGuardianLockedInfoBinding
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors

/**
 * Read-only Material 3 BottomSheet shown when the Ward taps a lock pill controlled by the
 * Guardian (APPROVAL_REQUIRED, HARD_LOCKED, or local GUARDIAN_APPROVAL).
 * Deliberately exposes only a single OK button with zero remove capability (Rule A1).
 */
class GuardianLockedInfoDialogFragment : BottomSheetDialogFragment() {

    private var _binding: BottomSheetGuardianLockedInfoBinding? = null
    private val binding get() = requireNotNull(_binding)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetGuardianLockedInfoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        val ctx = requireContext()
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val providedTitle = arguments?.getString(EXTRA_TITLE).orEmpty()
        val isHardLockedArg = arguments?.getBoolean(EXTRA_IS_HARD_LOCKED, false) == true
        val statusMode = arguments?.getString(EXTRA_STATUS_MODE)
            ?: if (isHardLockedArg) MODE_HARD_LOCKED else MODE_APPROVAL_IDLE
        val isHardLocked = statusMode == MODE_HARD_LOCKED || isHardLockedArg
        val targetLabel = if (providedTitle.isNotBlank()) providedTitle else {
            LockTargetLabelResolver.resolveTargetLabel(ctx, targetId)
        }

        val iconTintAttr = if (isHardLocked) {
            R.attr.colorDanger
        } else {
            androidx.appcompat.R.attr.colorPrimary
        }
        val containerTintAttr = if (isHardLocked) {
            R.attr.colorDangerContainer
        } else {
            com.google.android.material.R.attr.colorPrimaryContainer
        }
        ImageViewCompat.setImageTintList(
            binding.ivGuardianInfoIcon,
            ColorStateList.valueOf(MaterialColors.getColor(binding.ivGuardianInfoIcon, iconTintAttr))
        )
        binding.containerGuardianInfoIcon.backgroundTintList =
            ColorStateList.valueOf(MaterialColors.getColor(binding.containerGuardianInfoIcon, containerTintAttr))

        binding.tvGuardianInfoTarget.text = targetLabel
        binding.tvGuardianInfoBody.setText(
            when (statusMode) {
                MODE_HARD_LOCKED -> R.string.dialog_guardian_locked_info_body_hard
                MODE_APPROVAL_PENDING -> R.string.guardian_locked_info_body_pending
                MODE_APPROVAL_READY -> R.string.guardian_locked_info_body_ready
                else -> R.string.dialog_guardian_locked_info_body_approval
            }
        )
        binding.btnGuardianInfoOk.setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "GuardianLockedInfoDialog"
        const val EXTRA_TARGET_ID = "extra_target_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_HARD_LOCKED = "extra_is_hard_locked"
        const val EXTRA_STATUS_MODE = "extra_status_mode"
        const val MODE_HARD_LOCKED = "hard_locked"
        const val MODE_APPROVAL_IDLE = "approval_idle"
        const val MODE_APPROVAL_PENDING = "approval_pending"
        const val MODE_APPROVAL_READY = "approval_ready"

        fun newInstance(
            targetId: String,
            title: String? = null,
            isHardLocked: Boolean = false,
            statusMode: String = if (isHardLocked) MODE_HARD_LOCKED else MODE_APPROVAL_IDLE
        ): GuardianLockedInfoDialogFragment = GuardianLockedInfoDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_TARGET_ID to targetId,
                EXTRA_TITLE to title,
                EXTRA_IS_HARD_LOCKED to (isHardLocked || statusMode == MODE_HARD_LOCKED),
                EXTRA_STATUS_MODE to statusMode
            )
        }
    }
}
