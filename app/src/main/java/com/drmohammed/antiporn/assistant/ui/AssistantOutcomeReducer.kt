package com.drmohammed.antiporn.assistant.ui

import android.app.Application
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome

/**
 * Pure state reducer for [SendMessageOutcome] transitions in [AssistantViewModel].
 */
internal object AssistantOutcomeReducer {

    fun reduce(app: Application, current: AssistantUiState, outcome: SendMessageOutcome): AssistantUiState {
        return when (outcome) {
            is SendMessageOutcome.Success -> current.copy(
                isLoading = false,
                errorBanner = null,
                remainingToday = outcome.remainingToday ?: current.remainingToday
            )

            is SendMessageOutcome.CrisisOverride -> current.copy(
                isLoading = false,
                errorBanner = null
            )

            is SendMessageOutcome.OfflineFallback -> current.copy(
                isLoading = false,
                errorBanner = app.getString(R.string.assistant_error_offline)
            )

            is SendMessageOutcome.ServicePaused -> current.copy(
                isLoading = false,
                restoredDraftText = outcome.failedUserText.ifBlank { null },
                errorBanner = outcome.message.ifBlank { app.getString(R.string.assistant_error_paused) }
            )

            is SendMessageOutcome.RateLimited -> {
                val msg = outcome.retryAfterSeconds?.takeIf { it > 0 }?.let { seconds ->
                    app.getString(R.string.assistant_error_rate_limited, seconds)
                } ?: outcome.message.ifBlank { app.getString(R.string.assistant_error_rate_limited_generic) }
                current.copy(
                    isLoading = false,
                    restoredDraftText = outcome.failedUserText.ifBlank { null },
                    errorBanner = msg
                )
            }

            is SendMessageOutcome.Error -> current.copy(
                isLoading = false,
                restoredDraftText = outcome.failedUserText.ifBlank { null },
                errorBanner = outcome.message.ifBlank { app.getString(R.string.assistant_error_generic) }
            )
        }
    }
}
