package com.drmohammed.antiporn.plus.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemPlusChannelBinding
import com.drmohammed.antiporn.plus.model.PlusPaymentChannel
import java.util.Locale

class PlusChannelsAdapter(
    private val onCopyClick: (PlusPaymentChannel) -> Unit,
    private val onOpenClick: (PlusPaymentChannel) -> Unit
) : ListAdapter<PlusPaymentChannel, PlusChannelsAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemPlusChannelBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemPlusChannelBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(channel: PlusPaymentChannel) {
            val isArabic = Locale.getDefault().language.startsWith("ar")
            binding.tvChannelTitle.text = if (isArabic) channel.titleAr else channel.titleEn
            binding.tvChannelValue.text = channel.displayValue
            val instructions = if (isArabic) channel.instructionsAr else channel.instructionsEn
            binding.tvChannelInstructions.isVisible = instructions.isNotBlank()
            binding.tvChannelInstructions.text = instructions

            binding.btnChannelOpen.isVisible = !channel.actionUrl.isNullOrBlank()
            binding.btnChannelOpen.setText(
                if (channel.targetPackage.isNullOrBlank()) R.string.plus_method_open_link
                else R.string.plus_method_open
            )
            binding.btnChannelCopy.setOnClickListener { onCopyClick(channel) }
            binding.btnChannelOpen.setOnClickListener { onOpenClick(channel) }
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<PlusPaymentChannel>() {
            override fun areItemsTheSame(
                oldItem: PlusPaymentChannel,
                newItem: PlusPaymentChannel
            ): Boolean = oldItem.id == newItem.id

            override fun areContentsTheSame(
                oldItem: PlusPaymentChannel,
                newItem: PlusPaymentChannel
            ): Boolean = oldItem == newItem
        }
    }
}
