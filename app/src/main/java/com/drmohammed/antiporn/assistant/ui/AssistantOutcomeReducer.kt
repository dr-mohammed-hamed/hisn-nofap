package com.drmohammed.antiporn.assistant.ui

import android.app.Application
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.data.remote.AssistantImageAttachment
import com.drmohammed.antiporn.assistant.data.remote.MAX_IMAGES_PER_MESSAGE
import com.drmohammed.antiporn.assistant.domain.SendMessageOutcome

/**
 * Pure state reducer for [SendMessageOutcome] transitions in [AssistantViewModel].
 */
internal object AssistantOutcomeReducer {

    private val REJECTED_IMAGE_ERROR_CODES = setOf(
        "image_daily_limit_exceeded",
        "plus_image_fair_use_reached",
        "images_disabled",
        "invalid_image",
        "unsupported_image_type",
        "image_too_large",
        "too_many_images"
    )

    private fun mergeRestoredImages(
        currentPending: List<AssistantImageAttachment>,
        failedImages: List<AssistantImageAttachment>,
        errorCode: String
    ): List<AssistantImageAttachment> {
        if (failedImages.isEmpty() || errorCode in REJECTED_IMAGE_ERROR_CODES) {
            return currentPending
        }
        return (currentPending + failedImages)
            .distinctBy { it.id }
            .take(MAX_IMAGES_PER_MESSAGE)
    }

    fun reduce(app: Application, current: AssistantUiState, outcome: SendMessageOutcome): AssistantUiState {
        return reduce(current, outcome) { resId, formatArg ->
            if (formatArg != null) app.getString(resId, formatArg) else app.getString(resId)
        }
    }

    internal fun reduce(
        current: AssistantUiState,
        outcome: SendMessageOutcome,
        resolveString: (resId: Int, formatArg: Int?) -> String
    ): AssistantUiState {
        return when (outcome) {
            is SendMessageOutcome.Success -> current.copy(
                isLoading = false,
                errorBanner = null,
                remainingToday = outcome.remainingToday ?: current.remainingToday,
                imageRemainingToday = outcome.imageRemainingToday ?: current.imageRemainingToday
            )

            is SendMessageOutcome.CrisisOverride -> current.copy(
                isLoading = false,
                errorBanner = null
            )

            is SendMessageOutcome.OfflineFallback -> current.copy(
                isLoading = false,
                errorBanner = resolveString(R.string.assistant_error_offline, null)
            )

            is SendMessageOutcome.ServicePaused -> current.copy(
                isLoading = false,
                restoredDraftText = outcome.failedUserText.ifBlank { null },
                pendingImages = mergeRestoredImages(current.pendingImages, outcome.failedImages, outcome.errorCode),
                restoredImages = emptyList(),
                errorBanner = outcome.message.ifBlank { resolveString(R.string.assistant_error_paused, null) }
            )

            is SendMessageOutcome.RateLimited -> {
                val msg = when (outcome.errorCode) {
                    "plus_fair_use_reached" -> resolveString(R.string.assistant_error_plus_fair_use, null)
                    "plus_image_fair_use_reached" -> resolveString(R.string.assistant_error_plus_image_fair_use, null)
                    "", "minute_limit_exceeded" -> {
                        outcome.retryAfterSeconds?.takeIf { it > 0 }?.let { seconds ->
                            resolveString(R.string.assistant_error_rate_limited, seconds)
                        } ?: outcome.message.ifBlank { resolveString(R.string.assistant_error_rate_limited_generic, null) }
                    }
                    else -> outcome.message.ifBlank { resolveString(R.string.assistant_error_rate_limited_generic, null) }
                }
                current.copy(
                    isLoading = false,
                    remainingToday = outcome.remainingToday ?: current.remainingToday,
                    imageRemainingToday = outcome.imageRemainingToday ?: current.imageRemainingToday,
                    restoredDraftText = outcome.failedUserText.ifBlank { null },
                    pendingImages = mergeRestoredImages(current.pendingImages, outcome.failedImages, outcome.errorCode),
                    restoredImages = emptyList(),
                    errorBanner = msg
                )
            }

            is SendMessageOutcome.Error -> {
                val fallbackMsg = if (outcome.statusCode == 413) {
                    if (outcome.errorCode == "image_too_large") {
                        resolveString(R.string.assistant_error_image_too_large, null)
                    } else {
                        resolveString(R.string.assistant_error_payload_too_large, null)
                    }
                } else {
                    resolveString(R.string.assistant_error_generic, null)
                }
                current.copy(
                    isLoading = false,
                    restoredDraftText = outcome.failedUserText.ifBlank { null },
                    pendingImages = mergeRestoredImages(current.pendingImages, outcome.failedImages, outcome.errorCode),
                    restoredImages = emptyList(),
                    errorBanner = outcome.message.ifBlank { fallbackMsg }
                )
            }
        }
    }
}
