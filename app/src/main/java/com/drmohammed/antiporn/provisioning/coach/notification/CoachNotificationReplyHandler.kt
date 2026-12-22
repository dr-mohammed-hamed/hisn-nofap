package com.drmohammed.antiporn.provisioning.coach.notification

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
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
 * Runs the AI request asynchronously on IO and posts the answer as a crisp Heads-Up notification.
 */
internal object CoachNotificationReplyHandler {

    private const val TAG = "Hisn_CoachNotifReply"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun handle(context: Context, intent: Intent, onFinished: () -> Unit = {}) {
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

        val repo = GlobalContext.getOrNull()?.getOrNull<ActivationCoachRepository>()
        if (repo == null) {
            Timber.tag(TAG).w("ActivationCoachRepository unavailable in Koin context")
            postReply(appCtx, appCtx.getString(R.string.coach_notif_reply_error))
            onFinished()
            return
        }

        // Ensure the notification store stays reachable for any listeners (e.g. PiP / Wizard).
        val stateStore = GlobalContext.getOrNull()?.getOrNull<ActivationCoachStateStore>()
        stateStore?.setAiState(CoachAiState.Analyzing)

        scope.launch {
            var replyText: String? = null
            try {
                replyText = when (val state = repo.askWithText(question)) {
                    is CoachAiState.Ready -> state.reply.cleanText.ifBlank {
                        appCtx.getString(R.string.coach_notif_reply_error)
                    }
                    is CoachAiState.Error -> appCtx.getString(state.messageRes)
                    CoachAiState.Idle,
                    CoachAiState.Capturing,
                    CoachAiState.Analyzing -> appCtx.getString(R.string.coach_notif_reply_error)
                }
            } catch (ce: CancellationException) {
                if (stateStore?.state?.value?.aiState is CoachAiState.Analyzing) {
                    stateStore.setAiState(CoachAiState.Idle)
                }
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed handling coach notification text reply")
                replyText = appCtx.getString(R.string.coach_notif_reply_error)
            } finally {
                replyText?.let { postReply(appCtx, it) }
                onFinished()
            }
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
