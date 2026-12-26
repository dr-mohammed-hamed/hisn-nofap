package com.drmohammed.antiporn.wordshield.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemWordShieldWordBinding

/**
 * High-performance RecyclerView adapter for the Word Shield blocked words list.
 * Supports privacy masking (`••••••`) with in-place DiffUtil payload updates and
 * safe masked-delete prevention.
 */
class WordChipAdapter(
    private val onMaskedRowTap: (() -> Unit)? = null,
    private val onRemoveWord: (String) -> Unit
) : ListAdapter<WordChipAdapter.WordRowItem, WordChipAdapter.WordViewHolder>(DiffCallback) {

    data class WordRowItem(
        val word: String,
        val isVisible: Boolean
    )

    fun submitWords(words: List<String>, areWordsVisible: Boolean, commitCallback: (() -> Unit)? = null) {
        val items = words.map { WordRowItem(word = it, isVisible = areWordsVisible) }
        if (commitCallback != null) {
            submitList(items, commitCallback)
        } else {
            submitList(items)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WordViewHolder {
        val binding = ItemWordShieldWordBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return WordViewHolder(binding, onRemoveWord, onMaskedRowTap)
    }

    override fun onBindViewHolder(holder: WordViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(
        holder: WordViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_VISIBILITY)) {
            holder.bindVisibility(getItem(position))
        } else {
            holder.bind(getItem(position))
        }
    }

    class WordViewHolder(
        private val binding: ItemWordShieldWordBinding,
        private val onRemoveWord: (String) -> Unit,
        private val onMaskedRowTap: (() -> Unit)?
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundWord: String? = null
        private var boundVisible: Boolean = false

        init {
            binding.btnRemoveWord.setOnClickListener {
                if (boundVisible) {
                    boundWord?.let(onRemoveWord)
                }
            }
            binding.root.setOnClickListener {
                if (!boundVisible) {
                    onMaskedRowTap?.invoke()
                }
            }
        }

        fun bind(item: WordRowItem) {
            boundWord = item.word
            bindVisibility(item)
        }

        fun bindVisibility(item: WordRowItem) {
            boundWord = item.word
            boundVisible = item.isVisible
            if (item.isVisible) {
                binding.tvWordItem.text = item.word
            } else {
                binding.tvWordItem.setText(R.string.word_shield_masked_placeholder)
            }
            binding.btnRemoveWord.isVisible = item.isVisible
            binding.btnRemoveWord.isEnabled = item.isVisible
            binding.root.isClickable = !item.isVisible
            binding.root.isFocusable = !item.isVisible
            binding.root.contentDescription = if (item.isVisible) {
                null
            } else {
                binding.root.context.getString(R.string.word_shield_reveal_to_delete_hint)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<WordRowItem>() {
        override fun areItemsTheSame(oldItem: WordRowItem, newItem: WordRowItem): Boolean =
            oldItem.word == newItem.word

        override fun areContentsTheSame(oldItem: WordRowItem, newItem: WordRowItem): Boolean =
            oldItem == newItem

        override fun getChangePayload(oldItem: WordRowItem, newItem: WordRowItem): Any? =
            resolveChangePayload(oldItem, newItem)
    }

    companion object {
        internal const val PAYLOAD_VISIBILITY = "payload_visibility"

        internal fun resolveChangePayload(oldItem: WordRowItem, newItem: WordRowItem): Any? =
            if (oldItem.word == newItem.word && oldItem.isVisible != newItem.isVisible) {
                PAYLOAD_VISIBILITY
            } else {
                null
            }
    }
}
