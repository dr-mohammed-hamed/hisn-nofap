package com.drmohammed.antiporn.provisioning.coach.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.notification.registry.NotificationRegistry
import com.drmohammed.antiporn.provisioning.coach.capture.CaptureOutcome
import com.drmohammed.antiporn.provisioning.coach.capture.CoachCaptureRouter
import com.drmohammed.antiporn.provisioning.coach.capture.CoachScreenCaptureService
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachRepository
import com.drmohammed.antiporn.provisioning.coach.data.ActivationCoachStateStore
import com.drmohammed.antiporn.provisioning.coach.model.CoachAiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Foreground Service (`specialUse`) hosting the floating Activation Coach bubble
 * and non-focusable pairing code keypad over Android Settings.
 */
class ActivationCoachOverlayService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var stateStore: ActivationCoachStateStore? = null
    private var repository: ActivationCoachRepository? = null
    private var viewController: CoachBubbleViewController? = null
    private var isReceiverRegistered = false
    private var activeCaptureJob: Job? = null

    private val idleTimeoutRunnable = Runnable {
        Timber.tag(TAG).i("Idle timeout reached; stopping ActivationCoachOverlayService")
        stopOverlayAndCapture()
    }

    private val captureReadyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CoachScreenCaptureService.ACTION_CAPTURE_READY) return
            resetIdleTimer()
            viewController?.expand()
            handleCaptureReadyFrame()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        if (!promoteToForeground()) {
            stopSelf()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Timber.tag(TAG).w("Overlay permission not granted; stopping coach overlay")
            stopOverlayAndCapture()
            return
        }

        stateStore = GlobalContext.getOrNull()?.getOrNull()
        repository = GlobalContext.getOrNull()?.getOrNull()
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            Timber.tag(TAG).e("WindowManager unavailable; stopping coach overlay")
            stopOverlayAndCapture()
            return
        }

        val controller = CoachBubbleViewController(
            context = this,
            windowManager = wm,
            stateStore = stateStore,
            onInteraction = ::resetIdleTimer,
            onAskAiClick = ::handleAskAiClicked,
            onPickScreenshotClick = ::handlePickScreenshotClicked,
            onCloseClick = {
                stateStore?.setUserDismissedBubble(true)
                stopOverlayAndCapture()
            },
            onOverlayAttachFailed = {
                Timber.tag(TAG).w("Overlay view attach failed; stopping coach overlay and capture")
                stopOverlayAndCapture()
            }
        )
        if (!controller.showCollapsed()) {
            controller.destroy()
            stopOverlayAndCapture()
            return
        }
        viewController = controller
        stateStore?.setUserDismissedBubble(false)
        stateStore?.setBubbleRunning(true)
        registerCaptureReadyReceiver()
        observeCoachState()
        resetIdleTimer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stateStore?.setUserDismissedBubble(true)
            stopOverlayAndCapture()
            return START_NOT_STICKY
        }
        resetIdleTimer()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        viewController?.onConfigurationChanged()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        unregisterCaptureReadyReceiver()
        activeCaptureJob?.cancel()
        activeCaptureJob = null
        serviceScope.cancel()
        CoachScreenCaptureService.stop(this)
        viewController?.destroy()
        viewController = null
        stateStore?.setBubbleRunning(false)
        super.onDestroy()
    }

    private fun observeCoachState() {
        val store = stateStore ?: return
        serviceScope.launch {
            store.state.collectLatest { sessionState -> viewController?.render(sessionState) }
        }
    }

    private fun handleAskAiClicked() {
        val controller = viewController ?: return
        val repo = repository ?: run {
            stateStore?.setAiState(CoachAiState.Error(R.string.coach_error_not_configured, canRetry = false))
            return
        }
        stateStore?.markCaptureReassuranceShown()
        stateStore?.setAiState(CoachAiState.Capturing)
        runCaptureFlow("Ask AI capture flow failed") {
            when (val outcome = controller.withOverlayHiddenForCapture {
                CoachCaptureRouter.captureAuto(this@ActivationCoachOverlayService)
            }) {
                is CaptureOutcome.Captured -> repo.askWithBitmap(outcome.bitmap)
                is CaptureOutcome.ConsentLaunched -> stateStore?.setAiState(CoachAiState.Idle)
                is CaptureOutcome.FallbackToPicker -> {
                    CoachCaptureRouter.launchPhotoPicker(this@ActivationCoachOverlayService)
                    stateStore?.setAiState(CoachAiState.Idle)
                }
                is CaptureOutcome.Failed -> publishCaptureError()
            }
        }
    }

    private fun handleCaptureReadyFrame() {
        val controller = viewController ?: return
        val repo = repository ?: return
        stateStore?.setAiState(CoachAiState.Capturing)
        runCaptureFlow("Capture-ready frame grab failed") {
            val frame = controller.withOverlayHiddenForCapture { CoachScreenCaptureService.captureFrame() }
            if (frame != null) repo.askWithBitmap(frame) else publishCaptureError()
        }
    }

    private fun runCaptureFlow(errorLog: String, block: suspend () -> Unit) {
        if (activeCaptureJob?.isActive == true) {
            Timber.tag(TAG).d("Ignoring overlapping capture request")
            return
        }
        activeCaptureJob = serviceScope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                if (stateStore?.state?.value?.aiState is CoachAiState.Capturing) {
                    stateStore?.setAiState(CoachAiState.Idle)
                }
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, errorLog)
                publishCaptureError()
            } finally {
                activeCaptureJob = null
            }
        }
    }

    private fun publishCaptureError() {
        stateStore?.setAiState(
            CoachAiState.Error(R.string.coach_error_capture_failed, canRetry = true, fallbackToPicker = true)
        )
    }

    private fun handlePickScreenshotClicked() {
        resetIdleTimer()
        if (!CoachCaptureRouter.launchPhotoPicker(this)) {
            stateStore?.setAiState(CoachAiState.Error(R.string.coach_error_capture_failed, canRetry = true))
        }
    }

    private fun registerCaptureReadyReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter(CoachScreenCaptureService.ACTION_CAPTURE_READY)
        ContextCompat.registerReceiver(this, captureReadyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        isReceiverRegistered = true
    }

    private fun unregisterCaptureReadyReceiver() {
        if (!isReceiverRegistered) return
        runCatching { unregisterReceiver(captureReadyReceiver) }
            .onFailure { Timber.tag(TAG).w(it, "Failed unregistering capture-ready receiver") }
        isReceiverRegistered = false
    }

    private fun promoteToForeground(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationRegistry.FGS_ACTIVATION_COACH_OVERLAY_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NotificationRegistry.FGS_ACTIVATION_COACH_OVERLAY_ID, notification)
        }
        true
    } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Failed promoting ActivationCoachOverlayService to foreground")
        false
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ActivationCoachOverlayService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH)
            .setSmallIcon(R.drawable.ic_ai_shield)
            .setContentTitle(getString(R.string.coach_notif_title))
            .setContentText(getString(R.string.coach_notif_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .addAction(0, getString(R.string.coach_notif_stop), stopPi)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH) != null) return
        val channel = NotificationChannel(
            NotificationRegistry.CHANNEL_ID_ACTIVATION_COACH,
            getString(R.string.coach_notif_title),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.postDelayed(idleTimeoutRunnable, IDLE_TIMEOUT_MS)
    }

    private fun stopOverlayAndCapture() {
        CoachScreenCaptureService.stop(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    companion object {
        private const val TAG = "Hisn_CoachOverlaySvc"
        private const val IDLE_TIMEOUT_MS = 15L * 60L * 1000L

        const val ACTION_START = "com.drmohammed.antiporn.provisioning.coach.action.OVERLAY_START"
        const val ACTION_STOP = "com.drmohammed.antiporn.provisioning.coach.action.OVERLAY_STOP"

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext ?: context
            if (!Settings.canDrawOverlays(appCtx)) {
                Timber.tag(TAG).d("Cannot start coach overlay: SYSTEM_ALERT_WINDOW not granted")
                return false
            }
            val intent = Intent(appCtx, ActivationCoachOverlayService::class.java).apply { action = ACTION_START }
            return try {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed starting ActivationCoachOverlayService")
                false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext ?: context
            runCatching { appCtx.stopService(Intent(appCtx, ActivationCoachOverlayService::class.java)) }
                .onFailure { Timber.tag(TAG).w(it, "Failed stopping ActivationCoachOverlayService") }
        }
    }
}
