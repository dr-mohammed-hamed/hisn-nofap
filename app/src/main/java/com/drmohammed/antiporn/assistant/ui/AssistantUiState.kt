package com.drmohammed.antiporn.assistant.ui

import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.local.AssistantMemoryNoteEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantMessageEntity
import com.drmohammed.antiporn.assistant.data.local.AssistantSessionEntity
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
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
    val imageRemainingToday: Int? = null,
    val isPlusActive: Boolean = false,
    val pendingImages: List<AssistantImageAttachment> = emptyList(),
    val isProcessingImages: Boolean = false,
    val restoredImages: List<AssistantImageAttachment> = emptyList(),
    val errorBanner: String? = null,
    val restoredDraftText: String? = null,
    val isArabic: Boolean = true,
    val thumbnailVersion: Long = 0L
)

internal fun AssistantUiState.withPlusEntitlement(isPlusActive: Boolean): AssistantUiState {
    return if (!this.isPlusActive && isPlusActive) {
        copy(
            isPlusActive = true,
            remainingToday = null,
            imageRemainingToday = null
        )
    } else {
        copy(isPlusActive = isPlusActive)
    }
}

internal fun lowQuotaMessageResId(
    remainingToday: Int?,
    isPlusActive: Boolean = false
): Int? {
    if (isPlusActive) return null
    return when (remainingToday) {
        3 -> R.string.assistant_quota_low_3
        2 -> R.string.assistant_quota_low_2
        1 -> R.string.assistant_quota_low_1
        else -> null
    }
}

internal fun resolveActiveSessionTitle(
    sessions: List<AssistantSessionEntity>,
    activeSessionId: String,
    currentTitle: String
): String = sessions.firstOrNull { it.id == activeSessionId }?.title ?: currentTitle
