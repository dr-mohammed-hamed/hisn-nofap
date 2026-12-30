package com.drmohammed.antiporn.ui.accountability

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.BottomSheetApprovalsWardPickerBinding
import com.drmohammed.antiporn.databinding.ItemApprovalsWardOptionBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class GuardianApprovalsWardPickerSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetApprovalsWardPickerBinding? = null
    private val binding: BottomSheetApprovalsWardPickerBinding?
        get() = _binding

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val created = BottomSheetApprovalsWardPickerBinding.inflate(inflater, container, false)
        _binding = created
        return created.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = arguments ?: return
        val wardIds = args.getStringArrayList(ARG_WARD_IDS).orEmpty()
        val wardNames = args.getStringArrayList(ARG_WARD_NAMES).orEmpty()
        val pendingCounts = args.getIntegerArrayList(ARG_PENDING_COUNTS).orEmpty()
        val totalPending = args.getInt(ARG_TOTAL_PENDING, 0)
        val selectedWardId = args.getString(ARG_SELECTED_WARD_ID)

        val options = mutableListOf(
            WardOption(
                wardId = null,
                displayName = getString(R.string.filter_all_wards),
                pendingCount = totalPending,
                isSelected = selectedWardId == null
            )
        )
        wardIds.forEachIndexed { index, id ->
            val name = wardNames.getOrNull(index).orEmpty().ifBlank { getString(R.string.status_ward_badge) }
            val pending = pendingCounts.getOrNull(index) ?: 0
            options.add(
                WardOption(
                    wardId = id,
                    displayName = name,
                    pendingCount = pending,
                    isSelected = selectedWardId == id
                )
            )
        }

        val currentBinding = binding ?: return
        currentBinding.rvWardOptions.layoutManager = LinearLayoutManager(requireContext())
        currentBinding.rvWardOptions.adapter = WardOptionsAdapter(options) { chosenWardId ->
            if (!isAdded) return@WardOptionsAdapter
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putString(RESULT_WARD_ID, chosenWardId) }
            )
            dismissAllowingStateLoss()
        }
    }

    override fun onDestroyView() {
        _binding?.rvWardOptions?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private data class WardOption(
        val wardId: String?,
        val displayName: String,
        val pendingCount: Int,
        val isSelected: Boolean
    )

    private class WardOptionsAdapter(
        private val items: List<WardOption>,
        private val onSelect: (String?) -> Unit
    ) : RecyclerView.Adapter<WardOptionsAdapter.OptionViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OptionViewHolder {
            val itemBinding = ItemApprovalsWardOptionBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return OptionViewHolder(itemBinding)
        }

        override fun onBindViewHolder(holder: OptionViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class OptionViewHolder(
            private val itemBinding: ItemApprovalsWardOptionBinding
        ) : RecyclerView.ViewHolder(itemBinding.root) {
            fun bind(option: WardOption) {
                itemBinding.tvWardOptionName.text = option.displayName
                if (option.pendingCount > 0) {
                    val ctx = itemBinding.root.context
                    itemBinding.cardWardPendingBadge.visibility = View.VISIBLE
                    itemBinding.tvWardPendingBadge.text = ctx.resources.getQuantityString(
                        R.plurals.ward_pending_requests_badge,
                        option.pendingCount,
                        option.pendingCount
                    )
                } else {
                    itemBinding.cardWardPendingBadge.visibility = View.GONE
                }
                itemBinding.ivSelectedCheck.visibility = if (option.isSelected) View.VISIBLE else View.INVISIBLE
                itemBinding.root.isSelected = option.isSelected
                itemBinding.root.setOnClickListener { onSelect(option.wardId) }
            }
        }
    }

    companion object {
        const val REQUEST_KEY = "req_approvals_ward_picker"
        const val RESULT_WARD_ID = "result_ward_id"
        private const val ARG_WARD_IDS = "arg_ward_ids"
        private const val ARG_WARD_NAMES = "arg_ward_names"
        private const val ARG_PENDING_COUNTS = "arg_pending_counts"
        private const val ARG_TOTAL_PENDING = "arg_total_pending"
        private const val ARG_SELECTED_WARD_ID = "arg_selected_ward_id"

        fun newInstance(
            wards: List<Pair<String, String>>,
            selectedWardId: String?,
            pendingCountForWard: (String?) -> Int
        ): GuardianApprovalsWardPickerSheet = GuardianApprovalsWardPickerSheet().apply {
            arguments = Bundle().apply {
                putStringArrayList(ARG_WARD_IDS, ArrayList(wards.map { it.first }))
                putStringArrayList(ARG_WARD_NAMES, ArrayList(wards.map { it.second }))
                putIntegerArrayList(ARG_PENDING_COUNTS, ArrayList(wards.map { pendingCountForWard(it.first) }))
                putInt(ARG_TOTAL_PENDING, pendingCountForWard(null))
                putString(ARG_SELECTED_WARD_ID, selectedWardId)
            }
        }
    }
}
