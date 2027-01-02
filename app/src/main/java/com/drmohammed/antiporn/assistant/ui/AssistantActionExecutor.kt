package com.drmohammed.antiporn.assistant.ui

import android.app.Application
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.assistant.domain.ActionExecutionResult
import com.drmohammed.antiporn.assistant.domain.AiActionRegistry
import com.drmohammed.antiporn.assistant.domain.SafeAiAction
import com.drmohammed.antiporn.ui.common.HisnFeedback
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Executes whitelisted [SafeAiAction]s and maps their outcome to an optional [AssistantFeedbackEvent].
 */
internal object AssistantActionExecutor {

    private const val TAG = "Hisn_AssistantAct"

    suspend fun execute(
        app: Application,
        action: SafeAiAction,
        userNote: String? = null,
        onEvent: (AssistantFeedbackEvent) -> Unit
    ) {
        try {
            if (action == SafeAiAction.REPORT_BUG) {
                onEvent(
                    AssistantFeedbackEvent(
                        app.getString(R.string.assistant_report_uploading),
                        HisnFeedback.Severity.INFO
                    )
                )
            }
            when (val result = AiActionRegistry.executeAction(app, action, userNote)) {
                ActionExecutionResult.Navigated -> Unit
                ActionExecutionResult.TelegramLinkCopied -> onEvent(
                    AssistantFeedbackEvent(
                        app.getString(R.string.toast_telegram_link_copied),
                        HisnFeedback.Severity.INFO
                    )
                )
                is ActionExecutionResult.ReportUploaded -> onEvent(
                    AssistantFeedbackEvent(
                        app.getString(R.string.assistant_report_uploaded, result.referenceCode),
                        HisnFeedback.Severity.SUCCESS
                    )
                )
                is ActionExecutionResult.Failed -> onEvent(
                    AssistantFeedbackEvent(
                        app.getString(R.string.assistant_report_failed, result.reason),
                        HisnFeedback.Severity.ERROR
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "executeAction failed for $action")
            onEvent(
                AssistantFeedbackEvent(
                    app.getString(R.string.assistant_report_failed, e.message ?: "Error"),
                    HisnFeedback.Severity.ERROR
                )
            )
        }
    }
}
