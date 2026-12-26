package com.drmohammed.antiporn.wordshield.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.core.view.OnReceiveContentListener
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityWordShieldSettingsBinding
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnHaptics
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import java.util.Locale

/**
 * ViewBinder for Word Shield's collapsible Blocked Words card: quick-add row
 * (with multi-line paste support), privacy masking toggle, inline search (>10 words),
 * bounded scrollable list, and masked-row hint feedback.
 */
internal class WordShieldWordsViewBinder(
    private val binding: ActivityWordShieldSettingsBinding,
    private val onToggleExpanded: () -> Unit,
    private val onAutoExpand: () -> Unit,
    private val onToggleVisibility: () -> Unit,
    private val onAddWords: (String) -> WordShieldSettingsViewModel.AddWordsResult,
    private val onRemoveWord: (String) -> Unit,
    private val onSearchQueryChanged: (String) -> Unit,
    private val onPendingInputChanged: (Boolean) -> Unit
) {
    private val context get() = binding.root.context
    private val wordAdapter = WordChipAdapter(
        onMaskedRowTap = {
            HisnFeedback.show(binding.root, R.string.word_shield_reveal_to_delete_hint, HisnFeedback.Severity.INFO)
        },
        onRemoveWord = onRemoveWord
    )
    private var lastExpandedState: Boolean? = null
    private var isCurrentlyRevealed = false
    private var lastWordCount = 0
    private var isSuppressingSearchCallback = false

    @SuppressLint("ClickableViewAccessibility")
    fun setup() {
        binding.rvBlockedWords.layoutManager = LinearLayoutManager(context)
        binding.rvBlockedWords.adapter = wordAdapter
        (binding.rvBlockedWords.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        // Keep vertical drag inside the bounded 260dp RecyclerView smooth inside NestedScrollView.
        binding.rvBlockedWords.setOnTouchListener { v, event ->
            val canScroll = v.canScrollVertically(-1) || v.canScrollVertically(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (canScroll) v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        // Convert multi-line pasted lists into comma-separated tokens before single-line EditText strips newlines.
        ViewCompat.setOnReceiveContentListener(
            binding.etAddWord,
            arrayOf("text/plain", "text/html"),
            OnReceiveContentListener { _, payload ->
                val clip = payload.clip
                val rawText = buildString {
                    for (i in 0 until clip.itemCount) {
                        val text = clip.getItemAt(i).coerceToText(context)?.toString().orEmpty()
                        if (text.isNotEmpty()) {
                            if (isNotEmpty()) append('\n')
                            append(text)
                        }
                    }
                }
                if (!rawText.contains('\n') && !rawText.contains('\r')) return@OnReceiveContentListener payload
                val normalized = rawText.replace(NEWLINE_REGEX, ", ").trim(' ', ',', '،')
                if (normalized.isEmpty()) return@OnReceiveContentListener null
                val editable = binding.etAddWord.text
                if (editable != null) {
                    val rawStart = binding.etAddWord.selectionStart.coerceIn(0, editable.length)
                    val rawEnd = binding.etAddWord.selectionEnd.coerceIn(0, editable.length)
                    val start = minOf(rawStart, rawEnd)
                    val end = maxOf(rawStart, rawEnd)
                    val needsLeadingSep = start > 0 && !isWordSeparator(editable[start - 1])
                    val needsTrailingSep = end < editable.length && !isWordSeparator(editable[end])
                    val replacement = buildString {
                        if (needsLeadingSep) append(", ")
                        append(normalized)
                        if (needsTrailingSep) append(", ")
                    }
                    editable.replace(start, end, replacement)
                } else {
                    binding.etAddWord.setText(normalized)
                }
                null
            }
        )

        binding.layoutWordsHeader.setOnClickListener {
            HisnHaptics.toggle(it)
            onToggleExpanded()
        }

        binding.btnToggleWordsVisibility.setOnClickListener {
            HisnHaptics.toggle(it)
            val isCollapsed = lastExpandedState == false
            onToggleVisibility()
            if (isCollapsed && !isCurrentlyRevealed) onAutoExpand()
        }

        binding.btnAddWord.setOnClickListener { submitPendingWords(showFeedback = true) }

        binding.etAddWord.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitPendingWords(showFeedback = true)
                true
            } else {
                false
            }
        }

        binding.etAddWord.doAfterTextChanged { text -> onPendingInputChanged(!text.isNullOrBlank()) }
        binding.etSearchWords.doAfterTextChanged { text ->
            if (!isSuppressingSearchCallback) {
                onSearchQueryChanged(text?.toString().orEmpty())
            }
        }
    }

    fun submitPendingWords(showFeedback: Boolean): WordShieldSettingsViewModel.AddWordsResult {
        val raw = binding.etAddWord.text?.toString().orEmpty()
        if (raw.isBlank()) return WordShieldSettingsViewModel.AddWordsResult(0, 0, 0)

        val wasEmpty = lastWordCount == 0
        val result = onAddWords(raw)
        val shouldKeepInputForCorrection = result.addedCount == 0 && result.rejectedCount > 0
        if (!shouldKeepInputForCorrection) {
            binding.etAddWord.setText("")
            onPendingInputChanged(false)
        }
        if (wasEmpty && result.addedCount > 0) onAutoExpand()

        if (showFeedback) showAddResultFeedback(result)
        return result
    }

    private fun showAddResultFeedback(result: WordShieldSettingsViewModel.AddWordsResult) {
        val skipped = result.duplicateCount + result.rejectedCount
        when {
            result.addedCount > 0 && skipped > 0 -> HisnFeedback.show(
                binding.root,
                context.getString(R.string.word_shield_add_result_mixed, result.addedCount, skipped),
                HisnFeedback.Severity.INFO
            )
            result.addedCount > 0 -> HisnFeedback.show(
                binding.root,
                context.getString(R.string.word_shield_add_result_added, result.addedCount),
                HisnFeedback.Severity.SUCCESS
            )
            else -> HisnFeedback.show(
                binding.root,
                R.string.word_shield_add_result_none,
                HisnFeedback.Severity.WARNING
            )
        }
    }

    fun hasPendingInput(): Boolean = !binding.etAddWord.text.isNullOrBlank()

    fun render(state: WordShieldSettingsUiState) {
        val words = state.config.blockedWords
        lastWordCount = words.size
        isCurrentlyRevealed = state.areWordsVisible

        binding.tvWordCount.text = context.getString(R.string.word_shield_words_count, words.size)
        binding.btnToggleWordsVisibility.setImageResource(
            if (state.areWordsVisible) R.drawable.ic_visibility else R.drawable.ic_visibility_off
        )
        val visibilityCd = context.getString(
            if (state.areWordsVisible) R.string.word_shield_hide_words_cd else R.string.word_shield_show_words_cd
        )
        binding.btnToggleWordsVisibility.contentDescription = visibilityCd
        ViewCompat.setStateDescription(binding.btnToggleWordsVisibility, visibilityCd)

        val animate = lastExpandedState != null && lastExpandedState != state.isWordsExpanded
        if (lastExpandedState != state.isWordsExpanded) {
            lastExpandedState = state.isWordsExpanded
            applyExpanded(state.isWordsExpanded, animate)
        }

        val showSearch = words.size > SEARCH_THRESHOLD && state.areWordsVisible
        binding.tilSearchWords.isVisible = showSearch
        val effectiveQuery = if (showSearch) state.wordSearchQuery.trim() else ""
        if (!showSearch && !binding.etSearchWords.text.isNullOrEmpty()) {
            isSuppressingSearchCallback = true
            try {
                binding.etSearchWords.setText("")
            } finally {
                isSuppressingSearchCallback = false
            }
            onSearchQueryChanged("")
        }

        val filteredWords = if (effectiveQuery.isEmpty()) {
            words
        } else {
            val lowerQuery = effectiveQuery.lowercase(Locale.ROOT)
            val canonicalQuery = WordShieldConfig.canonicalWordKey(effectiveQuery)
            words.filter { word ->
                word.lowercase(Locale.ROOT).contains(lowerQuery) ||
                    (canonicalQuery.isNotEmpty() && WordShieldConfig.canonicalWordKey(word).contains(canonicalQuery))
            }
        }

        val hasNoWords = words.isEmpty()
        val hasNoSearchMatches = !hasNoWords && filteredWords.isEmpty()
        binding.tvEmptyWords.isVisible = hasNoWords
        binding.tvSearchNoResults.isVisible = hasNoSearchMatches
        binding.rvBlockedWords.isVisible = !hasNoWords && !hasNoSearchMatches
        wordAdapter.submitWords(filteredWords, state.areWordsVisible)
    }

    private fun applyExpanded(expanded: Boolean, animate: Boolean) {
        binding.layoutWordsCollapsibleBody.isVisible = expanded
        val targetRotation = if (expanded) 180f else 0f
        binding.ivWordsExpandChevron.animate().cancel()
        if (animate) binding.ivWordsExpandChevron.animate().rotation(targetRotation).setDuration(180L).start()
        else binding.ivWordsExpandChevron.rotation = targetRotation
        val stateRes = if (expanded) R.string.waqfa_section_expanded_state else R.string.waqfa_section_collapsed_state
        ViewCompat.setStateDescription(binding.layoutWordsHeader, context.getString(stateRes))
        ViewCompat.replaceAccessibilityAction(
            binding.layoutWordsHeader,
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            context.getString(R.string.word_shield_words_expand_cd),
            null
        )
    }

    private fun isWordSeparator(ch: Char): Boolean = ch.isWhitespace() || ch == ',' || ch == '،'

    fun cancelAnimations() {
        binding.ivWordsExpandChevron.animate().cancel()
    }

    private companion object {
        const val SEARCH_THRESHOLD = 10
        val NEWLINE_REGEX = Regex("[\\r\\n]+")
    }
}
