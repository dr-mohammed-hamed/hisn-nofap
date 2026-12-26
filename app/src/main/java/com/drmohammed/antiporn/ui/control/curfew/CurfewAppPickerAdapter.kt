package com.drmohammed.antiporn.ui.control.curfew

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemCurfewAppPickerBinding
import com.drmohammed.antiporn.ui.accountability.AppIconResolver

/**
 * RecyclerView adapter for [CurfewAppPickerBottomSheet] presenting a clear 3-state chip selector
 * (Blocked / Open without internet / Open with internet) when allow-list + net isolation are active,
 * or a clear 2-state chip selector otherwise.
 */
class CurfewAppPickerAdapter(
    private val isLocalMode: Boolean,
    private val allowNetSelection: Boolean = true,
    private val isBlockMode: Boolean = false,
    private val onFlagsChanged: (CurfewAppPickerBottomSheet.CurfewAppItem, isRunAllowed: Boolean, isNetAllowed: Boolean) -> Unit
) : RecyclerView.Adapter<CurfewAppPickerAdapter.ViewHolder>() {

    private val items: MutableList<CurfewAppPickerBottomSheet.CurfewAppItem> = mutableListOf()

    fun submitItems(newItems: List<CurfewAppPickerBottomSheet.CurfewAppItem>) {
        val oldItems = items.toList()
        val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldItems[oldPos].packageName == newItems[newPos].packageName

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldItems[oldPos] == newItems[newPos]
        })
        items.clear()
        items.addAll(newItems)
        diffResult.dispatchUpdatesTo(this)
    }

    class ViewHolder(val binding: ItemCurfewAppPickerBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemCurfewAppPickerBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.binding.cgAppSelectionState.setOnCheckedStateChangeListener(null)
        AppIconResolver.cancelLoad(holder.binding.ivAppIcon)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val binding = holder.binding

        binding.tvAppName.text = item.appName
        binding.tvPackageName.text = item.packageName

        AppIconResolver.loadIcon(
            imageView = binding.ivAppIcon,
            packageName = item.packageName,
            appName = item.appName,
            isLocalMode = isLocalMode
        )

        binding.cgAppSelectionState.setOnCheckedStateChangeListener(null)

        val showNetState = allowNetSelection && !isBlockMode
        binding.chipStateOpenWithNet.visibility = if (showNetState) View.VISIBLE else View.GONE
        binding.chipStateBlocked.setText(R.string.curfew_state_blocked)
        binding.chipStateOpenNoNet.setText(
            if (isBlockMode) R.string.curfew_state_allowed_short else R.string.curfew_state_open_no_net
        )

        val checkedChipId = if (isBlockMode) {
            if (item.isRunAllowed) R.id.chipStateBlocked else R.id.chipStateOpenNoNet
        } else {
            when (CurfewAppSelectionState.fromFlags(item.isRunAllowed, item.isNetAllowed, showNetState)) {
                CurfewAppSelectionState.BLOCKED -> R.id.chipStateBlocked
                CurfewAppSelectionState.OPEN_NO_NET -> R.id.chipStateOpenNoNet
                CurfewAppSelectionState.OPEN_WITH_NET -> R.id.chipStateOpenWithNet
            }
        }
        binding.cgAppSelectionState.check(checkedChipId)

        binding.cgAppSelectionState.setOnCheckedStateChangeListener { _, checkedIds ->
            val selectedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            if (isBlockMode) {
                val blocked = selectedId == R.id.chipStateBlocked
                onFlagsChanged(item, blocked, false)
            } else {
                val selectedState = when (selectedId) {
                    R.id.chipStateOpenWithNet -> CurfewAppSelectionState.OPEN_WITH_NET
                    R.id.chipStateOpenNoNet -> CurfewAppSelectionState.OPEN_NO_NET
                    else -> CurfewAppSelectionState.BLOCKED
                }
                val (runAllowed, netAllowed) = CurfewAppSelectionState.toFlags(selectedState)
                onFlagsChanged(item, runAllowed, netAllowed && showNetState)
            }
        }
    }
}
