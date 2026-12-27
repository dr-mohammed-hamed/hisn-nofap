package com.drmohammed.antiporn.ui.control.gate.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.databinding.BottomSheetLockTargetPickerBinding
import com.drmohammed.antiporn.databinding.ItemLockTargetPickerHeaderBinding
import com.drmohammed.antiporn.databinding.ItemLockTargetPickerRowBinding
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import org.koin.core.context.GlobalContext

/**
 * Allows picking any lockable page or high-value option directly from the Key Vault.
 * Explicitly excludes AI Shield targets per product scope.
 */
class LockTargetPickerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetLockTargetPickerBinding? = null
    private val binding get() = requireNotNull(_binding)
    private var selected = false

    private val lockStore: SelfControlLockStore?
        get() = GlobalContext.getOrNull()?.getOrNull()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetLockTargetPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)
        renderTargets()
    }

    private fun renderTargets() {
        val ctx = context ?: return
        val inflater = LayoutInflater.from(ctx)
        val store = lockStore
        val policy = runCatching {
            PolicyRepository.getInstance(ctx.applicationContext ?: ctx).getCurrentPolicy()
        }.getOrNull()
        val requestKey = arguments?.getString(EXTRA_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val dp = resources.displayMetrics.density
        binding.layoutTargetPickerList.removeAllViews()

        val groups: List<Pair<Int, List<String>>> = listOf(
            R.string.lock_picker_group_pages to LockTargetIds.ALL_PAGES.toList(),
            R.string.lock_picker_group_options to KEY_OPTIONS
        )

        groups.forEachIndexed { groupIndex, (headerRes, ids) ->
            val headerBinding = ItemLockTargetPickerHeaderBinding.inflate(
                inflater,
                binding.layoutTargetPickerList,
                false
            )
            headerBinding.tvPickerHeader.setText(headerRes)
            if (groupIndex == 0) {
                (headerBinding.root.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin =
                    (4 * dp).toInt()
            }
            binding.layoutTargetPickerList.addView(headerBinding.root)

            ids.forEachIndexed { idx, targetId ->
                val title = LockTargetLabelResolver.resolveTargetLabel(ctx, targetId, policy)
                val rowBinding = ItemLockTargetPickerRowBinding.inflate(
                    inflater,
                    binding.layoutTargetPickerList,
                    false
                )
                rowBinding.tvPickerTargetTitle.text = title
                if (store != null) {
                    rowBinding.pillPickerTargetStatus.isVisible = true
                    rowBinding.pillPickerTargetStatus.bindForTarget(
                        targetId = targetId,
                        lockStore = store,
                        policy = policy
                    )
                } else {
                    rowBinding.pillPickerTargetStatus.isVisible = false
                }
                rowBinding.root.setOnClickListener {
                    if (selected || !isAdded) return@setOnClickListener
                    selected = true
                    HisnHaptics.confirm(it)
                    parentFragmentManager.setFragmentResult(
                        requestKey,
                        bundleOf(
                            RESULT_KEY_SELECTED_TARGET_ID to targetId,
                            RESULT_KEY_SELECTED_TITLE to title
                        )
                    )
                    dismissAllowingStateLoss()
                }
                binding.layoutTargetPickerList.addView(rowBinding.root)

                if (idx < ids.lastIndex) {
                    binding.layoutTargetPickerList.addView(
                        View(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                (1 * dp).toInt().coerceAtLeast(1)
                            )
                            setBackgroundColor(
                                MaterialColors.getColor(
                                    this,
                                    com.google.android.material.R.attr.colorOutlineVariant
                                )
                            )
                        }
                    )
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "LockTargetPickerBottomSheet"
        const val EXTRA_REQUEST_KEY = "request_key"
        const val DEFAULT_REQUEST_KEY = "lock_target_picker_result"
        const val RESULT_KEY_SELECTED_TARGET_ID = "selected_target_id"
        const val RESULT_KEY_SELECTED_TITLE = "selected_title"

        private val KEY_OPTIONS: List<String> = listOf(
            LockTargetIds.WEB_DNS,
            LockTargetIds.WEB_SITE_RULES,
            LockTargetIds.CURFEW_MASTER,
            LockTargetIds.CURFEW_SCHEDULE,
            LockTargetIds.FORTRESS_EMERGENCY,
            LockTargetIds.WAQFA_MASTER,
            LockTargetIds.HB_MASTER,
            LockTargetIds.WS_MASTER,
            LockTargetIds.OTHER_DATETIME,
            LockTargetIds.OTHER_CLEAR_DATA
        )

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): LockTargetPickerBottomSheet =
            LockTargetPickerBottomSheet().apply {
                arguments = bundleOf(EXTRA_REQUEST_KEY to requestKey)
            }
    }
}
