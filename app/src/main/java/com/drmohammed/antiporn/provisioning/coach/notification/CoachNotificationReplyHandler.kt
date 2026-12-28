package com.drmohammed.antiporn.provisioning.coach.notification

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.core.app.RemoteInput
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.receiver.PairingCodeReceiver
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Handles inline [RemoteInput] text questions sent directly from the pairing/guide notification.
 * Blocks standalone 6-digit pairing codes from leaving the device to the AI assistant, optionally
 * forwarding them to the active pairing flow or replying locally with guidance.
 */
internal object CoachNotificationReplyHandler {

    private const val TAG = "Hisn_CoachNotifReply"
    private const val REDACTED_PLACEHOLDER = "[REDACTED]"
    private const val BIDI_CHARS = """\u200E\u200F\u202A-\u202E\u2066-\u2069\u200B\uFEFF"""
    private val PAIRING_CODE_RUN_REGEX = Regex(
        """[0-9\u0660-\u0669\u06F0-\u06F9](?:[$BIDI_CHARS \t\u00A0\-\u2013\u2014]*[0-9\u0660-\u0669\u06F0-\u06F9]){5,}"""
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Replaces every run of 6 or more digits (ASCII, Arabic-Indic, or Extended Arabic-Indic/Persian)
     * separated by at most a single space, hyphen, or bidi/zero-width mark with `[REDACTED]`.
     * Shorter numeric runs (e.g. "Android 14", "port 5555") are preserved untouched.
     */
    @VisibleForTesting
    internal fun redactPairingCodes(text: String): String =
        PAIRING_CODE_RUN_REGEX.replace(text, REDACTED_PLACEHOLDER)

    /**
     * Returns a normalized 6-digit ASCII pairing code when [raw] consists strictly of 6 digits
     * (ASCII, Arabic-Indic, or Extended Arabic-Indic/Persian) with optional whitespace, hyphens,
     * and Unicode bidi/zero-width formatting characters. Returns `null` if any other character
     * (such as letters or punctuation) appears, so normal questions containing digits still reach AI.
     */
    @VisibleForTesting
    internal fun extractStandalonePairingCode(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        for (ch in trimmed) {
            val isAllowed = ch in '0'..'9' ||
                ch in '\u0660'..'\u0669' ||
                ch in '\u06F0'..'\u06F9' ||
                ch.isWhitespace() ||
                ch == '-' || ch == '\u2013' || ch == '\u2014' ||
                ch == '\u200E' || ch == '\u200F' ||
                ch in '\u202A'..'\u202E' ||
                ch in '\u2066'..'\u2069' ||
                ch == '\u200B' || ch == '\uFEFF'
            if (!isAllowed) return null
        }
        val normalized = PairingCodeReceiver.sanitizePairingCode(trimmed)
        return normalized.takeIf { it.length == 6 }
    }

    private fun tryInterceptStandalonePairingCode(
        question: String,
        onPairingCodeDetected: ((String) -> Boolean)?,
        onReply: (String) -> Unit,
        redirectMessage: String,
        onFinished: () -> Unit
    ): Boolean {
        val standaloneCode = extractStandalonePairingCode(question) ?: return false
        Timber.tag(TAG).i("Intercepted standalone 6-digit pairing code in coach reply box")
        val forwarded = onPairingCodeDetected?.invoke(standaloneCode) == true
        if (!forwarded) {
            onReply(redirectMessage)
        }
        onFinished()
        return true
    }

    @VisibleForTesting
    internal suspend fun handleQuestionWithDeps(
        question: String,
        onPairingCodeDetected: ((String) -> Boolean)?,
        askAi: suspend (String) -> String,
        onReply: (String) -> Unit,
        redirectMessage: String,
        onMarkAnalyzing: () -> Unit = {},
        onResetIdleOnCancel: () -> Unit = {},
        onErrorFallback: () -> String = { "" },
        onFinished: () -> Unit = {}
    ) {
        val trimmed = question.trim()
        if (trimmed.isBlank()) {
            onFinished()
            return
        }

        if (tryInterceptStandalonePairingCode(trimmed, onPairingCodeDetected, onReply, redirectMessage, onFinished)) {
            return
        }

        onMarkAnalyzing()
        val sanitizedQuestion = redactPairingCodes(trimmed)
        var replyText: String? = null
        try {
            replyText = askAi(sanitizedQuestion)
        } catch (ce: CancellationException) {
            onResetIdleOnCancel()
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed handling coach notification text reply")
            replyText = onErrorFallback()
        } finally {
            replyText?.takeIf { it.isNotBlank() }?.let(onReply)
            onFinished()
        }
    }

    fun handle(
        context: Context,
        intent: Intent,
        onPairingCodeDetected: ((String) -> Boolean)? = null,
        onFinished: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext ?: context
        val question = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(AdbPairingNotificationService.EXTRA_COACH_QUESTION)
            ?.toString()
            ?.trim()
            .orEmpty()
            .ifBlank { intent.getStringExtra(AdbPairingNotificationService.EXTRA_COACH_QUESTION)?.trim().orEmpty() }

        if (question.isBlank()) {
            Timber.tag(TAG).w("Ignoring empty coach question from notification RemoteInput")
            onFinished()
            return
        }

        val redirectMessage = appCtx.getString(R.string.coach_notif_pairing_code_redirect)
        if (tryInterceptStandalonePairingCode(
                question = question,
                onPairingCodeDetected = onPairingCodeDetected,
                onReply = { reply -> postReply(appCtx, reply) },
                redirectMessage = redirectMessage,
                onFinished = onFinished
            )
        ) {
            return
        }

        val repo = GlobalContext.getOrNull()?.getOrNull<ActivationCoachRepository>()
        if (repo == null) {
            Timber.tag(TAG).w("ActivationCoachRepository unavailable in Koin context")
            postReply(appCtx, appCtx.getString(R.string.coach_notif_reply_error))
            onFinished()
            return
        }

        // Ensure the notification store stays reachable for any listeners (e.g. PiP / Wizard).
        val stateStore = GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()
        val errorFallback = appCtx.getString(R.string.coach_notif_reply_error)

        scope.launch {
            handleQuestionWithDeps(
                question = question,
                onPairingCodeDetected = onPairingCodeDetected,
                askAi = { q ->
                    when (val state = repo.askWithText(q)) {
                        is CoachAiState.Ready -> state.reply.cleanText.ifBlank { errorFallback }
                        is CoachAiState.Error -> appCtx.getString(state.messageRes)
                        CoachAiState.Idle,
                        CoachAiState.Capturing,
                        CoachAiState.Analyzing -> errorFallback
                    }
                },
                onReply = { reply -> postReply(appCtx, reply) },
                redirectMessage = redirectMessage,
                onMarkAnalyzing = { stateStore?.setAiState(CoachAiState.Analyzing) },
                onResetIdleOnCancel = {
                    if (stateStore?.state?.value?.aiState is CoachAiState.Analyzing) {
                        stateStore.setAiState(CoachAiState.Idle)
                    }
                },
                onErrorFallback = { errorFallback },
                onFinished = onFinished
            )
        }
    }

    private fun postReply(context: Context, replyText: String) {
        try {
            AdbPairingNotificationFactory.createNotificationChannels(context)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.notify(
                NotificationRegistry.EVENT_COACH_AI_REPLY_ID,
                AdbPairingNotificationFactory.buildCoachAiReplyNotification(context, replyText)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed posting coach AI reply heads-up notification")
        }
    }
}
