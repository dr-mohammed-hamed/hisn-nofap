package com.drmohammed.antiporn.wordshield.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ItemWordShieldWordBinding

/**
 * High-performance RecyclerView adapter for the Word Shield blocked words list.
 * Supports privacy masking (`••••••`) and smooth diffed updates for large lists.
 */
class WordChipAdapter(
    private val onRemoveWord: (String) -> Unit
) : ListAdapter<WordChipAdapter.WordRowItem, WordChipAdapter.WordViewHolder>(DiffCallback) {

    data class WordRowItem(
        val word: String,
        val isVisible: Boolean
    )

    fun submitWords(words: List<String>, areWordsVisible: Boolean) {
        submitList(words.map { WordRowItem(word = it, isVisible = areWordsVisible) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WordViewHolder {
        val binding = ItemWordShieldWordBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return WordViewHolder(binding, onRemoveWord)
    }

    override fun onBindViewHolder(holder: WordViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class WordViewHolder(
        private val binding: ItemWordShieldWordBinding,
        private val onRemoveWord: (String) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundWord: String? = null

        init {
            binding.btnRemoveWord.setOnClickListener {
                boundWord?.let(onRemoveWord)
            }
        }

        fun bind(item: WordRowItem) {
            boundWord = item.word
            if (item.isVisible) {
                binding.tvWordItem.text = item.word
            } else {
                binding.tvWordItem.setText(R.string.word_shield_masked_placeholder)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<WordRowItem>() {
        override fun areItemsTheSame(oldItem: WordRowItem, newItem: WordRowItem): Boolean =
            oldItem.word == newItem.word

        override fun areContentsTheSame(oldItem: WordRowItem, newItem: WordRowItem): Boolean =
            oldItem == newItem
    }
}
