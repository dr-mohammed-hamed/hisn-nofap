package com.drmohammed.antiporn.ui.control.gate.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.DialogFragment
import com.drmohammed.antiporn.R
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Read-only Material 3 info dialog shown when the Ward taps a lock pill controlled by the
 * Guardian (APPROVAL_REQUIRED, HARD_LOCKED, or local GUARDIAN_APPROVAL).
 * Deliberately exposes only a single OK button with zero remove capability (Rule A1).
 */
class GuardianLockedInfoDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val targetId = arguments?.getString(EXTRA_TARGET_ID).orEmpty()
        val providedTitle = arguments?.getString(EXTRA_TITLE).orEmpty()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY)?.takeIf { it.isNotBlank() }
        val isHardLockedArg = arguments?.getBoolean(EXTRA_IS_HARD_LOCKED, false) == true
        val statusMode = arguments?.getString(EXTRA_STATUS_MODE)
            ?: if (isHardLockedArg) MODE_HARD_LOCKED else MODE_APPROVAL_IDLE
        val isHardLocked = statusMode == MODE_HARD_LOCKED || isHardLockedArg
        val targetLabel = if (providedTitle.isNotBlank()) providedTitle else {
            LockTargetLabelResolver.resolveTargetLabel(ctx, targetId)
        }
        val dp = ctx.resources.displayMetrics.density

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (4 * dp).toInt())
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = (12 * dp).toInt()
            }
        }
        val iconView = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt()).apply {
                marginEnd = (10 * dp).toInt()
            }
            setImageResource(R.drawable.ic_shield_device_owner)
            val tintAttr = if (isHardLocked) androidx.appcompat.R.attr.colorError else androidx.appcompat.R.attr.colorPrimary
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(MaterialColors.getColor(this, tintAttr)))
        }
        val tvTarget = TextView(ctx).apply {
            text = targetLabel
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_TitleSmall)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        headerRow.addView(iconView)
        headerRow.addView(tvTarget)
        container.addView(headerRow)

        val card = MaterialCardView(ctx).apply {
            radius = 14 * dp
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
            )
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        val tvBody = TextView(ctx).apply {
            setText(
                when (statusMode) {
                    MODE_HARD_LOCKED -> R.string.dialog_guardian_locked_info_body_hard
                    MODE_APPROVAL_PENDING -> R.string.guardian_locked_info_body_pending
                    MODE_APPROVAL_READY -> R.string.guardian_locked_info_body_ready
                    else -> R.string.dialog_guardian_locked_info_body_approval
                }
            )
            TextViewCompat.setTextAppearance(this, R.style.TextAppearance_Hisn_BodyMedium)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            val cardPad = (16 * dp).toInt()
            setPadding(cardPad, cardPad, cardPad, cardPad)
        }
        card.addView(tvBody)
        container.addView(card)

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.dialog_guardian_locked_info_title)
            .setView(container)

        if (statusMode == MODE_APPROVAL_IDLE && !isHardLocked && requestKey != null) {
            builder
                .setPositiveButton(R.string.btn_request_guardian_approval) { _, _ ->
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_REQUEST_APPROVAL to true,
                            EXTRA_TARGET_ID to targetId
                        )
                    )
                }
                .setNegativeButton(R.string.app_control_btn_close, null)
        } else {
            builder.setPositiveButton(android.R.string.ok, null)
        }

        return builder.create()
    }

    companion object {
        const val TAG = "GuardianLockedInfoDialog"
        const val EXTRA_TARGET_ID = "extra_target_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_HARD_LOCKED = "extra_is_hard_locked"
        const val EXTRA_STATUS_MODE = "extra_status_mode"
        const val EXTRA_REQUEST_KEY = "extra_request_key"
        const val RESULT_REQUEST_APPROVAL = "result_request_approval"
        const val MODE_HARD_LOCKED = "hard_locked"
        const val MODE_APPROVAL_IDLE = "approval_idle"
        const val MODE_APPROVAL_PENDING = "approval_pending"
        const val MODE_APPROVAL_READY = "approval_ready"

        fun newInstance(
            targetId: String,
            title: String? = null,
            isHardLocked: Boolean = false,
            statusMode: String = if (isHardLocked) MODE_HARD_LOCKED else MODE_APPROVAL_IDLE,
            requestKey: String? = null
        ): GuardianLockedInfoDialogFragment = GuardianLockedInfoDialogFragment().apply {
            arguments = bundleOf(
                EXTRA_TARGET_ID to targetId,
                EXTRA_TITLE to title,
                EXTRA_IS_HARD_LOCKED to (isHardLocked || statusMode == MODE_HARD_LOCKED),
                EXTRA_STATUS_MODE to statusMode,
                EXTRA_REQUEST_KEY to requestKey
            )
        }
    }
}
