package com.drmohammed.antiporn.assistant.domain

import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity

/**
 * Assembled prompt context window bounded by message count and character budget
 * so assistant requests remain fast, deterministic, and cost-controlled.
 */
data class AssembledContextWindow(
    val rollingSummary: String,
    val memoryNotes: List<AssistantMemoryNoteEntity>,
    val recentMessages: List<AssistantMessageEntity>,
    val approxCharCount: Int
)

object ContextWindowAssembler {

    const val MAX_RECENT_MESSAGES = 12
    const val MAX_TOTAL_CHARS = 8_000
    const val MAX_SUMMARY_CHARS = 1_500
    const val MAX_NOTES_CHARS = 1_500
    const val MAX_SINGLE_MESSAGE_CHARS = 1_200

    fun assemble(
        rollingSummary: String,
        memoryNotes: List<AssistantMemoryNoteEntity>,
        activeMessages: List<AssistantMessageEntity>,
        maxRecentMessages: Int = MAX_RECENT_MESSAGES,
        maxTotalChars: Int = MAX_TOTAL_CHARS
    ): AssembledContextWindow {
        val boundedSummary = rollingSummary.trim().take(MAX_SUMMARY_CHARS)
        var usedChars = boundedSummary.length

        val boundedNotes = mutableListOf<AssistantMemoryNoteEntity>()
        var notesChars = 0
        for (note in memoryNotes) {
            val trimmedContent = note.content.trim()
            if (trimmedContent.isEmpty()) continue
            val entryLen = note.category.length + trimmedContent.length + 4
            if (notesChars + entryLen > MAX_NOTES_CHARS) break
            if (usedChars + entryLen > maxTotalChars) break
            boundedNotes.add(note.copy(content = trimmedContent))
            notesChars += entryLen
            usedChars += entryLen
        }

        val conversationalMessages = activeMessages
            .filter {
                it.role == AssistantMessageEntity.ROLE_USER ||
                    it.role == AssistantMessageEntity.ROLE_ASSISTANT
            }
            .takeLast(maxRecentMessages)

        // Walk newest-to-oldest so the most recent turns are always prioritized within budget.
        val selectedReversed = mutableListOf<AssistantMessageEntity>()
        for (msg in conversationalMessages.asReversed()) {
            val clipped = msg.content.trim().take(MAX_SINGLE_MESSAGE_CHARS)
            if (clipped.isEmpty()) continue
            if (usedChars + clipped.length > maxTotalChars && selectedReversed.isNotEmpty()) {
                break
            }
            selectedReversed.add(msg.copy(content = clipped))
            usedChars += clipped.length
        }

        return AssembledContextWindow(
            rollingSummary = boundedSummary,
            memoryNotes = boundedNotes,
            recentMessages = selectedReversed.reversed(),
            approxCharCount = usedChars
        )
    }
}
