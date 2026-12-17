package com.drmohammed.antiporn.assistant.ui

import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.domain.AssistantMode
import com.drmohammed.antiporn.assistant.domain.AssistantResponsePreferences
import com.drmohammed.antiporn.ui.common.HisnFeedback

data class AssistantFeedbackEvent(
    val message: String,
    val severity: HisnFeedback.Severity = HisnFeedback.Severity.INFO
)

data class AssistantUiState(
    val sessionId: String = "",
    val sessionTitle: String = "",
    val messages: List<AssistantMessageEntity> = emptyList(),
    val sessions: List<AssistantSessionEntity> = emptyList(),
    val memoryNotes: List<AssistantMemoryNoteEntity> = emptyList(),
    val activeMode: AssistantMode = AssistantMode.CHAT,
    val preferences: AssistantResponsePreferences = AssistantResponsePreferences(),
    val isLoading: Boolean = false,
    val isIncognito: Boolean = false,
    val remainingToday: Int? = null,
    val errorBanner: String? = null,
    val restoredDraftText: String? = null,
    val isArabic: Boolean = true
)
