package com.drmohammed.antiporn.provisioning.coach.pip

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.capture.CoachScreenCaptureService
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationFactory
import com.drmohammed.antiporn.provisioning.service.AdbPairingNotificationService
import com.drmohammed.antiporn.provisioning.service.AdbPairingOutcomeDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Handles RemoteAction taps from the native Picture-in-Picture (PiP) Activation Coach window
 * and the `ACTION_CAPTURE_READY` broadcast fired right after first-time MediaProjection consent.
 */
class CoachPipActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        val action = intent?.action ?: return

        when (action) {
            ACTION_PIP_ASK_AI,
            CoachScreenCaptureService.ACTION_CAPTURE_READY -> {
                if (!CoachScreenCaptureService.isSessionActive()) {
                    Timber.tag(TAG).d("Capture session not active for action=$action")
                    return
                }
                val pendingResult = goAsync()
                receiverScope.launch {
                    try {
                        captureAndAskAi(ctx)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "PiP capture/AI request failed")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_PIP_REOPEN_NOTIF -> {
                handleReopenNotification(ctx)
            }
        }
    }

    private suspend fun captureAndAskAi(appContext: Context) {
        val koin = GlobalContext.getOrNull() ?: return
        val stateStore = koin.getOrNull<ActivationCoachStateStore>() ?: return
        if (stateStore.state.value.hasPairingPort) {
            Timber.tag(TAG).i("Blocked PiP screen capture while pairing code dialog is active")
            return
        }
        val repo = koin.getOrNull<ActivationCoachRepository>() ?: return

        stateStore.setAiState(CoachAiState.Capturing)
        val frame = CoachScreenCaptureService.captureFrame()
        if (stateStore.state.value.hasPairingPort) {
            Timber.tag(TAG).i("Dropped captured PiP frame because pairing port became active")
            frame?.let { if (!it.isRecycled) it.recycle() }
            stateStore.resetAiStateIfCapturing()
            return
        }
        if (frame == null) {
            stateStore.setAiState(
                CoachAiState.Error(
                    messageRes = R.string.coach_pip_msg_capture_blank,
                    canRetry = true,
                    fallbackToPicker = false
                )
            )
            return
        }

        val result = repo.askWithBitmap(frame, fromPip = true)
        if (result is CoachAiState.Ready && result.reply.cleanText.length > HEADS_UP_THRESHOLD_CHARS) {
            postAiReplyHeadsUp(appContext, result.reply.cleanText)
        }
    }

    private fun handleReopenNotification(appContext: Context) {
        val koin = GlobalContext.getOrNull()
        val state = koin?.getOrNull<ActivationCoachStateStore>()?.state?.value
        if (state != null && state.hasPairingPort && !DeviceOwnerPromoter.isPromotionActive &&
            hasPostNotificationsPermission(appContext)
        ) {
            runCatching {
                AdbPairingNotificationFactory.createNotificationChannels(appContext)
                AdbPairingOutcomeDispatcher.notifyPairingPrompt(
                    context = appContext,
                    pairingPort = state.pairingPort,
                    connectPort = state.connectPort,
                    alertOnce = false,
                    flowMode = state.flowMode,
                    attemptToken = state.attemptToken
                )
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed re-posting pairing prompt notification from PiP")
            }
        }
        runCatching {
            AdbPairingNotificationService.refreshMdns(
                context = appContext,
                flowMode = state?.flowMode
                    ?: com.drmohammed.antiporn.provisioning.engine.WirelessAdbFlowMode.DEVICE_OWNER_PROVISIONING,
                allowServiceStart = false
            )
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed refreshing mDNS from PiP")
        }
    }

    private fun postAiReplyHeadsUp(appContext: Context, replyText: String) {
        if (!hasPostNotificationsPermission(appContext)) return
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val notification = AdbPairingNotificationFactory.buildCoachAiReplyNotification(appContext, replyText)
            nm?.notify(NotificationRegistry.EVENT_COACH_AI_REPLY_ID, notification)
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed posting PiP AI reply notification")
        }
    }

    private fun hasPostNotificationsPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "Hisn_CoachPipRx"
        private const val HEADS_UP_THRESHOLD_CHARS = 90
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        const val ACTION_PIP_ASK_AI = "com.drmohammed.antiporn.provisioning.coach.action.PIP_ASK_AI"
        const val ACTION_PIP_REOPEN_NOTIF = "com.drmohammed.antiporn.provisioning.coach.action.PIP_REOPEN_NOTIF"
    }
}
